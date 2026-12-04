package dev.nucleusframework.tray.linux

import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.LongByReference
import com.sun.jna.ptr.PointerByReference
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * A private X server for the XEmbed tests: `Xvfb` on a display number it picks itself
 * (`-displayfd`), with no window manager and no tray until a test starts one. [isAvailable] is
 * false without `Xvfb` on the `PATH`.
 *
 * It outlives no JVM and is never killed under one: `-terminate` ends it when its last client
 * disconnects, and this JVM holds a connection until it exits. Killing it from a shutdown hook
 * made AWT (connected to it through the native `DISPLAY`) exit the test JVM with status 1.
 */
public object PrivateXServer {
    val isAvailable: Boolean =
        LinuxTestBus.isLinux &&
            System
                .getenv("PATH")
                .orEmpty()
                .split(':')
                .any { File(it, "Xvfb").canExecute() }

    private val server: Pair<Pointer, String> by lazy {
        val process =
            ProcessBuilder(
                "Xvfb",
                "-displayfd",
                "1",
                "-terminate",
                "-screen",
                "0",
                "1280x800x24",
                "-nolisten",
                "tcp",
            ).redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()
        val number =
            process.inputStream
                .bufferedReader()
                .readLine()
                ?.trim()
                ?: error("Xvfb printed no display")
        val keeper = XEmbedTrayHost.openDisplay(":$number") ?: error("cannot connect to Xvfb :$number")
        keeper to ":$number"
    }

    /** The server's `DISPLAY` string (starts it on first use). */
    val display: String get() = server.second
}

/**
 * Plays an XEmbed system tray ("System Tray Protocol Specification" 0.3, the protocol of
 * stalonetray, trayer, xfce4-panel's legacy tray, xembedsniproxy) on [display]: owns
 * `_NET_SYSTEM_TRAY_S0`, announces itself with `MANAGER`, answers `SYSTEM_TRAY_REQUEST_DOCK` by
 * reparenting the icon window into its own window, sizing it to [iconSize] and mapping it as its
 * `_XEMBED_INFO` asks. With [argbVisual] it advertises a depth-32 `_NET_SYSTEM_TRAY_VISUAL`.
 *
 * Docked icons are reparented with a save-set, so [close] (the tray quitting) hands them back to
 * the root window as a real tray's exit does. Also drives the pointer and keyboard through XTest,
 * and reads windows and pixels back from the server: black-box, no hook into the tray under test.
 */
public class XEmbedTrayHost(
    private val display: String,
    private val iconSize: Int = 24,
    private val argbVisual: Boolean = false,
) : AutoCloseable {
    /** One dock request: the icon window, and when it came. */
    data class Dock(
        val window: Long,
        val atNanos: Long = System.nanoTime(),
    )

    /** Every dock request received, in order. */
    val docks = CopyOnWriteArrayList<Dock>()

    /** Icon windows currently embedded (destroyed or reparented away ones leave). */
    val embedded = CopyOnWriteArrayList<Long>()

    @Volatile private var closed = false
    private val dpy: Pointer = openDisplay(display) ?: error("cannot open $display")
    private val root = x.XDefaultRootWindow(dpy)

    @Volatile private var container = 0L
    private val thread = Thread({ loop() }, "XEmbedTrayHost").apply { isDaemon = true }
    private val started = java.util.concurrent.CountDownLatch(1)

    init {
        thread.start()
        check(started.await(10, TimeUnit.SECONDS)) { "tray host did not start" }
    }

    // ------------------------------------------------------------------ the tray (host thread)

    private fun loop() {
        val selection = x.XInternAtom(dpy, "_NET_SYSTEM_TRAY_S0", 0)
        val opcode = x.XInternAtom(dpy, "_NET_SYSTEM_TRAY_OPCODE", 0)
        val manager = x.XInternAtom(dpy, "MANAGER", 0)
        val xembed = x.XInternAtom(dpy, "_XEMBED", 0)
        container = x.XCreateSimpleWindow(dpy, root, 0, 0, 400, iconSize, 0, 0, 0x404040)
        val attrs = Memory(SET_ATTRS_SIZE).apply { clear() }
        attrs.setInt(SET_ATTRS_OVERRIDE_REDIRECT, 1)
        x.XChangeWindowAttributes(dpy, container, CW_OVERRIDE_REDIRECT, attrs)
        x.XSelectInput(dpy, container, SUBSTRUCTURE_NOTIFY)
        x.XMapWindow(dpy, container)
        if (argbVisual) {
            val info = Memory(VISUAL_INFO_SIZE).apply { clear() }
            if (x.XMatchVisualInfo(dpy, x.XDefaultScreen(dpy), 32, TRUE_COLOR, info) != 0) {
                val visualId = info.getLong(8)
                val atom = x.XInternAtom(dpy, "_NET_SYSTEM_TRAY_VISUAL", 0)
                val data = Memory(8).apply { setLong(0, visualId) }
                x.XChangeProperty(dpy, container, atom, XA_VISUALID, 32, PROP_MODE_REPLACE, data, 1)
            }
        }
        x.XSetSelectionOwner(dpy, selection, container, 0)
        check(x.XGetSelectionOwner(dpy, selection) == container) { "another tray owns _NET_SYSTEM_TRAY_S0" }
        clientMessage(root, root, manager, STRUCTURE_NOTIFY, 0, selection, container, 0, 0)
        x.XSync(dpy, 0)
        started.countDown()

        val event = Memory(XEVENT_SIZE)
        var nextX = 0
        while (!closed) {
            if (x.XPending(dpy) == 0) {
                Thread.sleep(5)
                continue
            }
            event.clear()
            x.XNextEvent(dpy, event)
            when (event.getInt(0)) {
                CLIENT_MESSAGE ->
                    if (event.getLong(40) == opcode && event.getLong(64) == SYSTEM_TRAY_REQUEST_DOCK) {
                        val icon = event.getLong(72)
                        docks += Dock(icon)
                        x.XSelectInput(dpy, icon, STRUCTURE_NOTIFY)
                        x.XAddToSaveSet(dpy, icon)
                        x.XReparentWindow(dpy, icon, container, nextX, 0)
                        x.XResizeWindow(dpy, icon, iconSize, iconSize)
                        nextX += iconSize
                        val info = cardinals(dpy, icon, "_XEMBED_INFO")
                        if (info != null && info.size >= 2 && (info[1] and 1L) != 0L) x.XMapWindow(dpy, icon)
                        clientMessage(icon, icon, xembed, 0, 0, XEMBED_EMBEDDED_NOTIFY, 0, container, 0)
                        embedded += icon
                        x.XSync(dpy, 0)
                    }
                DESTROY_NOTIFY -> embedded.remove(event.getLong(40))
                REPARENT_NOTIFY -> if (event.getLong(48) != container) embedded.remove(event.getLong(40))
            }
        }
        // Closing the connection hands the save-set icons back to the root, as a tray's exit does.
        x.XCloseDisplay(dpy)
    }

    private fun clientMessage(
        target: Long,
        window: Long,
        type: Long,
        mask: Long,
        vararg data: Long,
    ) {
        val ev = Memory(XEVENT_SIZE).apply { clear() }
        ev.setInt(0, CLIENT_MESSAGE)
        ev.setLong(32, window)
        ev.setLong(40, type)
        ev.setInt(48, 32)
        data.forEachIndexed { i, v -> ev.setLong(56 + 8L * i, v) }
        x.XSendEvent(dpy, target, 0, mask, ev)
    }

    override fun close() {
        if (closed) return
        closed = true
        thread.join(5_000)
    }

    // ------------------------------------------------------------------ probes (any thread)

    /** The icon window's `_NET_WM_PID`, or null. */
    fun pidOf(window: Long): Long? =
        synchronized(Probe) {
            cardinals(Probe.dpy(display), window, "_NET_WM_PID")?.firstOrNull()
        }

    /** The icon window's box in root coordinates, or null once it is gone. */
    fun boxOf(window: Long): X11Probe.Box? = synchronized(Probe) { Probe.box(display, window) }

    /** The window's pixel at ([px], [py]) as 0xRRGGBB, or null. */
    fun pixel(
        window: Long,
        px: Int,
        py: Int,
    ): Int? =
        synchronized(Probe) {
            val d = Probe.dpy(display)
            val image = x.XGetImage(d, window, px, py, 1, 1, -1L, Z_PIXMAP) ?: return null
            try {
                // XImage on x86_64: char *data @16; 32 bits per pixel, B G R (A/X) on a little-endian server.
                image.getPointer(16).getInt(0) and 0xFFFFFF
            } finally {
                x.XFree(image.getPointer(16))
                x.XFree(image)
            }
        }

    /** Viewable top-level windows named [name] (`WM_NAME`), as boxes in root coordinates. */
    fun windowsNamed(name: String): List<X11Probe.Box> = synchronized(Probe) { Probe.named(display, name) }

    /** Moves the pointer to ([px], [py]) in root coordinates and clicks [button] there. */
    fun click(
        px: Int,
        py: Int,
        button: Int = 1,
    ) = synchronized(Probe) {
        val d = Probe.dpy(display)
        xtst.XTestFakeMotionEvent(d, 0, px, py, 0)
        xtst.XTestFakeButtonEvent(d, button, 1, 0)
        xtst.XTestFakeButtonEvent(d, button, 0, 0)
        x.XSync(d, 0)
    }

    /** Moves the pointer to ([px], [py]), root coordinates. */
    fun move(
        px: Int,
        py: Int,
    ) = synchronized(Probe) {
        val d = Probe.dpy(display)
        xtst.XTestFakeMotionEvent(d, 0, px, py, 0)
        x.XSync(d, 0)
    }

    /** Presses and releases the key of [keysym] (`X11/keysymdef.h`). */
    fun key(keysym: Long) =
        synchronized(Probe) {
            val d = Probe.dpy(display)
            val code = x.XKeysymToKeycode(d, keysym).toInt() and 0xFF
            xtst.XTestFakeKeyEvent(d, code, 1, 0)
            xtst.XTestFakeKeyEvent(d, code, 0, 0)
            x.XSync(d, 0)
        }

    /** Clicks the middle of [window] with [button]. */
    fun clickWindow(
        window: Long,
        button: Int = 1,
    ) {
        val box = boxOf(window) ?: error("window $window is gone")
        click(box.x + box.width / 2, box.y + box.height / 2, button)
    }

    private object Probe {
        private var display: String? = null
        private var dpy: Pointer? = null

        fun dpy(name: String): Pointer {
            if (display != name) {
                dpy = openDisplay(name) ?: error("cannot open $name")
                display = name
            }
            return dpy!!
        }

        fun box(
            name: String,
            window: Long,
        ): X11Probe.Box? {
            val d = dpy(name)
            val attrs = Memory(ATTRS_SIZE).apply { clear() }
            if (x.XGetWindowAttributes(d, window, attrs) == 0) return null
            val rx = IntByReference()
            val ry = IntByReference()
            if (x.XTranslateCoordinates(d, window, x.XDefaultRootWindow(d), 0, 0, rx, ry, LongByReference()) == 0) {
                return null
            }
            return X11Probe.Box(rx.value, ry.value, attrs.getInt(8), attrs.getInt(12))
        }

        fun named(
            name: String,
            wanted: String,
        ): List<X11Probe.Box> {
            val d = dpy(name)
            val root = LongByReference()
            val parent = LongByReference()
            val children = PointerByReference()
            val count = IntByReference()
            if (x.XQueryTree(d, x.XDefaultRootWindow(d), root, parent, children, count) == 0) return emptyList()
            val ids =
                if (count.value == 0 || children.value == null) {
                    LongArray(0)
                } else {
                    children.value.getLongArray(0, count.value)
                }
            children.value?.let { x.XFree(it) }
            return ids
                .filter { id ->
                    val attrs = Memory(ATTRS_SIZE).apply { clear() }
                    x.XGetWindowAttributes(d, id, attrs) != 0 &&
                        attrs.getInt(92) == IS_VIEWABLE &&
                        text(d, id, "WM_NAME") == wanted
                }.mapNotNull { box(name, it) }
        }
    }

    @Suppress("FunctionName", "ktlint:standard:function-naming")
    private interface Xlib : Library {
        fun XInitThreads(): Int

        fun XOpenDisplay(name: String?): Pointer?

        fun XESetWireToError(
            display: Pointer,
            errorNumber: Int,
            proc: XWireToError,
        ): Pointer?

        fun XCloseDisplay(display: Pointer): Int

        fun XDefaultRootWindow(display: Pointer): Long

        fun XDefaultScreen(display: Pointer): Int

        fun XInternAtom(
            display: Pointer,
            name: String,
            onlyIfExists: Int,
        ): Long

        fun XCreateSimpleWindow(
            display: Pointer,
            parent: Long,
            x: Int,
            y: Int,
            width: Int,
            height: Int,
            border: Int,
            borderPixel: Long,
            background: Long,
        ): Long

        fun XChangeWindowAttributes(
            display: Pointer,
            window: Long,
            mask: Long,
            attributes: Pointer,
        ): Int

        fun XSelectInput(
            display: Pointer,
            window: Long,
            mask: Long,
        ): Int

        fun XMapWindow(
            display: Pointer,
            window: Long,
        ): Int

        fun XSetSelectionOwner(
            display: Pointer,
            selection: Long,
            owner: Long,
            time: Long,
        ): Int

        fun XGetSelectionOwner(
            display: Pointer,
            selection: Long,
        ): Long

        fun XSendEvent(
            display: Pointer,
            window: Long,
            propagate: Int,
            mask: Long,
            event: Pointer,
        ): Int

        fun XPending(display: Pointer): Int

        fun XNextEvent(
            display: Pointer,
            event: Pointer,
        ): Int

        fun XReparentWindow(
            display: Pointer,
            window: Long,
            parent: Long,
            x: Int,
            y: Int,
        ): Int

        fun XResizeWindow(
            display: Pointer,
            window: Long,
            width: Int,
            height: Int,
        ): Int

        fun XAddToSaveSet(
            display: Pointer,
            window: Long,
        ): Int

        fun XSync(
            display: Pointer,
            discard: Int,
        ): Int

        fun XGetImage(
            display: Pointer,
            drawable: Long,
            x: Int,
            y: Int,
            width: Int,
            height: Int,
            planeMask: Long,
            format: Int,
        ): Pointer?

        fun XFree(data: Pointer): Int

        fun XGetWindowAttributes(
            display: Pointer,
            window: Long,
            attributes: Pointer,
        ): Int

        fun XTranslateCoordinates(
            display: Pointer,
            src: Long,
            dst: Long,
            x: Int,
            y: Int,
            outX: IntByReference,
            outY: IntByReference,
            child: LongByReference,
        ): Int

        fun XQueryTree(
            display: Pointer,
            window: Long,
            root: LongByReference,
            parent: LongByReference,
            children: PointerByReference,
            count: IntByReference,
        ): Int

        fun XGetWindowProperty(
            display: Pointer,
            window: Long,
            property: Long,
            offset: Long,
            length: Long,
            delete: Int,
            reqType: Long,
            actualType: LongByReference,
            actualFormat: IntByReference,
            items: LongByReference,
            bytesAfter: LongByReference,
            data: PointerByReference,
        ): Int

        fun XChangeProperty(
            display: Pointer,
            window: Long,
            property: Long,
            type: Long,
            format: Int,
            mode: Int,
            data: Pointer,
            count: Int,
        ): Int

        fun XMatchVisualInfo(
            display: Pointer,
            screen: Int,
            depth: Int,
            visualClass: Int,
            info: Pointer,
        ): Int

        fun XKeysymToKeycode(
            display: Pointer,
            keysym: Long,
        ): Byte
    }

    @Suppress("FunctionName", "ktlint:standard:function-naming")
    private interface Xtst : Library {
        fun XTestFakeMotionEvent(
            display: Pointer,
            screen: Int,
            x: Int,
            y: Int,
            delay: Long,
        ): Int

        fun XTestFakeButtonEvent(
            display: Pointer,
            button: Int,
            isPress: Int,
            delay: Long,
        ): Int

        fun XTestFakeKeyEvent(
            display: Pointer,
            keycode: Int,
            isPress: Int,
            delay: Long,
        ): Int
    }

    public companion object {
        private val x by lazy { Native.load("X11", Xlib::class.java).also { it.XInitThreads() } }
        private val xtst by lazy { Native.load("Xtst", Xtst::class.java) }
        private val dropError = XWireToError { _, _, _ -> 0 }

        /**
         * Opens an X display with a per-display wire-to-error converter that drops every X error
         * code so racing against a concurrently destroyed window (e.g. `BadWindow` on
         * `XGetWindowAttributes` after `XQueryTree`) returns failure instead of hitting Xlib's
         * default error handler and exiting the test JVM.
         */
        internal fun openDisplay(name: String): Pointer? =
            x.XOpenDisplay(name)?.also { dpy ->
                for (code in 1..MAX_ERROR_CODE) x.XESetWireToError(dpy, code, dropError)
            }

        /** Xvfb and libXtst are there: the XEmbed tests can run. */
        val isAvailable: Boolean by lazy { PrivateXServer.isAvailable && runCatching { xtst }.isSuccess }

        const val XK_ESCAPE: Long = 0xff1b
        const val XK_RETURN: Long = 0xff0d
        const val XK_UP: Long = 0xff52
        const val XK_DOWN: Long = 0xff54
        const val XK_RIGHT: Long = 0xff53
        const val XK_LEFT: Long = 0xff51

        private const val MAX_ERROR_CODE = 255
        private const val XEVENT_SIZE = 192L
        private const val ATTRS_SIZE = 136L
        private const val SET_ATTRS_SIZE = 112L
        private const val SET_ATTRS_OVERRIDE_REDIRECT = 88L
        private const val VISUAL_INFO_SIZE = 64L
        private const val CW_OVERRIDE_REDIRECT = 1L shl 9
        private const val IS_VIEWABLE = 2
        private const val CLIENT_MESSAGE = 33
        private const val DESTROY_NOTIFY = 17
        private const val REPARENT_NOTIFY = 21
        private const val STRUCTURE_NOTIFY = 1L shl 17
        private const val SUBSTRUCTURE_NOTIFY = 1L shl 19
        private const val SYSTEM_TRAY_REQUEST_DOCK = 0L
        private const val XEMBED_EMBEDDED_NOTIFY = 0L
        private const val TRUE_COLOR = 4
        private const val XA_VISUALID = 32L
        private const val PROP_MODE_REPLACE = 0
        private const val Z_PIXMAP = 2

        private fun cardinals(
            d: Pointer,
            window: Long,
            name: String,
        ): LongArray? {
            val atom = x.XInternAtom(d, name, 1)
            if (atom == 0L) return null
            val format = IntByReference()
            val items = LongByReference()
            val data = PointerByReference()
            val r =
                x.XGetWindowProperty(
                    d,
                    window,
                    atom,
                    0,
                    64,
                    0,
                    0,
                    LongByReference(),
                    format,
                    items,
                    LongByReference(),
                    data,
                )
            val ptr = data.value ?: return null
            try {
                if (r != 0 || format.value != 32 || items.value == 0L) return null
                return ptr.getLongArray(0, items.value.toInt())
            } finally {
                x.XFree(ptr)
            }
        }

        private fun text(
            d: Pointer,
            window: Long,
            name: String,
        ): String? {
            val atom = x.XInternAtom(d, name, 1)
            if (atom == 0L) return null
            val format = IntByReference()
            val items = LongByReference()
            val data = PointerByReference()
            val r =
                x.XGetWindowProperty(
                    d,
                    window,
                    atom,
                    0,
                    256,
                    0,
                    0,
                    LongByReference(),
                    format,
                    items,
                    LongByReference(),
                    data,
                )
            val ptr = data.value ?: return null
            try {
                if (r != 0 || format.value != 8) return null
                return String(ptr.getByteArray(0, items.value.toInt()), Charsets.UTF_8)
            } finally {
                x.XFree(ptr)
            }
        }
    }
}
