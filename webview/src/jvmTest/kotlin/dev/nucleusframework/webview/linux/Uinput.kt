package dev.nucleusframework.webview.linux

import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.NativeLong
import com.sun.jna.Pointer

/**
 * A virtual absolute pointer and keyboard through `/dev/uinput` (JNA, test JVM only): real
 * kernel input, read by libinput and the compositor like a USB tablet-mouse (the QEMU tablet
 * kind), so it reaches the app through Wayland exactly as a real mouse does. Needs write access
 * to `/dev/uinput` (the `uinput` group on Ubuntu).
 */
internal class Uinput private constructor(
    private val fd: Int,
) : AutoCloseable {
    @Suppress("FunctionName")
    private interface LibC : Library {
        fun open(
            path: String,
            flags: Int,
        ): Int

        fun ioctl(
            fd: Int,
            request: NativeLong,
            arg: Long,
        ): Int

        fun ioctl(
            fd: Int,
            request: NativeLong,
            arg: Pointer,
        ): Int

        fun write(
            fd: Int,
            buffer: Pointer,
            count: NativeLong,
        ): NativeLong

        fun close(fd: Int): Int
    }

    /** Moves the pointer to [x], [y] in 0..[MAX] of the whole desktop. */
    fun moveTo(
        x: Int,
        y: Int,
    ) {
        emit(EV_ABS, ABS_X, x.coerceIn(0, MAX))
        emit(EV_ABS, ABS_Y, y.coerceIn(0, MAX))
        sync()
    }

    fun button(
        down: Boolean,
        right: Boolean = false,
    ) {
        emit(EV_KEY, if (right) BTN_RIGHT else BTN_LEFT, if (down) 1 else 0)
        sync()
    }

    /** Presses then releases [keys] in order, holding all of them at once (a chord). */
    fun chord(vararg keys: Int) {
        keys.forEach {
            emit(EV_KEY, it, 1)
            sync()
        }
        keys.reversed().forEach {
            emit(EV_KEY, it, 0)
            sync()
        }
    }

    private fun sync() = emit(EV_SYN, SYN_REPORT, 0)

    private fun emit(
        type: Int,
        code: Int,
        value: Int,
    ) {
        // struct input_event on 64-bit: struct timeval (16 bytes), u16 type, u16 code, s32 value.
        val event = Memory(24).apply { clear() }
        event.setShort(16, type.toShort())
        event.setShort(18, code.toShort())
        event.setInt(20, value)
        libc.write(fd, event, NativeLong(24))
    }

    override fun close() {
        libc.ioctl(fd, NativeLong(UI_DEV_DESTROY), 0L)
        libc.close(fd)
    }

    companion object {
        const val MAX = 65535

        private const val EV_SYN = 0
        private const val EV_KEY = 1
        private const val EV_ABS = 3
        private const val SYN_REPORT = 0
        private const val ABS_X = 0
        private const val ABS_Y = 1
        private const val BTN_LEFT = 0x110
        private const val BTN_RIGHT = 0x111

        const val KEY_ESC = 1

        const val KEY_LEFTCTRL = 29
        const val KEY_LEFTSHIFT = 42
        const val KEY_A = 30
        const val KEY_C = 46
        const val KEY_V = 47
        const val KEY_X = 45
        const val KEY_Z = 44

        /** Keys a..z by letter, for [chord]. */
        val LETTERS: Map<Char, Int> =
            mapOf(
                'q' to 16,
                'w' to 17,
                'e' to 18,
                'r' to 19,
                't' to 20,
                'y' to 21,
                'u' to 22,
                'i' to 23,
                'o' to 24,
                'p' to 25,
                'a' to 30,
                's' to 31,
                'd' to 32,
                'f' to 33,
                'g' to 34,
                'h' to 35,
                'j' to 36,
                'k' to 37,
                'l' to 38,
                'z' to 44,
                'x' to 45,
                'c' to 46,
                'v' to 47,
                'b' to 48,
                'n' to 49,
                'm' to 50,
            )

        private const val O_WRONLY = 1
        private const val O_NONBLOCK = 0x800
        private const val UI_SET_EVBIT = 0x40045564L
        private const val UI_SET_KEYBIT = 0x40045565L
        private const val UI_SET_ABSBIT = 0x40045567L
        private const val UI_DEV_SETUP = 0x405c5503L
        private const val UI_ABS_SETUP = 0x401c5504L
        private const val UI_DEV_CREATE = 0x5501L
        private const val UI_DEV_DESTROY = 0x5502L

        private val libc: LibC by lazy { Native.load("c", LibC::class.java) }

        /** Why no device can be made here, or null when it can. */
        fun unavailableReason(): String? {
            val dev = java.io.File("/dev/uinput")
            return when {
                !dev.exists() -> "no /dev/uinput"
                !dev.canWrite() -> "/dev/uinput is not writable (add the user to the uinput group)"
                else -> null
            }
        }

        fun open(): Uinput {
            val fd = libc.open("/dev/uinput", O_WRONLY or O_NONBLOCK)
            check(fd >= 0) { "cannot open /dev/uinput (${Native.getLastError()})" }

            fun ioctl(
                request: Long,
                arg: Long,
            ) = check(libc.ioctl(fd, NativeLong(request), arg) >= 0) { "uinput ioctl $request failed" }
            ioctl(UI_SET_EVBIT, EV_KEY.toLong())
            ioctl(UI_SET_KEYBIT, BTN_LEFT.toLong())
            ioctl(UI_SET_KEYBIT, BTN_RIGHT.toLong())
            val keys = listOf(KEY_LEFTCTRL, KEY_LEFTSHIFT, KEY_ESC) + LETTERS.values
            keys.forEach { ioctl(UI_SET_KEYBIT, it.toLong()) }
            ioctl(UI_SET_EVBIT, EV_ABS.toLong())
            for (axis in listOf(ABS_X, ABS_Y)) {
                ioctl(UI_SET_ABSBIT, axis.toLong())
                // struct uinput_abs_setup: u16 code, (pad), struct input_absinfo at 4:
                // s32 value, minimum, maximum, fuzz, flat, resolution.
                val setup = Memory(28).apply { clear() }
                setup.setShort(0, axis.toShort())
                setup.setInt(8, 0)
                setup.setInt(12, MAX)
                check(libc.ioctl(fd, NativeLong(UI_ABS_SETUP), setup) >= 0) { "UI_ABS_SETUP failed" }
            }
            // struct uinput_setup: struct input_id { u16 bustype, vendor, product, version },
            // char name[80], u32 ff_effects_max.
            val setup = Memory(92).apply { clear() }
            setup.setShort(0, 0x03) // BUS_USB
            setup.setShort(2, 0x1234)
            setup.setShort(4, 0x5678)
            setup.setShort(6, 1)
            setup.write(8, "Nucleus WebView torture pointer".toByteArray(), 0, 31)
            check(libc.ioctl(fd, NativeLong(UI_DEV_SETUP), setup) >= 0) { "UI_DEV_SETUP failed" }
            ioctl(UI_DEV_CREATE, 0L)
            return Uinput(fd)
        }
    }
}
