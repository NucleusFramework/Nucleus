package dev.nucleusframework.window.tao.headful

import dev.nucleusframework.window.tao.TaoEventCode
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

/**
 * #533 — a discrete GTK mouse-wheel event (`direction` set, delta `(0, 0)`)
 * must scroll Compose content. A physical mouse on a modern compositor often
 * emits `GDK_SCROLL_SMOOTH` instead, so this case synthesizes the discrete
 * payload GTK 3 actually produces for a classic wheel
 * (`gdkdevice-wayland.c` / `flush_discrete_scroll_event`).
 */
internal object LinuxDiscreteScrollHeadfulCases {
    fun all(): List<TaoWindowTestCase> =
        listOf(
            discreteWheelDownScrollsColumn(),
            smoothScrollStillWorks(),
            waylandNotchScrollsOnce(),
            firstX11NotchScrolls(),
            emptySmoothOnlyKeepsItsOwnDirection(),
        )

    private fun discreteWheelDownScrollsColumn(): TaoWindowTestCase {
        val scrollPx = AtomicInteger(0)
        val scrollMax = AtomicInteger(0)
        return TaoWindowTestCase(
            name = "#533 discrete GDK_SCROLL_DOWN (zero delta) scrolls a vertical column",
            skip = { linuxOnly() },
            // The suite's default DarkGray `fillMaxSize` Box is a Column
            // sibling of [content]; leaving it on would give this column
            // 0 height and the wheel would hit an unscrollable surface.
            paintDefaultBackground = false,
            content = { ScrollableColumn(scrollPx, scrollMax) },
        ) {
            awaitUntil("window mapped") { bounds() != null }
            awaitUntil("scrollable has overflow") { scrollMax.get() > 0 }
            settle()
            movePointerOverContent()
            val injected =
                LinuxGdkScrollProbe.inject(
                    handle = window.handle,
                    direction = LinuxGdkScrollProbe.DOWN,
                    x = TARGET_X,
                    y = TARGET_Y,
                )
            check(injected) { "nativeLinuxInjectGdkScroll returned false (window not realized?)" }
            awaitUntil("scroll offset advanced after discrete GDK_SCROLL_DOWN") {
                scrollPx.get() > 0
            }
        }
    }

    private fun smoothScrollStillWorks(): TaoWindowTestCase {
        val scrollPx = AtomicInteger(0)
        val scrollMax = AtomicInteger(0)
        return TaoWindowTestCase(
            name = "#533 GDK_SCROLL_SMOOTH (populated delta) still scrolls",
            skip = { linuxOnly() },
            paintDefaultBackground = false,
            content = { ScrollableColumn(scrollPx, scrollMax) },
        ) {
            awaitUntil("window mapped") { bounds() != null }
            awaitUntil("scrollable has overflow") { scrollMax.get() > 0 }
            settle()
            movePointerOverContent()
            val injected =
                LinuxGdkScrollProbe.inject(
                    handle = window.handle,
                    direction = LinuxGdkScrollProbe.SMOOTH,
                    deltaYMilli = SMOOTH_DELTA_Y_MILLI,
                    x = TARGET_X,
                    y = TARGET_Y,
                )
            check(injected) { "nativeLinuxInjectGdkScroll returned false (window not realized?)" }
            awaitUntil("scroll offset advanced after GDK_SCROLL_SMOOTH") {
                scrollPx.get() > 0
            }
        }
    }

    /**
     * On Wayland GDK sends a wheel notch as an emulated direction, then as the SMOOTH event with the real
     * delta (`flush_scroll_event`). The pair has to scroll as far as its SMOOTH event alone.
     */
    private fun waylandNotchScrollsOnce() =
        emulatedScrollCase("a Wayland wheel notch (emulated direction + GDK_SCROLL_SMOOTH) scrolls once") { scrollPx ->
            inject(LinuxGdkScrollProbe.SMOOTH)
            awaitUntil("scroll offset advanced after GDK_SCROLL_SMOOTH") { scrollPx.get() > 0 }
            settle()
            val once = scrollPx.get()

            inject(LinuxGdkScrollProbe.DOWN, emulated = true)
            inject(LinuxGdkScrollProbe.SMOOTH)
            awaitUntil("scroll offset advanced after the pair") { scrollPx.get() > once }
            settle()
            val pair = scrollPx.get() - once
            // The offset is rounded to whole pixels.
            check(abs(pair - once) <= 1) { "a notch scrolled $pair px, its SMOOTH event alone $once px" }
        }

    /**
     * On X11 the SMOOTH event comes first, and has no delta for the first notch after the pointer enters the
     * window: GDK has no earlier axis value to compare with. The emulated direction is all there is.
     */
    private fun firstX11NotchScrolls() =
        emulatedScrollCase(
            "the first X11 wheel notch (empty GDK_SCROLL_SMOOTH + emulated direction) scrolls",
        ) { scrollPx ->
            inject(LinuxGdkScrollProbe.SMOOTH, deltaYMilli = 0, timeMs = NOTCH_TIME_MS)
            inject(LinuxGdkScrollProbe.DOWN, emulated = true, timeMs = NOTCH_TIME_MS)
            awaitUntil("scroll offset advanced after the pair") { scrollPx.get() > 0 }
        }

    /**
     * An empty SMOOTH event also ends a touchpad scroll, so it only vouches for the direction sent at the same
     * time. The direction of a later notch is skipped, and so is one whose SMOOTH event has a delta.
     */
    private fun emptySmoothOnlyKeepsItsOwnDirection() =
        emulatedScrollCase("an empty GDK_SCROLL_SMOOTH keeps no emulated direction but its own") { scrollPx ->
            inject(LinuxGdkScrollProbe.SMOOTH, deltaYMilli = 0, timeMs = NOTCH_TIME_MS)
            inject(LinuxGdkScrollProbe.DOWN, emulated = true, timeMs = NOTCH_TIME_MS + 1)
            settle()
            check(scrollPx.get() == 0) { "the direction of another notch scrolled ${scrollPx.get()} px" }

            inject(LinuxGdkScrollProbe.SMOOTH, timeMs = NOTCH_TIME_MS)
            awaitUntil("scroll offset advanced after GDK_SCROLL_SMOOTH") { scrollPx.get() > 0 }
            settle()
            val once = scrollPx.get()
            inject(LinuxGdkScrollProbe.DOWN, emulated = true, timeMs = NOTCH_TIME_MS)
            settle()
            check(scrollPx.get() == once) { "the notch scrolled again, from $once to ${scrollPx.get()} px" }
        }

    private fun emulatedScrollCase(
        name: String,
        body: suspend TaoWindowTestScope.(scrollPx: AtomicInteger) -> Unit,
    ): TaoWindowTestCase {
        val scrollPx = AtomicInteger(0)
        val scrollMax = AtomicInteger(0)
        return TaoWindowTestCase(
            name = name,
            skip = { linuxOnly() },
            paintDefaultBackground = false,
            content = { ScrollableColumn(scrollPx, scrollMax) },
        ) {
            awaitUntil("window mapped") { bounds() != null }
            awaitUntil("scrollable has overflow") { scrollMax.get() > 0 }
            settle()
            movePointerOverContent()
            body(scrollPx)
        }
    }

    private fun TaoWindowTestScope.inject(
        direction: Int,
        deltaYMilli: Int = SMOOTH_DELTA_Y_MILLI,
        emulated: Boolean = false,
        timeMs: Int = 0,
    ) = check(
        LinuxGdkScrollProbe.inject(
            handle = window.handle,
            direction = direction,
            deltaYMilli = deltaYMilli,
            emulated = emulated,
            timeMs = timeMs,
            x = TARGET_X,
            y = TARGET_Y,
        ),
    ) { "nativeLinuxInjectGdkScroll returned false (window not realized, or the emulated flag did not take)" }

    /**
     * Place Compose's last pointer over the scrollable, through the same
     * CURSOR_MOVED wire the host uses for a real mouse. GTK motion injection
     * is unreliable as a send_event on Wayland; the discrete-scroll bug is
     * in the scroll handler, not the motion path.
     */
    private fun TaoWindowTestScope.movePointerOverContent() {
        val scale = window.scaleFactor
        val xFixed = (TARGET_X * scale * CURSOR_FIXED_SCALE).toInt()
        val yFixed = (TARGET_Y * scale * CURSOR_FIXED_SCALE).toInt()
        window.dispatch(TaoEventCode.CURSOR_MOVED, xFixed, yFixed)
    }

    private fun linuxOnly(): String? {
        val os = System.getProperty("os.name", "").lowercase()
        return if (os.contains("win") || os.contains("mac") || os.contains("darwin")) {
            "Linux only — discrete GdkEventScroll injection"
        } else {
            null
        }
    }

    private const val TARGET_X = 400
    private const val TARGET_Y = 300

    /** Must match `events.rs::CURSOR_FIXED_SCALE`. */
    private const val CURSOR_FIXED_SCALE = 1024f

    /** Thousandths: 1.0 in GDK's smooth-delta convention (positive Y = down). */
    private const val NOTCH_TIME_MS = 1_000
    private const val SMOOTH_DELTA_Y_MILLI = 1000
}
