package dev.nucleusframework.window.tao.headful

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import dev.nucleusframework.core.runtime.Platform
import dev.nucleusframework.window.TitleBar
import dev.nucleusframework.window.tao.TaoMonitors
import dev.nucleusframework.window.tao.ffi.NativeTaoWindowsDecoBridge
import dev.nucleusframework.window.tao.ffi.NativeTaoWindowsNativeViewBridge
import dev.nucleusframework.window.tao.scene.TaoPresentDiagnostics
import kotlinx.coroutines.delay
import java.awt.event.InputEvent
import java.awt.image.BufferedImage
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * A window whose frame is presented while part of it lies outside every
 * display must still hold that part's pixels.
 *
 * On Windows the compositor keeps one copy of each window and draws the
 * screen, the taskbar thumbnail, the Alt+Tab card and the window's own
 * animations from it. A present that only reaches the on-screen part of the
 * window leaves the rest of that copy unpainted: the window shows a white
 * band when it is dragged into view, and its thumbnail shows it even if it
 * never is. Nothing about the scene is wrong — the frame was rendered whole
 * — so only the pixels can tell.
 *
 * The cases park the window mostly past the right edge of the desktop,
 * present one frame of a known colour there, then read the window back:
 * through `PrintWindow(PW_RENDERFULLCONTENT)` (the compositor's copy, the
 * thumbnail's source) while it is still off-screen, and from the screen
 * once it has been moved into view without drawing anything new.
 */
internal object OffScreenPresentHeadfulCases {
    fun all(): List<TaoWindowTestCase> =
        listOf(
            aFramePresentedOffScreenIsWholeOnceInView(),
            movingAWindowThatOverhangsTheDesktopPresentsNoFrame(),
            draggingTheTitleBarOfAWindowThatOverhangsIsAsSmoothAsOnScreen(),
            aTransparentWindowStillRepaintsOnMove(),
            aTransparentWindowStillShowsWhatIsBehindIt(),
        )

    private fun skipReason(): String? =
        when {
            Platform.Current != Platform.Windows -> "Windows only: DWM's copy of a window is what the case reads"
            !NativeTaoWindowsNativeViewBridge.isLoaded -> "nucleus_tao_windows_native_view not loaded"
            else -> null
        }

    @Suppress("LongMethod") // one real-window scenario, read top to bottom
    private fun aFramePresentedOffScreenIsWholeOnceInView(): TaoWindowTestCase {
        val fill = mutableStateOf(BEFORE)
        val drawnFills = AtomicInteger()
        return TaoWindowTestCase(
            name = "windows a frame presented off-screen is whole once moved into view",
            skip = ::skipReason,
            size = DpSize(WINDOW_W_DP.dp, WINDOW_H_DP.dp),
            // The fill is the whole content: nothing else may cover or share it.
            paintDefaultBackground = false,
            content = {
                Box(
                    Modifier.fillMaxSize().drawBehind {
                        drawRect(fill.value)
                        // A band along the top: a copy that reaches DWM upside down shows it at the bottom.
                        drawRect(TOP_BAND, size = Size(size.width, TOP_BAND_DP.dp.toPx()))
                        if (fill.value == AFTER) drawnFills.incrementAndGet()
                    },
                )
            },
        ) {
            awaitUntil("window mapped") { window.hasRealFramePx() }
            settle()
            val hwnd = window.nativeHandle
            check(hwnd != 0L) { "no HWND" }
            window.setAlwaysOnTop(true)
            window.focus()
            settle()
            // The case's own first frame must be readable, or every verdict
            // below is about something else.
            val first = printClient(hwnd)
            dumpIfRequested("first", first)
            val firstCoverage = first?.coverage(EDGE_INSET_PX, BEFORE)
            check(firstCoverage != null && firstCoverage.ratio >= MIN_COVERAGE) {
                "the first frame, fully on-screen, does not read back: ${firstCoverage?.describe()}"
            }

            // The right edge of the whole desktop, so nothing lies beyond it.
            val monitors = TaoMonitors.all(window)
            val edge = monitors.maxBy { it.boundsPx.right }
            val desktopRight = edge.boundsPx.right
            val y = edge.workAreaPx.top + PARK_MARGIN_PX
            val width = requireNotNull(bounds())[2].toInt()
            val parkedX = desktopRight - VISIBLE_WHEN_PARKED_PX
            window.setOuterPositionPx(parkedX, y)
            awaitUntil("window parked past the desktop edge") { bounds()?.get(0)?.toInt() == parkedX }
            settle()

            // One frame, presented while most of the window is off-screen.
            fill.value = AFTER
            awaitUntil("the new fill was drawn") { drawnFills.get() > 0 }
            settle(PRESENT_SETTLE_MILLIS)

            // The part of the client area that was off-screen when it was
            // presented, in client px (the client area starts at the window
            // frame on the decorated window: the caption is client-drawn).
            val offScreenFromX = desktopRight - parkedX + EDGE_INSET_PX

            val mirroredWhileParked = TaoPresentDiagnostics.hasMirror(window.handle)
            val parkedCopy = printClient(hwnd)
            val parkedCoverage = parkedCopy?.coverage(offScreenFromX)

            // Minimized and restored to the same size with nothing to redraw:
            // no frame comes, and the mirror must come back on its own (a size
            // change takes it down, only the settle timer brings it back).
            window.setMinimized(true)
            awaitUntil("window minimized") { window.isMinimized }
            settle(PRESENT_SETTLE_MILLIS)
            window.setMinimized(false)
            awaitUntil("window restored") { !window.isMinimized && bounds()?.get(0)?.toInt() == parkedX }
            settle(MIRROR_RETURN_MILLIS)
            val restoredCopy = printClient(hwnd)
            val restoredCoverage = restoredCopy?.coverage(offScreenFromX)

            // Into view, read before the loop runs again: a drag outruns the
            // repaint the move schedules, so what the user sees while dragging
            // is what was presented while off-screen. The move is synchronous
            // (SetWindowPos on this thread) and so are both reads; the loop is
            // held for the compositor to show the moved window.
            val inViewX = edge.workAreaPx.left + PARK_MARGIN_PX
            window.setOuterPositionPx(inViewX, y)
            Thread.sleep(COMPOSE_WAIT_MILLIS)
            val rect = requireNotNull(bounds())
            check(rect[0].toInt() == inViewX) { "the window did not move into view: x=${rect[0]}" }
            val inViewCopy = printClient(hwnd)
            val screen = captureScreen(rect)

            dumpIfRequested("parked", parkedCopy)
            dumpIfRequested("in-view", inViewCopy)
            dumpIfRequested("screen", screen)
            val inViewCoverage = inViewCopy?.coverage(offScreenFromX)
            val screenCoverage = screen?.coverage(offScreenFromX)
            println(
                "[offscreen] desktopRight=$desktopRight parkedX=$parkedX " +
                    "dwmCopyParked=${parkedCoverage?.describe()} dwmCopyInView=${inViewCoverage?.describe()} " +
                    "screen=${screenCoverage?.describe()}",
            )
            // The band is where it was drawn, in the copy DWM keeps.
            val bandRow = TOP_BAND_PX_PROBE
            val bottomRow = (parkedCopy?.height ?: 0) - TOP_BAND_PX_PROBE
            val orientation =
                parkedCopy?.let { copy ->
                    val x = offScreenFromX + EDGE_INSET_PX
                    when {
                        !copy.pixel(x, bandRow).matches(TOP_BAND.toArgb()) ->
                            "the top band is not at the top of DWM's copy (#%08X)".format(copy.pixel(x, bandRow))
                        copy.pixel(x, bottomRow).matches(TOP_BAND.toArgb()) -> "DWM's copy is upside down"
                        else -> null
                    }
                }
            // Back fully on-screen, the mirror goes with the next frame: a window
            // within the desktop costs nothing more than the blt present.
            settle(PRESENT_SETTLE_MILLIS)
            val releasedInView =
                awaitUntilOrTimeout(MIRROR_RELEASE_MILLIS) { !TaoPresentDiagnostics.hasMirror(window.handle) }
            println(
                "[offscreen] mirroredWhileParked=$mirroredWhileParked releasedInView=$releasedInView " +
                    "dwmCopyRestored=${restoredCoverage?.describe()}",
            )
            val failures =
                listOfNotNull(
                    "no frame mirror while parked off-screen".takeUnless { mirroredWhileParked },
                    "the frame mirror outlived the window's return on-screen".takeUnless { releasedInView },
                    orientation,
                    parkedCoverage.failure("DWM's copy (taskbar thumbnail) while parked off-screen"),
                    restoredCoverage.failure("DWM's copy after a minimize and restore, still parked"),
                    inViewCoverage.failure("DWM's copy right after moving into view"),
                    screenCoverage.failure("the screen right after moving into view"),
                )
            check(failures.isEmpty()) { failures.joinToString("; ") }
        }
    }

    /**
     * A window dragged while part of it lies outside every display must move
     * as freely as one fully on-screen. The frame mirror already holds the
     * whole frame, off-screen part included, so a move needs no new frame;
     * answering each one with a present blocks the event loop on the vsync
     * swap between two `SetWindowPos`, and the drag drops to the refresh rate
     * and stutters.
     *
     * The case moves the window the same way twice, fully on-screen then
     * overhanging the right edge of the desktop, counting the frames presented
     * during each run and timing it; then reads the screen to check that the
     * part the moves brought into view still shows the frame presented while
     * it was off-screen. Back fully on-screen, the mirror must still go.
     */
    @Suppress("LongMethod") // one real-window scenario, read top to bottom
    private fun movingAWindowThatOverhangsTheDesktopPresentsNoFrame(): TaoWindowTestCase {
        val fill = mutableStateOf(BEFORE)
        return TaoWindowTestCase(
            name = "windows moving a window that overhangs the desktop presents no frame",
            skip = ::skipReason,
            size = DpSize(WINDOW_W_DP.dp, WINDOW_H_DP.dp),
            paintDefaultBackground = false,
            content = {
                Box(
                    Modifier.fillMaxSize().drawBehind {
                        drawRect(fill.value)
                        drawRect(TOP_BAND, size = Size(size.width, TOP_BAND_DP.dp.toPx()))
                    },
                )
            },
        ) {
            awaitUntil("window mapped") { window.hasRealFramePx() }
            settle()
            check(window.nativeHandle != 0L) { "no HWND" }
            window.setAlwaysOnTop(true)
            window.focus()
            settle()

            val edge = TaoMonitors.all(window).maxBy { it.boundsPx.right }
            val desktopRight = edge.boundsPx.right
            val y = edge.workAreaPx.top + PARK_MARGIN_PX

            val (onScreenFrames, onScreenMillis) = moveRun(edge.workAreaPx.left + PARK_MARGIN_PX + MOVE_SPAN_PX, y)

            // Park mostly off-screen and present one frame there: the mirror is
            // allocated, and shown once its settle timer fires.
            val parkedX = desktopRight - VISIBLE_WHEN_PARKED_PX
            window.setOuterPositionPx(parkedX, y)
            awaitUntil("window parked past the desktop edge") { bounds()?.get(0)?.toInt() == parkedX }
            settle()
            fill.value = AFTER
            awaitUntil("a frame mirror while parked") { TaoPresentDiagnostics.hasMirror(window.handle) }
            settle(MIRROR_RETURN_MILLIS)

            val (overhangFrames, overhangMillis) = moveRun(parkedX, y)
            val movedX = parkedX - MOVE_SPAN_PX
            val rect = requireNotNull(bounds())
            check(rect[0].toInt() == movedX) { "the window did not end the run at $movedX: x=${rect[0]}" }
            check(rect[0] + rect[2] > desktopRight) { "the run must end with the window still overhanging" }
            val stillMirrored = TaoPresentDiagnostics.hasMirror(window.handle)
            // The columns the moves brought into view: presented off-screen,
            // never redrawn since. Only the part now on-screen can be read.
            val screen = captureScreen(rect)
            dumpIfRequested("moved", screen)
            val revealed =
                screen?.coverageBetween(
                    fromX = desktopRight - parkedX + EDGE_INSET_PX,
                    toX = desktopRight - movedX - EDGE_INSET_PX,
                )

            // Fully back on-screen: the mirror goes with the frame that move brings.
            window.setOuterPositionPx(edge.workAreaPx.left + PARK_MARGIN_PX, y)
            val released =
                awaitUntilOrTimeout(MIRROR_RELEASE_MILLIS) { !TaoPresentDiagnostics.hasMirror(window.handle) }

            println(
                "[offscreen-move] onScreen: $onScreenFrames frames in ${onScreenMillis}ms; " +
                    "overhanging: $overhangFrames frames in ${overhangMillis}ms; " +
                    "stillMirrored=$stillMirrored revealed=${revealed?.describe()} releasedInView=$released",
            )
            val failures =
                listOfNotNull(
                    "moving the overhanging window presented $overhangFrames frames over $MOVE_STEPS moves"
                        .takeIf { overhangFrames > MAX_FRAMES_PER_RUN },
                    "moving the window on-screen presented $onScreenFrames frames over $MOVE_STEPS moves"
                        .takeIf { onScreenFrames > MAX_FRAMES_PER_RUN },
                    "the frame mirror went away while the window still overhangs".takeUnless { stillMirrored },
                    revealed.failure("the screen after moving the overhanging window further into view"),
                    "the frame mirror outlived the window's return on-screen".takeUnless { released },
                )
            check(failures.isEmpty()) { failures.joinToString("; ") }
        }
    }

    /**
     * Moves the window left [MOVE_STEPS] steps from [fromX], letting the loop
     * run between two the way a drag's modal loop does, and returns the frames
     * presented meanwhile and how long the moves took.
     */
    private suspend fun TaoWindowTestScope.moveRun(
        fromX: Int,
        y: Int,
    ): Pair<Int, Long> {
        window.setOuterPositionPx(fromX, y)
        awaitUntil("window at the run's start") { bounds()?.get(0)?.toInt() == fromX }
        settle(PRESENT_SETTLE_MILLIS)
        val before = TaoPresentDiagnostics.presentCount(window.handle)
        val start = System.nanoTime()
        for (step in 1..MOVE_STEPS) {
            window.setOuterPositionPx(fromX - step * MOVE_STEP_PX, y)
            delay(1)
        }
        val millis = (System.nanoTime() - start) / 1_000_000
        settle(PRESENT_SETTLE_MILLIS)
        return (TaoPresentDiagnostics.presentCount(window.handle) - before) to millis
    }

    /**
     * The same as [movingAWindowThatOverhangsTheDesktopPresentsNoFrame] under
     * real input: the title bar pressed and dragged by the AWT Robot
     * (`SendInput`), so DefWindowProc runs its own modal move loop, as under
     * the user's mouse. The pointer moves every couple of milliseconds, faster
     * than the display refreshes. The same drag runs fully on-screen first:
     * overhanging, the window must follow the pointer through as many
     * positions and present no more frames. A frame per move blocks the loop
     * on the vsync swap, the moves pile up, and the window jumps after the
     * pointer (measured before the fix: 7 positions for 60 pointer moves,
     * against 30).
     */
    @Suppress("LongMethod") // one real-window scenario, read top to bottom
    private fun draggingTheTitleBarOfAWindowThatOverhangsIsAsSmoothAsOnScreen(): TaoWindowTestCase {
        val fill = mutableStateOf(BEFORE)
        return TaoWindowTestCase(
            name = "windows dragging the title bar of a window that overhangs the desktop is as smooth as on-screen",
            skip = ::skipReason,
            size = DpSize(DRAG_WINDOW_W_DP.dp, WINDOW_H_DP.dp),
            paintDefaultBackground = false,
            content = {
                TitleBar()
                Box(Modifier.fillMaxSize().drawBehind { drawRect(fill.value) })
            },
        ) {
            awaitUntil("window mapped") { window.hasRealFramePx() }
            window.setAlwaysOnTop(true)
            window.focus()
            settle()
            val edge = TaoMonitors.all(window).maxBy { it.boundsPx.right }
            val desktopRight = edge.boundsPx.right
            val y = edge.workAreaPx.top + PARK_MARGIN_PX
            val awtScale =
                java.awt.GraphicsEnvironment
                    .getLocalGraphicsEnvironment()
                    .defaultScreenDevice.defaultConfiguration.defaultTransform.scaleX

            fun awt(px: Int) = (px / awtScale).roundToInt()

            val hwnd = window.nativeHandle
            val grabY = y + (TITLE_GRAB_DP * window.scaleFactor).roundToInt()

            // Drags the caption left from the window at [fromX]: (frames presented, positions seen).
            suspend fun drag(fromX: Int): Pair<Int, Int> {
                val grabX = fromX + VISIBLE_WHEN_DRAGGED_PX / 3
                val before = TaoPresentDiagnostics.presentCount(window.handle)
                val positions =
                    HeadfulRobot.inject(timeoutMillis = DRAG_TIMEOUT_MILLIS) { robot ->
                        robot.mouseMove(awt(grabX), awt(grabY))
                        Thread.sleep(DRAG_PAUSE_MILLIS)
                        HeadfulRobot.notePress()
                        robot.mousePress(InputEvent.BUTTON1_DOWN_MASK)
                        Thread.sleep(DRAG_PAUSE_MILLIS)
                        val seen = HashSet<Long>()
                        val autoDelay = robot.autoDelay
                        robot.autoDelay = 0
                        try {
                            for (step in 1..DRAG_STEPS) {
                                robot.mouseMove(awt(grabX - step * DRAG_STEP_PX), awt(grabY))
                                NativeTaoWindowsDecoBridge.nativeGetWindowRect(hwnd)?.let { seen += it[0] }
                                Thread.sleep(DRAG_STEP_MILLIS)
                            }
                        } finally {
                            robot.autoDelay = autoDelay
                        }
                        // The loop catches up with the pointer before the release.
                        Thread.sleep(DRAG_PAUSE_MILLIS)
                        robot.mouseRelease(InputEvent.BUTTON1_DOWN_MASK)
                        HeadfulRobot.noteRelease()
                        seen.size
                    }
                checkNotNull(positions) { HeadfulRobot.unavailableReason ?: "the drag could not be injected" }
                settle(PRESENT_SETTLE_MILLIS)
                val moved = requireNotNull(bounds())[0].toInt()
                check(
                    moved < fromX,
                ) { "the drag did not move the window: x=$fromX -> $moved (${HeadfulRobot.lastAimReport})" }
                return (TaoPresentDiagnostics.presentCount(window.handle) - before) to positions
            }

            val onScreenX = edge.workAreaPx.left + PARK_MARGIN_PX + DRAG_STEPS * DRAG_STEP_PX
            window.setOuterPositionPx(onScreenX, y)
            awaitUntil("window on-screen") { bounds()?.get(0)?.toInt() == onScreenX }
            settle(PRESENT_SETTLE_MILLIS)
            val (onScreenFrames, onScreenPositions) = drag(onScreenX)

            val parkedX = desktopRight - VISIBLE_WHEN_DRAGGED_PX
            window.setOuterPositionPx(parkedX, y)
            awaitUntil("window parked past the desktop edge") { bounds()?.get(0)?.toInt() == parkedX }
            settle()
            fill.value = AFTER
            awaitUntil("a frame mirror while parked") { TaoPresentDiagnostics.hasMirror(window.handle) }
            settle(MIRROR_RETURN_MILLIS)
            val (overhangFrames, overhangPositions) = drag(parkedX)

            val rect = requireNotNull(bounds())
            val movedX = rect[0].toInt()
            val screen = captureScreen(rect)
            dumpIfRequested("dragged", screen)
            val revealed =
                screen?.coverageBetween(
                    fromX = desktopRight - parkedX + EDGE_INSET_PX,
                    toX = desktopRight - movedX - EDGE_INSET_PX,
                    fromY = ((TITLE_BAR_DP + TITLE_GRAB_DP) * window.scaleFactor).roundToInt(),
                )
            println(
                "[offscreen-drag] $DRAG_STEPS pointer moves; onScreen: $onScreenFrames frames, " +
                    "$onScreenPositions positions; overhanging: $overhangFrames frames, $overhangPositions positions " +
                    "(x $parkedX -> $movedX); revealed=${revealed?.describe()}",
            )
            val failures =
                listOfNotNull(
                    "the window went fully on-screen: the drag must end overhanging"
                        .takeIf { rect[0] + rect[2] <= desktopRight },
                    (
                        "overhanging, the window followed the pointer through $overhangPositions positions " +
                            "against $onScreenPositions on-screen"
                    ).takeIf { overhangPositions < onScreenPositions * MIN_POSITION_RATIO },
                    "overhanging, the drag presented $overhangFrames frames against $onScreenFrames on-screen"
                        .takeIf { overhangFrames > onScreenFrames + MAX_FRAMES_PER_RUN },
                    revealed.failure("the screen after dragging the overhanging window further into view"),
                )
            check(failures.isEmpty()) { failures.joinToString("; ") }
        }
    }

    /**
     * A window that cannot have a frame mirror (per-pixel alpha) keeps
     * answering every move with a frame, as before the mirror change: what DWM
     * holds of it was clipped at the desktop's edge, and the part a move
     * brings into view would otherwise stay unpainted.
     */
    @Suppress("LongMethod") // one real-window scenario, read top to bottom
    private fun aTransparentWindowStillRepaintsOnMove(): TaoWindowTestCase {
        val fill = mutableStateOf(BEFORE)
        return TaoWindowTestCase(
            name = "windows a transparent window still repaints on move",
            skip = ::skipReason,
            transparent = true,
            paintDefaultBackground = false,
            size = DpSize(WINDOW_W_DP.dp, WINDOW_H_DP.dp),
            content = {
                Box(
                    Modifier.fillMaxSize().drawBehind {
                        drawRect(fill.value)
                        drawRect(TOP_BAND, size = Size(size.width, TOP_BAND_DP.dp.toPx()))
                    },
                )
            },
        ) {
            awaitUntil("window mapped") { window.hasRealFramePx() }
            window.setAlwaysOnTop(true)
            window.focus()
            settle(TRANSPARENT_SETTLE_MILLIS)
            val edge = TaoMonitors.all(window).maxBy { it.boundsPx.right }
            val desktopRight = edge.boundsPx.right
            val y = edge.workAreaPx.top + PARK_MARGIN_PX
            val parkedX = desktopRight - VISIBLE_WHEN_PARKED_PX
            window.setOuterPositionPx(parkedX, y)
            awaitUntil("window parked past the desktop edge") { bounds()?.get(0)?.toInt() == parkedX }
            settle()
            // Presented clipped: no mirror can cover it.
            fill.value = AFTER
            settle(PRESENT_SETTLE_MILLIS)
            val mirrored = TaoPresentDiagnostics.hasMirror(window.handle)

            val (clippedFrames, clippedMillis) = moveRun(parkedX, y)
            val movedX = parkedX - MOVE_SPAN_PX
            val clippedRect = requireNotNull(bounds())
            val clippedScreen = captureScreen(clippedRect)
            dumpIfRequested("transparent-moved", clippedScreen)
            val revealed =
                clippedScreen?.coverageBetween(
                    fromX = desktopRight - parkedX + EDGE_INSET_PX,
                    toX = desktopRight - movedX - EDGE_INSET_PX,
                )

            println(
                "[offscreen-transparent] mirrored=$mirrored clipped: $clippedFrames frames in ${clippedMillis}ms " +
                    "revealed=${revealed?.describe()}",
            )
            val failures =
                listOfNotNull(
                    "a transparent window got a frame mirror".takeIf { mirrored },
                    "moving the clipped transparent window presented no frame".takeIf { clippedFrames == 0 },
                    revealed.failure("the screen after moving the clipped transparent window into view"),
                )
            check(failures.isEmpty()) { failures.joinToString("; ") }
        }
    }

    /**
     * The present path has to keep per-pixel alpha: a transparent window's
     * clear pixels show whatever is behind it, not black and not a fill. The
     * case grabs the same screen region with the window over it and with the
     * window moved away; the clear half must match between the two, the
     * opaque half must not.
     */
    private fun aTransparentWindowStillShowsWhatIsBehindIt(): TaoWindowTestCase =
        TaoWindowTestCase(
            name = "windows a transparent window still shows what is behind it",
            skip = ::skipReason,
            transparent = true,
            paintDefaultBackground = false,
            size = DpSize(WINDOW_W_DP.dp, WINDOW_H_DP.dp),
            content = {
                Box(
                    Modifier.fillMaxSize().drawBehind {
                        drawRect(AFTER, topLeft = Offset(size.width / 2, 0f), size = Size(size.width / 2, size.height))
                    },
                )
            },
        ) {
            awaitUntil("window mapped") { window.hasRealFramePx() }
            window.setAlwaysOnTop(true)
            window.focus()
            settle(TRANSPARENT_SETTLE_MILLIS)
            val rect = requireNotNull(bounds())
            val over = requireNotNull(captureScreen(rect)) { "the screen could not be read" }
            val monitor = TaoMonitors.all(window).maxBy { it.boundsPx.right }
            window.setOuterPositionPx(monitor.boundsPx.right + PARK_MARGIN_PX, rect[1].toInt())
            settle(PRESENT_SETTLE_MILLIS)
            val behind = requireNotNull(captureScreen(rect)) { "the screen could not be read" }
            window.setOuterPositionPx(rect[0].toInt(), rect[1].toInt())
            dumpIfRequested("transparent-over", over)
            dumpIfRequested("transparent-behind", behind)

            // Inset well past the window frame and the halves' seam.
            val inset = (FRAME_INSET_DP * window.scaleFactor.coerceAtLeast(1f)).roundToInt()
            val clearHalf = sameRatio(over, behind, inset, over.width / 2 - inset, inset)
            val opaqueHalf = sameRatio(over, behind, over.width / 2 + inset, over.width - inset, inset)
            println("[transparent] clearHalfSameAsBehind=$clearHalf opaqueHalfSameAsBehind=$opaqueHalf")
            check(clearHalf >= MIN_COVERAGE) {
                "the clear half of a transparent window hides what is behind it: only $clearHalf of it matches"
            }
            check(opaqueHalf < 1 - MIN_COVERAGE) { "the opaque half is not drawn: $opaqueHalf of it is the backdrop" }
        }

    /** Share of the pixels in columns [fromX, toX) (rows inset by [inset]) that are equal in [a] and [b]. */
    private fun sameRatio(
        a: ClientPixels,
        b: ClientPixels,
        fromX: Int,
        toX: Int,
        inset: Int,
    ): Double {
        var same = 0
        var total = 0
        for (y in inset until a.height - inset step SAMPLE_STEP_PX) {
            for (x in fromX until toX step SAMPLE_STEP_PX) {
                total++
                if (a.pixel(x, y).matches(b.pixel(x, y))) same++
            }
        }
        return if (total == 0) 0.0 else same.toDouble() / total
    }

    /** `-Dnucleus.tao.headful.offscreenDumpDir=<dir>` writes every capture there as a PNG. */
    private fun dumpIfRequested(
        name: String,
        pixels: ClientPixels?,
    ) {
        val dir = System.getProperty("nucleus.tao.headful.offscreenDumpDir") ?: return
        if (pixels == null) return
        val image = BufferedImage(pixels.width, pixels.height, BufferedImage.TYPE_INT_ARGB)
        image.setRGB(0, 0, pixels.width, pixels.height, pixels.argb, pixels.offset, pixels.width)
        java.io.File(dir).mkdirs()
        javax.imageio.ImageIO.write(image, "png", java.io.File(dir, "$name.png"))
    }

    /**
     * The screen under the window's outer [rect] (physical px). Not the AWT
     * Robot: it works in its own DPI space and omits layered windows.
     */
    private fun captureScreen(rect: LongArray): ClientPixels? =
        NativeTaoWindowsNativeViewBridge
            .nativeDiagCaptureScreen(rect[0].toInt(), rect[1].toInt(), rect[2].toInt(), rect[3].toInt())
            ?.let { ClientPixels(width = it[0], height = it[1], argb = it, offset = 2) }

    private fun printClient(hwnd: Long): ClientPixels? =
        NativeTaoWindowsNativeViewBridge.nativeDiagPrintClient(hwnd)?.let {
            ClientPixels(width = it[0], height = it[1], argb = it, offset = 2)
        }

    private class ClientPixels(
        val width: Int,
        val height: Int,
        val argb: IntArray,
        val offset: Int,
    ) {
        fun pixel(
            x: Int,
            y: Int,
        ): Int = argb[offset + y * width + x]

        /** How much of the client from [fromX] rightwards (inset from the edges) shows [color]. */
        fun coverage(
            fromX: Int,
            color: Color = AFTER,
        ): Coverage = coverageBetween(fromX, width - EDGE_INSET_PX, color = color)

        /** How much of the client in columns [fromX, toX) (rows inset from the edges) shows [color]. */
        fun coverageBetween(
            fromX: Int,
            toX: Int,
            fromY: Int = BELOW_TOP_BAND_PX,
            color: Color = AFTER,
        ): Coverage {
            var matching = 0
            var total = 0
            var firstMiss: Int? = null
            // Below the top band (up to 2x scale).
            for (y in fromY until height - EDGE_INSET_PX step SAMPLE_STEP_PX) {
                for (x in fromX until toX step SAMPLE_STEP_PX) {
                    val pixel = argb[offset + y * width + x]
                    total++
                    if (pixel.matches(color.toArgb())) {
                        matching++
                    } else if (firstMiss == null) {
                        firstMiss = pixel
                    }
                }
            }
            return Coverage(matching, total, firstMiss)
        }
    }

    private class Coverage(
        val matching: Int,
        val total: Int,
        val firstMiss: Int?,
    ) {
        val ratio: Double get() = if (total == 0) 0.0 else matching.toDouble() / total

        fun describe(): String =
            "${"%.3f".format(ratio)} ($matching/$total" +
                (firstMiss?.let { ", e.g. #%08X".format(it) } ?: "") + ")"
    }

    private fun Coverage?.failure(where: String): String? =
        when {
            this == null -> "$where could not be read"
            total == 0 -> "$where had no pixel to sample"
            ratio < MIN_COVERAGE -> "$where shows the presented frame on only ${describe()} of the off-screen part"
            else -> null
        }

    private fun Int.matches(expected: Int): Boolean =
        channelClose(this shr 16, expected shr 16) &&
            channelClose(this shr 8, expected shr 8) &&
            channelClose(this, expected)

    private fun channelClose(
        a: Int,
        b: Int,
    ): Boolean = abs((a and 0xFF) - (b and 0xFF)) <= CHANNEL_TOLERANCE

    private val BEFORE = Color(0xFF8E24AA)
    private val TOP_BAND = Color(0xFF43A047)
    private val AFTER = Color(0xFF1E88E5)

    private const val WINDOW_W_DP = 480
    private const val TOP_BAND_DP = 24
    private const val TOP_BAND_PX_PROBE = 6
    private const val BELOW_TOP_BAND_PX = 2 * TOP_BAND_DP + 8
    private const val FRAME_INSET_DP = 16
    private const val WINDOW_H_DP = 320
    private const val VISIBLE_WHEN_PARKED_PX = 120
    private const val PARK_MARGIN_PX = 80
    private const val EDGE_INSET_PX = 8
    private const val SAMPLE_STEP_PX = 4
    private const val PRESENT_SETTLE_MILLIS = 400L
    private const val MIRROR_RELEASE_MILLIS = 2_000L

    /** The mirror's settle timer (200 ms) plus composition slack. */
    private const val MIRROR_RETURN_MILLIS = 600L
    private const val COMPOSE_WAIT_MILLIS = 150L
    private const val TRANSPARENT_SETTLE_MILLIS = 1_000L
    private const val CHANNEL_TOLERANCE = 6
    private const val MIN_COVERAGE = 0.98
    private const val MOVE_STEPS = 40
    private const val MOVE_STEP_PX = 3
    private const val MOVE_SPAN_PX = MOVE_STEPS * MOVE_STEP_PX

    /** Slack for an unrelated frame (focus, caret) landing during a run. */
    private const val MAX_FRAMES_PER_RUN = 3
    private const val DRAG_WINDOW_W_DP = 800
    private const val VISIBLE_WHEN_DRAGGED_PX = 300
    private const val TITLE_BAR_DP = 40
    private const val TITLE_GRAB_DP = 12
    private const val DRAG_STEPS = 60
    private const val DRAG_STEP_PX = 4
    private const val DRAG_STEP_MILLIS = 2L
    private const val DRAG_PAUSE_MILLIS = 150L
    private const val DRAG_TIMEOUT_MILLIS = 15_000L
    private const val MIN_POSITION_RATIO = 0.6
}
