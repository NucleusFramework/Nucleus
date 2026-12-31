@file:OptIn(InternalComposeUiApi::class, androidx.compose.ui.ExperimentalComposeUiApi::class)

package dev.nucleusframework.window.tao.scene

import androidx.compose.runtime.Composable
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.platform.PlatformContext
import androidx.compose.ui.platform.PlatformTextInputMethodRequest
import androidx.compose.ui.scene.ComposeScene
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsOwner
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.WindowExceptionHandler
import dev.nucleusframework.core.runtime.Platform
import dev.nucleusframework.window.tao.GlobalLayoutDirection
import dev.nucleusframework.window.tao.TaoPointerScrollEvent
import dev.nucleusframework.window.tao.dispatch.TaoMainDispatcher
import dev.nucleusframework.window.tao.event.TaoDirectManipulationEvent
import dev.nucleusframework.window.tao.event.TaoSyntheticMouseWheelEvent
import dev.nucleusframework.window.tao.event.dispatchNativeKeyEvent
import dev.nucleusframework.window.tao.event.dispatchTrackpadPan
import dev.nucleusframework.window.tao.event.dispatchTrackpadScale
import dev.nucleusframework.window.tao.event.taoKeyboardModifiers
import dev.nucleusframework.window.tao.ffi.TaoNativeWireFormat
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.Picture
import org.jetbrains.skia.Rect
import org.jetbrains.skia.Surface
import kotlin.coroutines.CoroutineContext

/**
 * Offscreen test harness for the Tao Compose backend — the stage-1 tier of the
 * testing pyramid (see JetBrains' Compose Desktop / kotlin-desktop-toolkit
 * test layout): thousands of fast, deterministic tests against the same
 * ComposeScene plumbing the real host drives, with no native window, no JNI
 * and no display.
 *
 * What is production code here (the code under test):
 * - the event-translation layer: [dispatchNativeKeyEvent], [taoKeyboardModifiers],
 *   [TaoSyntheticMouseWheelEvent], mac/linux key tables;
 * - the CPU record path [recordSceneToPicture] the host uses for every frame;
 * - the `CanvasLayersComposeScene` configuration mirrored from
 *   `TaoComposeSceneHost.attach()` (same scene type, same clock/dispatcher
 *   context shape).
 *
 * What is replicated from the host (kept in sync deliberately): the thin
 * `sendPointerEvent` dispatch shapes of `onPointerMove` / `onPointerButton` /
 * `onPointerScroll`, including the cursor-move-before-click and press-dedup
 * guards and the sub-pixel deadband ([TaoPointerDeadband], #615), so a
 * regression in those contracts fails here first.
 *
 * Time is fully synthetic: [frame] advances a virtual clock, pumps the
 * single-threaded dispatcher, delivers frame-clock ticks and
 * records the scene through [recordSceneToPicture] — one call, one frame,
 * bit-for-bit reproducible.
 */
internal fun runTaoSceneTest(
    width: Int = 400,
    height: Int = 300,
    density: Float = 1f,
    architectureComponents: TaoArchitectureComponents? = null,
    block: TaoSceneTestScope.() -> Unit,
) {
    // The test thread drains Dispatchers.Main, as the Tao main thread does in an app: without it,
    // Compose's postDelayed blocks (Dispatchers.Main under the AWT-toolkit-free patch) and their
    // snapshot apply notifications run on TaoMainDispatcher's fallback thread, concurrently with
    // the scene.
    val endMainDrain = TaoMainDispatcher.beginExternalDrain()
    try {
        val scope = TaoSceneTestScope(width, height, density, architectureComponents)
        try {
            scope.block()
        } finally {
            scope.close()
        }
    } finally {
        endMainDrain()
    }
}

/**
 * Manually pumped dispatcher — the test thread runs every task, but tasks may
 * be ENQUEUED from other threads (coroutine resumptions can hop through
 * Dispatchers.Default internals), so the queue must be thread-safe: an
 * unsynchronized ArrayDeque here caused rare cross-thread corruption (NPE in
 * pump, dropped frames, scroll residue) under load. Same model as
 * TaoMainDispatcher's ConcurrentLinkedQueue.
 *
 * Also implements [Delay] against the harness's VIRTUAL clock. Without it,
 * every `delay` / `withTimeout` inside scene code (most notably Compose's
 * MouseWheelScrollingLogic) falls back to kotlinx's DefaultExecutor — REAL
 * time on another thread — while [TaoSceneTestScope.frame] advances a
 * synthetic clock with no wall-time in between. On a loaded runner the
 * pending real-time resumption fires after `frameUntilIdle` has already
 * declared the scene quiet, leaving a scroll animation half-applied (the
 * rare 8px residue in the wheel-scroll symmetry test). Timers keyed on the
 * virtual clock make those paths deterministic: [advanceTo] releases due
 * timers into the ordinary queue, where the test thread pumps them.
 */
@OptIn(kotlinx.coroutines.InternalCoroutinesApi::class)
private class QueueDispatcher :
    CoroutineDispatcher(),
    kotlinx.coroutines.Delay {
    private val queue = java.util.concurrent.ConcurrentLinkedQueue<Runnable>()

    private class TimedTask(
        val deadlineNanos: Long,
        val sequence: Long,
        val task: Runnable,
    ) : Comparable<TimedTask> {
        override fun compareTo(other: TimedTask): Int {
            val byDeadline = deadlineNanos.compareTo(other.deadlineNanos)
            return if (byDeadline != 0) byDeadline else sequence.compareTo(other.sequence)
        }
    }

    private val timers = java.util.concurrent.PriorityBlockingQueue<TimedTask>()
    private val timerSequence =
        java.util.concurrent.atomic
            .AtomicLong()

    @Volatile
    private var nowNanos = 0L

    private val ownerThread: Thread = Thread.currentThread()

    /**
     * Tasks enqueued from a thread other than the test thread, and which threads they came from.
     * These run on real time rather than the virtual clock (e.g. a `withTimeout` inside
     * `FlushCoroutineDispatcher`-wrapped scene code times out on kotlinx's DefaultExecutor), so
     * they are the first suspect when a scene test is flaky. Reported in failure messages.
     */
    val crossThreadDispatches =
        java.util.concurrent.atomic
            .AtomicInteger()
    val crossThreadSources: MutableSet<String> =
        java.util.concurrent.ConcurrentHashMap
            .newKeySet()

    override fun dispatch(
        context: CoroutineContext,
        block: Runnable,
    ) {
        if (Thread.currentThread() !== ownerThread) {
            crossThreadDispatches.incrementAndGet()
            crossThreadSources += Thread.currentThread().name
        }
        queue.add(block)
    }

    override fun scheduleResumeAfterDelay(
        timeMillis: Long,
        continuation: kotlinx.coroutines.CancellableContinuation<Unit>,
    ) {
        val timed =
            TimedTask(
                deadlineNanos = nowNanos + timeMillis * 1_000_000L,
                sequence = timerSequence.incrementAndGet(),
                task =
                    Runnable {
                        with(continuation) { resumeUndispatched(Unit) }
                    },
            )
        timers.add(timed)
        continuation.invokeOnCancellation { timers.remove(timed) }
    }

    override fun invokeOnTimeout(
        timeMillis: Long,
        block: Runnable,
        context: CoroutineContext,
    ): kotlinx.coroutines.DisposableHandle {
        val timed =
            TimedTask(
                deadlineNanos = nowNanos + timeMillis * 1_000_000L,
                sequence = timerSequence.incrementAndGet(),
                task = block,
            )
        timers.add(timed)
        return kotlinx.coroutines.DisposableHandle { timers.remove(timed) }
    }

    /** Releases every timer due at [timeNanos] into the pump queue. */
    fun advanceTo(timeNanos: Long) {
        nowNanos = timeNanos
        var head = timers.peek()
        while (head != null && head.deadlineNanos <= timeNanos) {
            timers.remove(head)
            queue.add(head.task)
            head = timers.peek()
        }
    }

    /** True when a timer is due within [horizonNanos] of the current virtual time. */
    fun hasTimerWithin(horizonNanos: Long): Boolean {
        val head = timers.peek() ?: return false
        return head.deadlineNanos - nowNanos <= horizonNanos
    }

    fun pump(): Boolean {
        var ran = false
        while (true) {
            val task = queue.poll() ?: break
            task.run()
            ran = true
        }
        return ran
    }
}

internal class TaoSceneTestScope(
    val width: Int,
    val height: Int,
    val density: Float,
    /**
     * The window's owner, wired like the hosts wire theirs; null leaves the
     * scene on Compose's process-wide fallback, as the hosts once did.
     */
    private val architectureComponents: TaoArchitectureComponents? = null,
) {
    private val dispatcher = QueueDispatcher()
    private var timeNanos = 0L
    private var invalidated = false

    /** Times [frameUntilIdle] gave up at its frame cap with the scene still busy. */
    private var idleCapHits = 0

    /** Captured through the same PlatformContext hook the host exposes. */
    private val owners = mutableListOf<SemanticsOwner>()

    /** The production window-info implementation, configured like the host does on attach/resize. */
    val windowInfo: TaoWindowInfo =
        TaoWindowInfo().apply {
            isWindowFocused = true
            containerSize = IntSize(width, height)
            containerDpSize = DpSize((width / density).dp, (height / density).dp)
        }

    private val platformContext =
        object : TaoPlatformContextBase() {
            override val sceneScale: Float get() = this@TaoSceneTestScope.density

            override val windowInfo: TaoWindowInfo = this@TaoSceneTestScope.windowInfo

            override val architectureComponentsOwner =
                this@TaoSceneTestScope.architectureComponents?.owner ?: super.architectureComponentsOwner

            // Mirrors `TaoPlatformContext.startInputMethod`: publish the text-input
            // session request so IME callbacks can edit the focused field, clear it
            // when the session ends (focus loss / field disposal).
            override suspend fun startInputMethod(request: PlatformTextInputMethodRequest): Nothing {
                inputMethodRequest = request
                imeSession.onInputSession(request)
                try {
                    awaitCancellation()
                } finally {
                    inputMethodRequest = null
                    imeSession.onInputSession(null)
                }
            }

            override val semanticsOwnerListener =
                object : PlatformContext.SemanticsOwnerListener {
                    override fun onSemanticsOwnerAppended(semanticsOwner: SemanticsOwner) {
                        owners += semanticsOwner
                    }

                    override fun onSemanticsOwnerRemoved(semanticsOwner: SemanticsOwner) {
                        owners -= semanticsOwner
                    }

                    override fun onSemanticsChange(semanticsOwner: SemanticsOwner) = Unit

                    override fun onLayoutChange(
                        semanticsOwner: SemanticsOwner,
                        semanticsNodeId: Int,
                    ) = Unit
                }
        }

    private val sceneBundle: TaoSceneBundle =
        canvasLayersSceneBundle(
            coroutineContext = dispatcher,
            density = Density(density),
            layoutDirection = GlobalLayoutDirection,
            size = IntSize(width, height),
            platformContext = platformContext,
            requestFrame = { invalidated = true },
        )

    val scene: ComposeScene get() = sceneBundle.scene

    /**
     * Mirrors [TaoSceneBundle.renderOverlay] — what a popup layer paints into
     * the same picture *after* its scene (the scrims of the layers stacked
     * above it). Recorded inside the frame, so it counts towards the picture's
     * op count exactly as it does in production.
     */
    var renderOverlay: ((org.jetbrains.skia.Canvas) -> Unit)?
        get() = sceneBundle.renderOverlay
        set(value) {
            sceneBundle.renderOverlay = value
        }

    /**
     * Mirrors the scene host's `exceptionHandler` field (#621): installed on the
     * bundle, so frames go through the production guard in
     * [TaoSceneBundle.render], and consulted at the input / IME entry points the
     * host guards in `DecoratedWindow`. `null` — the default — propagates, like
     * a window whose app installed no factory and whose default one rethrows.
     */
    var exceptionHandler: WindowExceptionHandler? = null
        set(value) {
            field = value
            sceneBundle.exceptionHandler = value
        }

    /** See [TaoSceneBundle.isRecomposerAlive] — false once the scene can no longer recompose. */
    val isRecomposerAlive: Boolean get() = sceneBundle.isRecomposerAlive

    /** True while the scene has asked for another frame — the host's repaint signal. */
    val isSceneInvalidated: Boolean get() = invalidated

    // ── Host-mirrored pointer state (same guards as TaoComposeSceneHost) ────
    private val pointerDeadband = TaoPointerDeadband()
    private var hasReceivedCursorMove = false
    private var isPressed = false
    private var modifierState = 0

    // Manual clock of the scroll routers, advanced by their timers when fired.
    private var routerNowMillis = 0L

    /** A router's deferred PanEnd, fired by hand (see [elapsePanGrace]); one slot per router. */
    private inner class ManualPanTimer {
        private var pending: (() -> Unit)? = null
        private var fireAtMillis = 0L

        fun schedule(
            delayMillis: Long,
            action: () -> Unit,
        ): () -> Unit {
            fireAtMillis = routerNowMillis + delayMillis
            pending = action
            return { if (pending === action) pending = null }
        }

        fun fire() {
            val action = pending ?: return
            pending = null
            routerNowMillis = fireAtMillis
            action()
        }
    }

    private val scrollTarget =
        object : TaoSceneScrollRouter.Target {
            override val scene: ComposeScene get() = this@TaoSceneTestScope.scene
            override val scale: Float get() = density
        }

    private val panTimer = ManualPanTimer()
    private val legacyPanTimer = ManualPanTimer()
    private val scrollRouter =
        TaoSceneScrollRouter(scrollTarget, panTimer::schedule, panEnabled = true, clock = { routerNowMillis })
    private val legacyScrollRouter =
        TaoSceneScrollRouter(scrollTarget, legacyPanTimer::schedule, panEnabled = false, clock = { routerNowMillis })

    // The Windows host's touchpad input (#706), on this scene: its debounce
    // runs on the virtual clock, its pan end on a timer fired by hand.
    private val touchpadPanTimer = ManualPanTimer()
    private val touchpad =
        TaoWindowsTouchpadInput(
            object : TaoWindowsTouchpadInput.Target {
                override val scene: ComposeScene get() = this@TaoSceneTestScope.scene
                override val scale: Float get() = density
                override val keyboardModifiers get() = taoKeyboardModifiers(modifierState)
                override val pointerPosition: Offset get() = Offset(pointerDeadband.x, pointerDeadband.y)
            },
            CoroutineScope(dispatcher),
            touchpadPanTimer::schedule,
            clock = { routerNowMillis },
        )

    var lastPicture: Picture? = null
        private set

    fun setContent(content: @Composable () -> Unit) {
        exceptionHandler.catchExceptions { scene.setContent(content = content) }
        frame()
    }

    /** Drains dispatcher, `Dispatchers.Main` and snapshot notifications until quiescent. */
    fun pumpUntilIdle() {
        do {
            val ran = dispatcher.pump() or pumpMain()
            Snapshot.sendApplyNotifications()
        } while (ran || dispatcher.pump() || pumpMain())
    }

    /** Runs what waits on `Dispatchers.Main`, which this thread drains (see [runTaoSceneTest]). */
    private fun pumpMain(): Boolean {
        if (!TaoMainDispatcher.hasPending) return false
        TaoMainDispatcher.drain()
        return true
    }

    /**
     * Advances virtual time and produces one frame, exactly like the host's
     * render pass: pump continuations, deliver the frame clock, then record
     * the scene through the production CPU record path.
     */
    fun frame(
        deltaMillis: Long = FRAME_DELTA_MILLIS,
        /**
         * Cull rect handed to the picture recorder. Defaults to the scene size,
         * as a window host records; a popup layer records the same scene with a
         * rect rooted at its draw bounds, which is what
         * `MacPopupPictureCullTest` exercises.
         */
        cullRect: Rect? = null,
        /** Runs where the host's partial redraw walks the damage (#755), right after it. */
        onBeforeDraw: (() -> Unit)? = null,
    ): Picture {
        lastFrameDamage = null
        lastFullFrameReason = null
        timeNanos += deltaMillis * NANOS_PER_MILLI
        // Release virtual-clock timers (delay / withTimeout) due at the new
        // time BEFORE pumping, so their continuations run in this frame.
        dispatcher.advanceTo(timeNanos)
        // Cleared before delivering the frame: anything that re-invalidates
        // during or after it (a running animation awaiting the next
        // withFrameNanos) marks the scene dirty for frameUntilIdle.
        invalidated = false
        pumpUntilIdle()
        // The frame clock is ticked inside `recordSceneToPicture` (Compose 1.12
        // drives it through `FrameRecomposer.performFrame`, which flushes its own
        // dispatchers around the tick), so the recompose triggered by this
        // frame's `withFrameNanos` continuations is part of the recorded picture
        // — same guarantee the explicit sendFrame + pump used to give.
        return recordSceneToPicture(
            bundle = sceneBundle,
            widthPx = width,
            heightPx = height,
            nanoTime = timeNanos,
            cullRect = cullRect ?: Rect.makeWH(width.toFloat(), height.toFloat()),
            beforeDraw = {
                // What the host's partial redraw asks between layout and draw (#755).
                lastFrameDamage = sceneBundle.frameDamage(width, height)
                lastFullFrameReason = sceneBundle.fullFrameReason
                onBeforeDraw?.invoke()
            },
        ).also { lastPicture = it }
    }

    /**
     * Renders one frame without pumping the dispatcher first — what a host
     * render does when nothing ran on the loop since the previous one.
     */
    fun renderWithoutPumping(): Picture = recordSceneToPicture(sceneBundle, width, height, timeNanos)

    /** The damage the last [frame] reported to the partial redraw (#755); `null` = unknown. */
    var lastFrameDamage: androidx.compose.ui.unit.IntRect? = null
        private set

    /** Why [lastFrameDamage] is `null` — see [TaoSceneBundle.fullFrameReason]. */
    var lastFullFrameReason: String? = null
        private set

    /**
     * Renders frames until the scene stops self-invalidating (animations
     * settle). Requires [quietFrames] CONSECUTIVE frames without an
     * invalidation before declaring idle: a single quiet frame can race the
     * scrollable/animation pipeline re-arming itself one dispatch later
     * (observed as a rare 8px residue in the wheel-scroll symmetry test).
     *
     * A frame also counts as busy while a virtual-clock timer (delay /
     * withTimeout inside scene code, e.g. the wheel-scroll gesture's
     * coalescing timeout) is due within the next few frames — its
     * continuation may re-invalidate, so idling before it fires would
     * observe a half-settled scene. Far-out timers (caret blink and other
     * periodic housekeeping) don't hold up idle.
     */
    fun frameUntilIdle(
        maxFrames: Int = 240,
        quietFrames: Int = 3,
    ): Picture {
        val timerHorizonNanos = TIMER_HORIZON_FRAMES * FRAME_DELTA_MILLIS * NANOS_PER_MILLI

        fun busy() = invalidated || dispatcher.hasTimerWithin(timerHorizonNanos)
        var picture = frame()
        var quiet = if (busy()) 0 else 1
        var remaining = maxFrames
        while (quiet < quietFrames && remaining-- > 0) {
            picture = frame()
            quiet = if (busy()) 0 else quiet + 1
        }
        if (quiet < quietFrames) idleCapHits++
        return picture
    }

    /**
     * What, if anything, happened outside the virtual clock during this test — for failure
     * messages of timing-sensitive scene tests, so a flaky CI failure leaves something to go on.
     */
    fun timingDiagnostics(): String =
        "virtualTime=${timeNanos / NANOS_PER_MILLI}ms, " +
            "crossThreadResumptions=${dispatcher.crossThreadDispatches.get()} " +
            "from ${dispatcher.crossThreadSources.sorted()}, " +
            "frameUntilIdleCapHits=$idleCapHits"

    // ── Pointer input (wire-format shaped, host dispatch mirrored) ──────────

    fun setModifiers(modifiers: Int) {
        modifierState = modifiers
    }

    /**
     * Mirrors `TaoComposeSceneHost.onPointerMove` (fixed-point 1024 wire
     * format), including the sub-pixel deadband (#615).
     */
    fun moveMouseFixed(
        aFixed: Int,
        bFixed: Int,
    ) {
        val xPx = aFixed / FIXED_POINT_SCALE
        val yPx = bFixed / FIXED_POINT_SCALE
        hasReceivedCursorMove = true
        windowInfo.keyboardModifiers = taoKeyboardModifiers(modifierState)
        if (!pointerDeadband.shouldDispatchMove(xPx, yPx, density)) {
            frame()
            return
        }
        exceptionHandler.catchExceptions {
            scene.sendPointerEvent(
                eventType = PointerEventType.Move,
                position = Offset(pointerDeadband.x, pointerDeadband.y),
                type = PointerType.Mouse,
                keyboardModifiers = taoKeyboardModifiers(modifierState),
            )
        }
        frame()
    }

    fun moveMouse(
        x: Float,
        y: Float,
    ) = moveMouseFixed((x * FIXED_POINT_SCALE).toInt(), (y * FIXED_POINT_SCALE).toInt())

    /** Mirrors `TaoComposeSceneHost.onPointerButton`, including its two guards. */
    fun pointerButton(
        button: PointerButton,
        pressed: Boolean,
    ) {
        if (!hasReceivedCursorMove) return // host guard: no click before a cursor move
        // Like the host, after the guard: a click ends an open trackpad pan first.
        if (pressed) {
            scrollRouter.finishPan()
            legacyScrollRouter.finishPan()
        }
        val modifiers = taoKeyboardModifiers(modifierState)
        if (pressed && isPressed) {
            scene.sendPointerEvent(
                eventType = PointerEventType.Release,
                position = Offset(pointerDeadband.x, pointerDeadband.y),
                type = PointerType.Mouse,
                keyboardModifiers = modifiers,
                button = button,
            )
        } else if (!pressed && !isPressed) {
            return // host guard: stray release
        }
        isPressed = pressed
        exceptionHandler.catchExceptions {
            scene.sendPointerEvent(
                eventType = if (pressed) PointerEventType.Press else PointerEventType.Release,
                position = Offset(pointerDeadband.x, pointerDeadband.y),
                type = PointerType.Mouse,
                keyboardModifiers = modifiers,
                button = button,
            )
        }
        frame()
    }

    fun click(
        x: Float,
        y: Float,
        button: PointerButton = PointerButton.Primary,
    ) {
        moveMouse(x, y)
        pointerButton(button, pressed = true)
        pointerButton(button, pressed = false)
    }

    fun exitPointer() {
        scene.sendPointerEvent(
            eventType = PointerEventType.Exit,
            position = Offset(pointerDeadband.x, pointerDeadband.y),
            type = PointerType.Mouse,
            keyboardModifiers = taoKeyboardModifiers(modifierState),
        )
        frame()
    }

    /**
     * Full production scroll routing (`TaoSceneScrollRouter`, as the macOS
     * hosts call it from `onPointerScroll` / popup `onScroll`): wheel notches
     * become Scroll, trackpad gesture steps become Pan — or Scroll too when
     * [panEvents] is false, mirroring `-Dnucleus.tao.trackpadPanEvents=false`.
     */
    fun routeScroll(
        event: TaoPointerScrollEvent,
        panEvents: Boolean = true,
    ) {
        val router = if (panEvents) scrollRouter else legacyScrollRouter
        router.onScroll(pointerDeadband.x, pointerDeadband.y, event, taoKeyboardModifiers(modifierState))
        frame()
    }

    /** Mirrors `TaoComposeSceneHostWindows.onDirectManipulation` (#706), then renders a frame. */
    fun directManipulation(
        event: TaoDirectManipulationEvent,
        inputEnabled: Boolean = true,
    ) {
        touchpad.onDirectManipulation(event, inputEnabled)
        frame()
    }

    /** Mirrors the Windows host's Ctrl+wheel tick (`onTrackpadGesture`), then renders a frame. */
    fun ctrlWheelTick(notches: Float) {
        touchpad.onCtrlWheel(notches)
        frame()
    }

    /** Whether the Windows touchpad input has a pan / a scale gesture open. */
    val touchpadPanOpen: Boolean get() = touchpad.panOpen
    val touchpadPinchOpen: Boolean get() = touchpad.pinchOpen

    /** Fires the Windows touchpad pan's deferred PanEnd. */
    fun elapseTouchpadPanGrace() {
        touchpadPanTimer.fire()
        frame()
    }

    /** Fires the deferred PanEnd the momentum grace timer would, on both routers. */
    fun elapsePanGrace() {
        panTimer.fire()
        legacyPanTimer.fire()
        frame()
    }

    /**
     * Mirrors the scene host's trackpad pan dispatch (`dispatchTrackpadPan`,
     * #654): [panOffsetPx] is in pixels with Compose's sign — positive =
     * content scrolls down / right.
     */
    fun pan(
        type: PointerEventType,
        panOffsetPx: Offset,
    ) {
        scene.dispatchTrackpadPan(
            x = pointerDeadband.x,
            y = pointerDeadband.y,
            type = type,
            panOffset = panOffsetPx,
            keyboardModifiers = taoKeyboardModifiers(modifierState),
        )
        frame()
    }

    /**
     * Mirrors the scene host's trackpad pinch dispatch (`dispatchTrackpadScale`,
     * #660): [scaleFactor] is a multiplicative per-event ratio (`1f` = no
     * change). The pointer sits at the last cursor position.
     */
    fun scale(
        type: PointerEventType,
        scaleFactor: Float = 1f,
    ) {
        scene.dispatchTrackpadScale(
            x = pointerDeadband.x,
            y = pointerDeadband.y,
            type = type,
            scaleFactor = scaleFactor,
            keyboardModifiers = taoKeyboardModifiers(modifierState),
        )
        frame()
    }

    /** Mirrors `TaoComposeSceneHost.onPointerScroll` (AWT-shaped native event attached). */
    fun scroll(event: TaoPointerScrollEvent) {
        val modifiers = taoKeyboardModifiers(modifierState)
        scene.sendPointerEvent(
            eventType = PointerEventType.Scroll,
            position = Offset(pointerDeadband.x, pointerDeadband.y),
            scrollDelta = Offset(event.dxAwt, event.dyAwt),
            type = PointerType.Mouse,
            keyboardModifiers = modifiers,
            nativeEvent =
                TaoSyntheticMouseWheelEvent.create(
                    event = event,
                    x = pointerDeadband.x,
                    y = pointerDeadband.y,
                    keyboardModifiers = modifiers,
                ),
        )
        frame()
    }

    // ── Key input (production dispatch pipeline) ────────────────────────────

    /**
     * Full production key pipeline: wire ints → [dispatchNativeKeyEvent]
     * (per-platform vk translation, KeyDown, synthetic KEY_TYPED, KeyUp).
     */
    fun keyDown(
        vkCode: Int,
        codePoint: Int = 0,
        modifiers: Int = modifierState,
    ) {
        exceptionHandler.catchExceptions {
            scene.dispatchNativeKeyEvent(TaoNativeWireFormat.KEY_DOWN, vkCode, codePoint, modifiers)
        }
        frame()
    }

    fun keyUp(
        vkCode: Int,
        codePoint: Int = 0,
        modifiers: Int = modifierState,
    ) {
        exceptionHandler.catchExceptions {
            scene.dispatchNativeKeyEvent(TaoNativeWireFormat.KEY_UP, vkCode, codePoint, modifiers)
        }
        frame()
    }

    fun pressKey(
        vkCode: Int,
        codePoint: Int = 0,
        modifiers: Int = modifierState,
    ) {
        keyDown(vkCode, codePoint, modifiers)
        keyUp(vkCode, codePoint, modifiers)
    }

    /** Types printable text through the same KEY_DOWN + synthetic KEY_TYPED path. */
    fun typeText(text: String) {
        for (ch in text) {
            val vk = ch.uppercaseChar().code
            pressKey(vkCode = vk, codePoint = ch.code)
        }
    }

    // ── IME input (macOS marked-text / NSTextInputClient wire) ──────────────

    /**
     * The active Compose text-input session request, captured through the same
     * `startInputMethod` hook the host's `TaoPlatformContext` implements.
     * Non-null while an editable field is focused.
     */
    @Volatile
    var inputMethodRequest: PlatformTextInputMethodRequest? = null

    /** Production IME routing under test — the host owns the same object. */
    val imeSession: TaoImeSession = TaoImeSession()

    /**
     * Simulates the IME updating the marked text (macOS `setMarkedText:`), as
     * delivered to the JVM by the native side. Mirrors the host's
     * `window.imePreedit` wiring. An empty [text] is `unmarkText`.
     */
    fun imePreedit(text: String) {
        exceptionHandler.catchExceptions { imeSession.preedit(text) }
        frame()
    }

    /**
     * Simulates the IME committing the composition (macOS `insertText:`
     * while marked text is active). Mirrors the host's `window.imeCommit`
     * wiring (`TextEditingScope.commitText`).
     */
    fun imeCommit(text: String) {
        exceptionHandler.catchExceptions { imeSession.commit(text) }
        frame()
    }

    /** Simulates the IME deleting around the caret, as the host's `window.imeDeleteSurrounding` wiring does. */
    fun imeDeleteSurrounding(
        before: Int,
        after: Int,
    ) {
        exceptionHandler.catchExceptions { imeSession.deleteSurrounding(before, after) }
        frame()
    }

    /**
     * Simulates a replacement commit (macOS `insertText:` with a valid
     * `replacementRange`, outside a composition — the press-and-hold accent
     * picker replacing its base letter, #611/#612). [start] / [length] are
     * UTF-16 document-absolute offsets. Mirrors the host's
     * `window.imeReplaceCommit` wiring.
     */
    fun imeReplaceCommit(
        text: String,
        start: Long,
        length: Long,
    ) {
        imeSession.replaceCommit(text, start, length)
        frame()
    }

    /**
     * Named keys at the wire level: the native vk code each platform's event
     * source would actually put on the wire (kVK_* on macOS, XK_* keysyms on
     * Linux, AWT-compatible VK_* on Windows), so tests exercise the real
     * per-platform translation tables.
     */
    enum class NamedKey(
        val mac: Int,
        val linux: Int,
        val windows: Int,
        val typedCodePoint: Int = 0,
    ) {
        Enter(mac = 36, linux = 0xFF0D, windows = 10, typedCodePoint = 13),
        Tab(mac = 48, linux = 0xFF09, windows = 9, typedCodePoint = 9),
        Backspace(mac = 51, linux = 0xFF08, windows = 8, typedCodePoint = 8),
        Escape(mac = 53, linux = 0xFF1B, windows = 27, typedCodePoint = 27),
        ArrowLeft(mac = 123, linux = 0xFF51, windows = 37, typedCodePoint = 0xF702),
        ArrowRight(mac = 124, linux = 0xFF53, windows = 39, typedCodePoint = 0xF703),
        ArrowUp(mac = 126, linux = 0xFF52, windows = 38, typedCodePoint = 0xF700),
        ArrowDown(mac = 125, linux = 0xFF54, windows = 40, typedCodePoint = 0xF701),
    }

    fun pressKey(
        key: NamedKey,
        modifiers: Int = modifierState,
    ) {
        val vk =
            when (Platform.Current) {
                Platform.MacOS -> key.mac
                Platform.Linux -> key.linux
                else -> key.windows
            }
        keyDown(vk, key.typedCodePoint, modifiers)
        keyUp(vk, key.typedCodePoint, modifiers)
    }

    // ── Pixels ──────────────────────────────────────────────────────────────

    /** Rasterizes the last recorded frame (CPU) and returns it as a Skia bitmap. */
    fun renderToBitmap(
        clearColor: Int = COLOR_WHITE,
        surfaceProps: org.jetbrains.skia.SurfaceProps? = null,
    ): Bitmap {
        val picture = lastPicture ?: frame()
        val surface =
            Surface.makeRaster(
                ImageInfo.makeN32Premul(width, height),
                0,
                surfaceProps,
            )
        surface.canvas.clear(clearColor)
        surface.canvas.drawPicture(picture)
        val bitmap = Bitmap()
        bitmap.allocPixels(ImageInfo.makeN32Premul(width, height))
        surface.readPixels(bitmap, 0, 0)
        return bitmap
    }

    /** ARGB color of the pixel at ([x], [y]) in the last rendered frame. */
    fun pixelAt(
        x: Int,
        y: Int,
    ): Int = renderToBitmap().getColor(x, y)

    // ── Semantics ───────────────────────────────────────────────────────────

    fun semanticsRoots(): List<SemanticsNode> = owners.map { it.rootSemanticsNode }

    /** The captured owners themselves — for tests that drive [PlatformContext.SemanticsOwnerListener] consumers. */
    fun semanticsOwners(): List<SemanticsOwner> = owners.toList()

    fun allNodes(): List<SemanticsNode> {
        fun collect(
            node: SemanticsNode,
            out: MutableList<SemanticsNode>,
        ) {
            out += node
            node.children.forEach { collect(it, out) }
        }
        return buildList { semanticsRoots().forEach { collect(it, this) } }
    }

    fun nodeWithTag(tag: String): SemanticsNode =
        requireNotNull(allNodes().find { it.config.getOrNull(SemanticsProperties.TestTag) == tag }) {
            "No semantics node with test tag '$tag'"
        }

    fun nodeWithText(text: String): SemanticsNode =
        requireNotNull(
            allNodes().find { node ->
                node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true ||
                    node.config.getOrNull(SemanticsProperties.EditableText)?.text == text
            },
        ) { "No semantics node with text '$text'" }

    fun hasNodeWithText(text: String): Boolean =
        allNodes().any { node ->
            node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true ||
                node.config.getOrNull(SemanticsProperties.EditableText)?.text == text
        }

    fun clickNode(node: SemanticsNode) {
        val center = node.boundsInRoot.center
        click(center.x, center.y)
    }

    fun close() {
        sceneBundle.close()
        dispatcher.pump()
        pumpMain()
    }

    private companion object {
        const val FIXED_POINT_SCALE = 1024f
        const val FRAME_DELTA_MILLIS = 16L
        const val NANOS_PER_MILLI = 1_000_000L
        const val COLOR_WHITE = 0xFFFFFFFF.toInt()

        /**
         * How many frames ahead a pending virtual timer keeps
         * [frameUntilIdle] framing. Covers the wheel-scroll gesture's
         * coalescing timeout (~100 ms) with margin, while staying far below
         * periodic housekeeping timers (caret blink at 500 ms).
         */
        const val TIMER_HORIZON_FRAMES = 12L
    }
}
