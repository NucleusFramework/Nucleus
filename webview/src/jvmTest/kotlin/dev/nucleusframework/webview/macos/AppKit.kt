package dev.nucleusframework.webview.macos

import com.sun.jna.Memory
import com.sun.jna.NativeLibrary
import com.sun.jna.Pointer
import com.sun.jna.Structure
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.PointerByReference

/** The few AppKit / Mach calls the WKWebView torture needs, from the test JVM only (JNA). */
internal object AppKit {
    private val objc = NativeLibrary.getInstance("objc")
    private val system = NativeLibrary.getInstance("System")
    private val msgSend = objc.getFunction("objc_msgSend")

    init {
        // NSApplication and NSEvent live in AppKit, already loaded by Tao; make sure anyway.
        NativeLibrary.getInstance("/System/Library/Frameworks/AppKit.framework/AppKit")
    }

    @Structure.FieldOrder("x", "y")
    open class NSPoint(
        @JvmField var x: Double = 0.0,
        @JvmField var y: Double = 0.0,
    ) : Structure() {
        class ByValue(
            x: Double = 0.0,
            y: Double = 0.0,
        ) : NSPoint(x, y),
            Structure.ByValue
    }

    private fun cls(name: String): Pointer = objc.getFunction("objc_getClass").invokePointer(arrayOf(name))

    private fun sel(name: String): Pointer = objc.getFunction("sel_registerName").invokePointer(arrayOf(name))

    private fun send(
        receiver: Pointer?,
        selector: String,
        vararg args: Any?,
    ): Pointer? = msgSend.invokePointer(arrayOf(receiver, sel(selector), *args))

    private fun sendLong(
        receiver: Pointer?,
        selector: String,
        vararg args: Any?,
    ): Long = msgSend.invokeLong(arrayOf(receiver, sel(selector), *args))

    private fun sendDouble(
        receiver: Pointer?,
        selector: String,
    ): Double = msgSend.invokeDouble(arrayOf(receiver, sel(selector)))

    private fun nsString(s: String): Pointer? = send(cls("NSString"), "stringWithUTF8String:", s)

    private val app: Pointer? get() = send(cls("NSApplication"), "sharedApplication")

    /** Main thread: brings the app and [hostView]'s window forward, so it is key like under a real click. */
    fun activate(hostView: Long) {
        val window = send(Pointer(hostView), "window")
        send(app, "activateIgnoringOtherApps:", true)
        send(window, "makeKeyAndOrderFront:", null as Pointer?)
    }

    @Structure.FieldOrder("x", "y", "width", "height")
    open class NSRect(
        @JvmField var x: Double = 0.0,
        @JvmField var y: Double = 0.0,
        @JvmField var width: Double = 0.0,
        @JvmField var height: Double = 0.0,
    ) : Structure() {
        class ByValue :
            NSRect(),
            Structure.ByValue
    }

    // NSRect (32 bytes) comes back in registers on arm64, through a hidden pointer on x86_64.
    private val msgSendRect =
        if (System.getProperty("os.arch") == "aarch64") msgSend else objc.getFunction("objc_msgSend_stret")

    /** Main thread: [hostView]'s point at [xPt], [yPt] (top-left origin) in its window's base coordinates. */
    private fun windowPoint(
        hostView: Long,
        xPt: Double,
        yPt: Double,
    ): NSPoint {
        val view = Pointer(hostView)
        val flipped = (sendLong(view, "isFlipped") and 0xFF) != 0L
        val bounds = msgSendRect.invoke(NSRect.ByValue::class.java, arrayOf(view, sel("bounds"))) as NSRect
        val local = NSPoint.ByValue(xPt, if (flipped) yPt else bounds.height - yPt)
        return msgSend.invoke(
            NSPoint.ByValue::class.java,
            arrayOf(view, sel("convertPoint:toView:"), local, null),
        ) as NSPoint
    }

    private fun postMouse(
        type: Long,
        window: Pointer?,
        location: NSPoint,
    ) {
        val event =
            msgSend.invokePointer(
                arrayOf(
                    cls("NSEvent"),
                    sel(
                        "mouseEventWithType:location:modifierFlags:timestamp:windowNumber:context:" +
                            "eventNumber:clickCount:pressure:",
                    ),
                    type,
                    NSPoint.ByValue(location.x, location.y),
                    0L,
                    uptime(),
                    sendLong(window, "windowNumber"),
                    null,
                    0L,
                    if (type == MOUSE_MOVED) 0L else 1L,
                    if (type == LEFT_MOUSE_DOWN) 1.0f else 0.0f,
                ),
            )
        send(app, "postEvent:atStart:", event, false)
    }

    private fun uptime(): Double = sendDouble(send(cls("NSProcessInfo"), "processInfo"), "systemUptime")

    private const val LEFT_MOUSE_DOWN = 1L
    private const val LEFT_MOUSE_UP = 2L
    private const val MOUSE_MOVED = 5L
    private const val KEY_DOWN = 10L
    private const val KEY_UP = 11L

    /** Main thread: a left click at [xPx], [yPx] of [hostView] (window pixels), posted to the app like real input. */
    fun click(
        hostView: Long,
        xPx: Int,
        yPx: Int,
        scale: Double,
    ) {
        val window = send(Pointer(hostView), "window")
        val p = windowPoint(hostView, xPx / scale, yPx / scale)
        postMouse(MOUSE_MOVED, window, p)
        postMouse(LEFT_MOUSE_DOWN, window, p)
        postMouse(LEFT_MOUSE_UP, window, p)
    }

    /** Main thread: types [text] (plain characters, no modifiers) into the key window's first responder. */
    fun type(
        hostView: Long,
        text: String,
    ) {
        val window = send(Pointer(hostView), "window")
        for (c in text) {
            for (type in listOf(KEY_DOWN, KEY_UP)) {
                val chars = nsString(c.toString())
                val event =
                    msgSend.invokePointer(
                        arrayOf(
                            cls("NSEvent"),
                            sel(
                                "keyEventWithType:location:modifierFlags:timestamp:windowNumber:context:" +
                                    "characters:charactersIgnoringModifiers:isARepeat:keyCode:",
                            ),
                            type,
                            NSPoint.ByValue(0.0, 0.0),
                            0L,
                            uptime(),
                            sendLong(window, "windowNumber"),
                            null,
                            chars,
                            chars,
                            false,
                            KEY_CODES[c.lowercaseChar()] ?: 0.toShort(),
                        ),
                    )
                send(app, "postEvent:atStart:", event, false)
            }
        }
    }

    /** Virtual key codes (ANSI layout) of the letters [type] uses. */
    private val KEY_CODES: Map<Char, Short> =
        "asdfhgzxcv bqweryt123465=97-80]ou[ip lj'k;\\,/nm."
            .mapIndexedNotNull { i, c -> if (c == ' ') null else c to i.toShort() }
            .toMap()

    // ── Process oracles ─────────────────────────────────────────────

    private val responsibleFor =
        runCatching { system.getFunction("responsibility_get_pid_responsible_for_pid") }.getOrNull()

    /**
     * WebKit content processes started for this JVM. WebKit spawns them through launchd, so they
     * are not its children: the kernel charges them to the JVM's responsible process (the app
     * that launched it when the JVM is not a bundle), and they start after the JVM did.
     */
    fun webContentProcesses(): Int {
        val self = ProcessHandle.current()
        val started = self.info().startInstant().orElse(null)
        val responsible = responsibleFor?.invokeInt(arrayOf(self.pid().toInt()))
        return ProcessHandle
            .allProcesses()
            .filter { p ->
                val info = p.info()
                info.command().orElse("").contains("com.apple.WebKit.WebContent") &&
                    (started == null || info.startInstant().map { !it.isBefore(started) }.orElse(true)) &&
                    (responsible == null || responsibleFor.invokeInt(arrayOf(p.pid().toInt())) == responsible)
            }.count()
            .toInt()
    }

    /** Threads of this process (`proc_pidinfo` PROC_PIDTASKINFO, `pti_threadnum`). */
    fun threadCount(): Int {
        val info = Memory(96)
        val n =
            system
                .getFunction("proc_pidinfo")
                .invokeInt(arrayOf(ProcessHandle.current().pid().toInt(), 4, 0L, info, 96))
        return if (n == 96) info.getInt(84) else -1
    }

    fun fileDescriptors(): Int =
        java.io
            .File("/dev/fd")
            .list()
            ?.size ?: -1

    /** Mach port names of this task (`mach_port_names`). */
    fun machPorts(): Int {
        val task = system.getGlobalVariableAddress("mach_task_self_").getInt(0)
        val names = PointerByReference()
        val nameCount = IntByReference()
        val types = PointerByReference()
        val typeCount = IntByReference()
        val kr =
            system
                .getFunction("mach_port_names")
                .invokeInt(arrayOf(task, names, nameCount, types, typeCount))
        if (kr != 0) return -1
        val vmDeallocate = system.getFunction("vm_deallocate")
        vmDeallocate.invokeInt(arrayOf<Any>(task, Pointer.nativeValue(names.value), nameCount.value.toLong() * 4))
        vmDeallocate.invokeInt(arrayOf<Any>(task, Pointer.nativeValue(types.value), typeCount.value.toLong() * 4))
        return nameCount.value
    }
}
