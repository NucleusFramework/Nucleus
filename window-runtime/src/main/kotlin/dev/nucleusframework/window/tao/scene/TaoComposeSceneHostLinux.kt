@file:Suppress("MagicNumber")

package dev.nucleusframework.window.tao.scene

import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.PointerKeyboardModifiers
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.scene.ComposeScene
import androidx.compose.ui.scene.ComposeScenePointer
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.WindowExceptionHandler
import dev.nucleusframework.core.runtime.LinuxDesktopEnvironment
import dev.nucleusframework.graalvm.annotations.NativeImageAccess
import dev.nucleusframework.window.tao.GlobalLayoutDirection
import dev.nucleusframework.window.tao.GraphicsRecoveryHost
import dev.nucleusframework.window.tao.LinuxGraphicsRecovery
import dev.nucleusframework.window.tao.TaoApplication
import dev.nucleusframework.window.tao.TaoDragCursor
import dev.nucleusframework.window.tao.TaoEventCode
import dev.nucleusframework.window.tao.TaoGpuRenderContextConsumers
import dev.nucleusframework.window.tao.TaoModifierMask
import dev.nucleusframework.window.tao.TaoMonitors
import dev.nucleusframework.window.tao.TaoNonFatalCoroutineExceptionHandler
import dev.nucleusframework.window.tao.TaoPointerScrollEvent
import dev.nucleusframework.window.tao.TaoTouchEvent
import dev.nucleusframework.window.tao.TaoTrackpadGesture
import dev.nucleusframework.window.tao.TaoTrackpadPhase
import dev.nucleusframework.window.tao.TaoWindow
import dev.nucleusframework.window.tao.clearContentMeasurer
import dev.nucleusframework.window.tao.clipboard.ProvideTaoClipboard
import dev.nucleusframework.window.tao.deco.ResizeFrameDecoration
import dev.nucleusframework.window.tao.deco.TaoLinuxOverlayController
import dev.nucleusframework.window.tao.deco.TaoLinuxOverlayControllerImpl
import dev.nucleusframework.window.tao.dispatch.DelayScheduler
import dev.nucleusframework.window.tao.event.TaoTouchEventTime
import dev.nucleusframework.window.tao.event.TaoTrackpadRotationContacts
import dev.nucleusframework.window.tao.event.TaoTrackpadScaleSession
import dev.nucleusframework.window.tao.event.TaoWheelPinchZoom
import dev.nucleusframework.window.tao.event.dispatchAwtShapedScroll
import dev.nucleusframework.window.tao.event.dispatchTrackpadScale
import dev.nucleusframework.window.tao.event.taoKeyEvent
import dev.nucleusframework.window.tao.event.taoKeyboardModifiers
import dev.nucleusframework.window.tao.event.taoTypedKeyEvent
import dev.nucleusframework.window.tao.ffi.NativeTaoBridge
import dev.nucleusframework.window.tao.ffi.NativeTaoEglBridge
import dev.nucleusframework.window.tao.ffi.NativeTaoLinuxTouchBridge
import dev.nucleusframework.window.tao.ffi.NativeTaoLinuxWidgetBridge
import dev.nucleusframework.window.tao.hasGlTextureImports
import dev.nucleusframework.window.tao.installContentMeasurer
import dev.nucleusframework.window.tao.popup.PopupScreenGeometry
import dev.nucleusframework.window.tao.popup.PopupScrimRegistry
import dev.nucleusframework.window.tao.popup.TaoPopupHostLinux
import dev.nucleusframework.window.tao.popup.TaoPopupSceneLayerLinux
import dev.nucleusframework.window.tao.releaseGlTextureImports
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.jetbrains.skia.BackendRenderTarget
import org.jetbrains.skia.BlendMode
import org.jetbrains.skia.Canvas
import org.jetbrains.skia.DirectContext
import org.jetbrains.skia.FramebufferFormat
import org.jetbrains.skia.GLAssembledInterface
import org.jetbrains.skia.Paint
import org.jetbrains.skia.PathBuilder
import org.jetbrains.skia.PathFillMode
import org.jetbrains.skia.RRect
import org.jetbrains.skia.Rect
import org.jetbrains.skia.Surface
import org.jetbrains.skia.makeGLWithInterface
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import java.util.logging.Logger
import kotlin.concurrent.withLock
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Linux variant of [TaoComposeSceneHost]. Drives a Compose scene onto the
 * Tao-owned GTK window via the EGL helper. Works on both X11 and Wayland — the
 * helper picks the right `EGLNativeWindowType` (Xlib XID vs `wl_egl_window`)
 * from the (kind, display, native_window) triple resolved at attach time.
 *
 * Threading: every public method runs on the thread that owns the Tao event
 * loop. EGL contexts are per-thread, so all rendering must stay there.
 *
 * Decorations on Linux follow the yaru.dart pattern: the GTK toplevel stays
 * `decorated` with a hidden `GtkHeaderBar` installed via
 * `gtk_window_set_titlebar()` (Wayland, non-popup), so GTK itself draws the
 * native theme drop shadow / rounded corners / resize border while the
 * user's [TitleBar] composable renders the visible chrome inside the content
 * area. The EGL content subsurface is positioned at GTK's content-area origin
 * (see [applyContentOffset]); X11 keeps the flat undecorated presentation.
 */
@OptIn(InternalComposeUiApi::class, androidx.compose.ui.ExperimentalComposeUiApi::class)
@Suppress("LargeClass", "TooManyFunctions")
internal class TaoComposeSceneHostLinux(
    private val window: TaoWindow,
    private val coroutineContext: CoroutineContext = EmptyCoroutineContext,
    // Full-window per-pixel transparency (#416). Creation-time; Linux always
    // builds with an ARGB visual for EGL, and this flag starts the clear at
    // alpha 0 so empty client areas show the desktop.
    private val fullyTransparent: Boolean = false,
) : AbstractTaoComposeSceneHost(),
    GraphicsRecoveryHost {
    val titleBarHeightDpState: androidx.compose.runtime.MutableState<Float> =
        androidx.compose.runtime.mutableStateOf(0f)

    /**
     * ARGB color the render loop clears the surface to each frame, pushed in
     * via [LocalRequestedClearColor] by the themed window (window background)
     * and by `TitleBar` (resolved title-bar background). Defaults to opaque
     * white until the first composition (alpha 0 when [fullyTransparent]).
     * The post-render carve ([applyFrameDecoration]) re-clears the rounded
     * corners to transparent regardless of this clear color.
     */
    val clearColorArgbState: androidx.compose.runtime.MutableState<Int> =
        androidx.compose.runtime.mutableStateOf(
            if (fullyTransparent) 0 else 0xFFFFFFFF.toInt(),
        )

    /**
     * IME preedit / commit routing (#558).
     *
     * No typed-key fallback: that argument exists for the macOS PressAndHold
     * accent picker, which has no GTK counterpart — an input method only ever
     * delivers text while a text-input session is up.
     */
    private val imeSession = TaoImeSession()
    private val onScreenKeyboard = TaoOnScreenKeyboard { NativeTaoBridge.nativeShowOnScreenKeyboard(window.handle) }

    /** App-level pre-dispatch hook. See [TaoComposeSceneHost.previewKeyHandler]. */
    var previewKeyHandler: ((KeyEvent) -> Boolean)? = null

    /** App-level post-dispatch hook. See [TaoComposeSceneHost.keyHandler]. */
    var keyHandler: ((KeyEvent) -> Boolean)? = null

    /**
     * SemanticsOwnerListener installed when the host carries an a11y
     * controller. Forwarded through [LinuxTaoPlatformContext] so Compose's
     * BaseComposeScene picks it up. Set once before [attach].
     */
    var semanticsOwnerListener: androidx.compose.ui.platform.PlatformContext.SemanticsOwnerListener? = null

    /**
     * When true, Compose Popup / DropdownMenu / Tooltip layers materialise as
     * real Tao popup windows ([TaoPopupSceneLayerLinux] — override-redirect on
     * X11, `wl_subsurface` on Wayland) instead of drawing inside this window's
     * EGL render target. Opt-in — see the Windows/macOS counterparts. Set
     * before [attach].
     */
    var nativePopupLayers: Boolean = false

    /**
     * Renderers registered by popup layers. Drained AFTER the main scene's
     * render in [onRedrawRequested] — each popup binds its own private EGL
     * context (one context per attachment on Linux), paints, presents with
     * swap interval 0 and releases, so no state leaks into the host context.
     */
    private val popupRenderers: MutableMap<Any, () -> Unit> = LinkedHashMap()

    /**
     * Dialog scrims of the native popup layers, painted over the main scene at
     * the end of every frame — see [PopupScrimRegistry].
     */
    private val popupScrims =
        PopupScrimRegistry {
            sceneBundle?.visualDirty?.set(true)
            requestRedrawCoalesced()
        }

    /**
     * Dialog scrims of native popup layers land on the owner window's surface,
     * after its content — Compose Desktop's `onRenderOverlay`.
     */
    private fun paintPopupScrims(canvas: Canvas) {
        popupScrims.paintAll(
            canvas,
            Rect.makeWH(widthPx.toFloat(), heightPx.toFloat()),
            transparent = fullyTransparent,
        )
    }

    /**
     * Hooks every main-scene bundle gets: frame failures (recomposition /
     * layout / draw) go to the window's exception handler — the single seam
     * all three platforms render through — and popup scrims paint after the
     * content.
     */
    private fun configureSceneBundle() {
        val bundle = sceneBundle ?: return
        bundle.exceptionHandler = exceptionHandler
        bundle.renderOverlay = ::paintPopupScrims
    }

    /**
     * Key handlers consulted before the main scene's key dispatch. Popup
     * windows never own keyboard focus on Linux (override-redirect /
     * subsurface), so the parent forwards — mirrors the macOS chain.
     */
    private val popupKeyHandlers: MutableMap<Any, (KeyEvent) -> Boolean> = LinkedHashMap()

    /** The layer holding this window's `xdg_popup` slot — see [TaoPopupHostLinux.acquireCompositorPopup]. */
    private var compositorPopupOwner: Any? = null

    /** Callbacks invoked when the owner window's screen position changes (X11). */
    private val ownerMoveListeners: MutableMap<Any, () -> Unit> = LinkedHashMap()

    /**
     * Callbacks invoked when a press reaches the parent scene while popup
     * layers are alive — the popup windows own their input region, so a
     * parent press is by definition outside every popup. See
     * [TaoPopupHostLinux.registerOutsidePressListener].
     */
    private val outsidePressListeners: MutableMap<Any, (PointerButton?) -> Unit> =
        LinkedHashMap()

    private val windowInfo = TaoWindowInfo()

    /**
     * Holds a splitter's resize cursor for the whole primary-button drag (see [TaoDragCursor]).
     * The Rust side maps the code to a freedesktop cursor name and goes through
     * `gdk_window_set_device_cursor` for every master pointer of the seat — required because
     * GTK 3 manages cursors via XInput 2's per-device table, which masks legacy `XDefineCursor`.
     */
    private val dragCursor = TaoDragCursor { code -> NativeTaoBridge.setCursorIcon(window.handle, code) }

    /** This window's view-model store, lifecycle and saved state; see [TaoArchitectureComponents]. */
    private val architectureComponents = TaoArchitectureComponents()
    private var currentKeyboardModifiers: PointerKeyboardModifiers = PointerKeyboardModifiers()
    private var attachmentHandle: Long = 0
    private var directContext: DirectContext? = null
    private var sceneBundle: TaoSceneBundle? = null
    private val scene: ComposeScene? get() = sceneBundle?.scene

    /**
     * Set while [detach] closes the scene. Closing disposes the composition, whose NativeViews
     * remove their input boxes; GTK answers with a focus-out (and crossing events) that the
     * overlay controller used to forward to the scene being closed: "postponeInvalidation called
     * after ComposeScene is closed", cleared by the JNI callback.
     */
    private var sceneClosing = false

    override fun captureContent(): org.jetbrains.skia.Image? = sceneBundle?.captureContent(clearColorArgbState.value)

    init {
        // Reads `scene` lazily, so it is valid before the bundle exists (null)
        // and across bundle swaps; cleared in dispose().
        window.installContentMeasurer { constraints -> scene?.measureContent(constraints) }
    }

    /**
     * Handle `TextureView`s in this window's scene import onto — see
     * [TaoGlTextureHost]. A **state** rather than a plain field because a
     * Wayland hide/show cycle destroys and rebuilds the EGL attachment and the
     * Skia context ([suspendGpu] / [resumeGpu]): the composition reads it, so
     * imports made on the old context are dropped and redone on the new one
     * instead of silently drawing into a dead context.
     */
    val glTextureHostState: MutableState<TaoGlTextureHost?> = mutableStateOf(null)

    /** Diagnostics for a frame the swap gate skipped — see [onRedrawRequested]. */
    private var skippedFrames: Int = 0
    private var skippedFrameStartNanos: Long = 0L

    /** Parent locals bridged via [setSceneCompositionLocalContext]; applied to the scene once created. */
    private var pendingCompositionLocalContext: androidx.compose.runtime.CompositionLocalContext? = null
    private val flushingDispatcher = SceneMainDispatcher()

    /** Floating text-selection bar shown on touch selection. */
    private val textToolbar = TaoTextToolbar()

    /**
     * Coalesces `window.requestRedraw()` to one outstanding redraw per frame.
     * Multiple Compose call sites trigger redraws (the scene's `invalidate`
     * lambda, the frame recomposer, a11y schedules, resize/scale
     * handlers); without this gate they spam Tao's `draw_tx` channel and
     * we render at the dispatch rate (>1k/sec on continuous animations).
     * Reset at the start of [onRedrawRequested].
     */
    private val redrawPending =
        java.util.concurrent.atomic
            .AtomicBoolean(false)

    private fun requestRedrawCoalesced() {
        if (redrawPending.compareAndSet(false, true)) {
            window.requestRedraw()
        }
    }

    /**
     * Vsync swap thread. Owns the EGL context only during the present,
     * which on Wayland waits for the compositor's frame callback (at most
     * 200 ms, so a window the compositor hides never parks it for good,
     * #958) and on X11 for the next refresh. Running it on a *separate*
     * thread is what makes the vsync wait usable — the GTK main thread
     * keeps draining `wl_display` events while the swap thread waits, so the
     * frame callback that ends the wait can actually arrive. Swapping on the
     * GTK thread (the original implementation) deadlocks Mesa on Wayland.
     *
     * Pacing is intrinsic but *non-blocking*: the main thread renders only when
     * the swap is idle ([SwapThread.tryBeginRenderOrMarkOwed]); if a swap is in
     * flight it bails without waiting and the swap thread re-arms the redraw on
     * completion. So pacing still tracks the display refresh rate, but the
     * event-loop/input thread is never stalled on the swap.
     */
    private var swapThread: SwapThread? = null

    /** Last opaque region pushed: (logicalW, logicalH, cornerRadius). */
    private var lastOpaqueRegion: Triple<Int, Int, Int>? = null

    /**
     * GtkWidget handles currently embedded via [NativeView]. While any are
     * present, Compose punches transparent holes (`BlendMode.Clear`) so the
     * native widget shows through the EGL subsurface — that only works if the
     * compositor still blends GTK underneath us, so we must not declare an
     * opaque region. Tracked by handle so duplicate attach/detach is safe.
     */
    private val attachedNativeViews: MutableSet<Long> = linkedSetOf()

    /**
     * Handles whose detach has run and that have not been attached again —
     * a late `setFrame` for one of these must not touch the widget.
     * Cleared on attach: a new widget can be allocated at an old address.
     */
    private val detachedNativeViews: MutableSet<Long> = hashSetOf()
    private val nativeViewRects: MutableMap<Long, IntArray> = LinkedHashMap()

    /**
     * Latched on the first [NativeView] attach and never cleared: an embedded
     * widget with a GPU compositor (WebKitWebView) issues GL calls on this
     * same thread — between our frames, during its own teardown after detach,
     * and crucially **in the middle of our render pass**: composition effects
     * running inside `bundle.render` (a `loadUrl` in `update {}`, the realize
     * triggered by the mount) hand control to WebKit, which makes its own EGL
     * context current and does not restore ours. Skia only *issues* its GL at
     * flush time, so the whole frame's GPU work — including the glyph-atlas
     * uploads for every piece of text first drawn on that frame — would land
     * in the foreign context; those atlas entries stay blank forever and text
     * renders with randomly missing glyph instances (seen on Mutter+NVIDIA;
     * Weston's WebKit init path never swaps the context mid-frame).
     *
     * Once latched, every frame (1) re-binds our context and invalidates
     * Skia's GL state cache after `bundle.render`, before any GPU work, and
     * (2) `resetGLAll()`s at frame start for the between-frames case — same
     * protocol as [TaoGpuRenderContext.withContextCurrent] and the standalone
     * popup host.
     */
    private var foreignGlInterop = false

    /** Partial redraw (#755): damage of the frames last presented to the attachment. */
    private val damageHistory = DamageHistory()

    /** The attachment [damageHistory] describes; another one starts it over. */
    private var damageHistoryHandle = 0L

    /**
     * When the previous frame presented nothing (#755), the earliest time the
     * next may render — the pacing its swap would otherwise have given. 0 = none.
     */
    private var idleFrameDeadlineNs = 0L

    /** The display's frame period, as measured between back-to-back swaps. */
    @Volatile
    private var presentPeriodNs = DEFAULT_PRESENT_PERIOD_NS

    /** When the swap thread last finished presenting. */
    private var lastSwapDoneNs = 0L

    /** An idle frame went unpresented since the last present: the next interval is no period. */
    @Volatile
    private var idleSincePresent = false

    /** The frame [drawFrame] just drew changed nothing and is not presented (#755). */
    private var frameIdle = false

    /** The next frame must be presented whole — see [renderFrame]. */
    private var fullPresentPending = false

    /** A wake-up for the end of the idle hold is already scheduled. */
    private var idleWakeScheduled = false

    /** The surface has no partial redraw (no buffer age / swap-with-damage): the tracker is not walked. */
    private var partialSurfaceUnsupported = false

    /**
     * Partial redraw on a driver whose buffer age is always 0 (NVIDIA on
     * X11, #755): the frame is drawn — partially — into this surface, which
     * always holds the previous frame, then copied whole into the back buffer.
     * One full-surface copy per presented frame instead of a full raster of
     * the UI.
     */
    private var retainedBackBuffer: Surface? = null

    /** Latched once [RETAINED_AFTER_ZERO_AGE_FRAMES] eligible frames in a row had a buffer age of 0. */
    private var retainedBackBufferMode = false
    private var zeroAgeFrames = 0

    /** [partialRedrawFrameKey] of the previous frame. */
    private var lastPartialFrameKey = 0L

    /** Alternates the `nucleus.tao.partialRedraw.debug` tint. */
    private var partialDebugFrame = 0

    /** `nucleus.tao.partialRedraw.debug`: repaint statistics, logged every few seconds. */
    private val partialStats = PartialRedrawStats()

    /** Last reason logged by [logFullFrameReason]. */
    private var lastFullFrameReason: String? = ""

    private var widthPx: Int = 0
    private var heightPx: Int = 0
    private var scale: Float = 1f

    /**
     * Peer-level resize hit-test, mirrors JBR's `WLDecoratedPeer` calling
     * `FrameDecoration.processMouseEvent` before `super.postMouseEvent`. Only
     * active for resizable (non-maximized, non-fullscreen) undecorated windows
     * — Tao on Linux always presents the toplevel as `decorations=false` and
     * paints chrome via Compose. See [onPointerMove] / [onPointerButton].
     */
    private val resizeDecoration = ResizeFrameDecoration(window.handle)

    // Coalescing: `onResized`/`onScaleFactorChanged` arrive at 60–120 Hz during
    // a user drag. Doing the X11 round-trip (XResizeWindow + rounded-shape
    // XShape rebuild) on every event is what was deadlocking the NVIDIA driver
    // on Blackwell. We just stash the latest size+scale and let the next
    // `onRedrawRequested` apply them once before drawing.
    private var lastAppliedWidthPx: Int = -1
    private var lastAppliedHeightPx: Int = -1
    private var lastAppliedScale: Float = Float.NaN

    /**
     * Whether this frame pushed a `wl_egl_window_resize` that the buffer has not
     * caught up with yet — the only frames that need the drawable pinned before
     * it is queried.
     */
    private var pushedNativeResize: Boolean = false

    /** A scale change asked for the Skia surface to be rebuilt once the context is current. */
    private var surfaceRebuildDue: Boolean = false

    // Cache the Skia RT/Surface across frames — recreated only when the size
    // changes. Reallocating an FBO + GL surface every frame piles up driver
    // work that contributes to the resize-time GPU lockup.
    private var cachedRt: BackendRenderTarget? = null
    private var cachedSurface: Surface? = null

    // Scene-size update throttle. Compose's layout cache is keyed on size: the
    // first frame at any new size triggers a full remeasure (80-150ms for
    // complex content), subsequent frames at the same size use cached layout
    // (~10ms). On macOS, Core Animation throttles resize events to the display
    // refresh rate so the scene sees the same size for multiple frames and
    // benefits from the cache. GTK fires a resize event for every pixel of
    // mouse movement, so without throttling EVERY frame during a drag is an
    // expensive first-frame-at-new-size.
    //
    // Fix: update scene.size at most once per ~16ms (≈60fps). The EGL surface
    // still resizes every event (correct display area), but Compose layout
    // only recomputes at 60fps. Between updates the scene renders at the
    // previous size; during the brief interval the content may be slightly
    // clipped or have transparent margins, which is the same visual trade-off
    // macOS makes during live-resize.
    private var lastSceneSizeUpdateNs: Long = 0L

    /**
     * Interactive-resize burst (all Wayland DEs). While size is changing,
     * drop [eglSwapInterval] to 0 and queue catch-up paints so the buffer
     * from the pending `wl_egl_window_resize` is drawn without waiting on a
     * frame callback. Restores interval 1 after [RESIZE_BURST_HOLD_NS] idle.
     * Same visual path as before — no viewport stretch.
     */
    private var lastResizeEventNs: Long = 0L
    private var resizeBurstActive: Boolean = false

    /**
     * Whether the content sub-surface is in `set_sync` mode — entered with the
     * resize burst while an embed is attached, left when the burst ends. In
     * that mode a Compose buffer only shows with GTK's toplevel commit, which
     * is what makes it land atomically with the embed's new position; see
     * `NativeTaoEglBridge.nativeSetSubsurfaceSync`.
     */
    private var subsurfaceSynced: Boolean = false
    private var appliedSwapInterval: Int = 1

    /**
     * Whether the current resize burst renders from GTK's `draw` signal
     * (#444) — set with the burst when the hook is in place, cleared with it.
     * [subsurfaceSynced] follows one step later, armed from inside the first
     * such draw so no in-flight swap is caught by `set_sync`.
     */
    private var inFrameBurst: Boolean = false

    /**
     * `System.nanoTime()` of the oldest `queue_draw` handed to GTK that
     * [onToplevelDraw] has not answered yet; 0 while none is outstanding.
     * GTK cannot paint while GDK's frame clock is frozen on a frame callback
     * the compositor withholds — a maximized or tiled toplevel is covered
     * edge to edge by its own opaque content sub-surface, which Mutter takes
     * as obscured — and a burst that only rendered from GTK's draw would
     * never render again. [onRedrawRequested] falls back to the event-loop
     * path once an ask has gone unanswered for [IN_FRAME_DRAW_GRACE_NS].
     */
    private var toplevelDrawAskedNs: Long = 0L

    /** GTK stopped answering `queue_draw` during this burst: stay off the in-frame path until it ends. */
    private var inFrameStalled: Boolean = false

    /**
     * Whether the toplevel is covered edge to edge by our opaque content
     * sub-surface: maximized, tiled and fullscreen windows have no CSD shadow
     * ring. Mutter culls such a parent as obscured and sends it no frame
     * callback, so a paint asked of GTK there would be the last one it ever
     * makes — GDK's frame clock freezes on the unanswered callback, and with
     * it the flush of pointer motion (GDK holds a lone motion event until
     * the clock's flush-events phase). The in-frame path is not used there.
     *
     * System decorations (#841) break the ring-or-covered premise both ways —
     * GTK's own title bar keeps part of the toplevel visible, while under
     * server-side decorations the content covers the whole toplevel at any
     * size — so they always take the path that never waits on the parent.
     */
    private fun parentObscured(): Boolean =
        window.hasSystemDecorations || window.isMaximized || window.isFullscreen || window.isTiled

    /**
     * Extra redraws after a size change so the buffer allocated by the next
     * `eglSwapBuffers` is actually painted. Written on the event-loop thread
     * ([onResized]), decremented on the swap thread after present.
     */
    private val postResizeCatchUpFrames = AtomicInteger(0)
    private val sceneSizeUpdateIntervalNs = 16_666_667L // 60fps

    /**
     * In-drag GPU cache purge, deferred to the next render pass. [onResized]
     * runs on the event-loop thread with no EGL context bound — the swap thread
     * may even hold ours for its `eglSwapBuffers` — so the timing decision is
     * taken here and the purge itself happens in [onRedrawRequested], the one
     * place this host's context is current on this thread.
     */
    private var lastResizePurgeNs: Long = 0L
    private var resizePurgeDue: Boolean = false

    /**
     * Reclaims the cache an animation filled once the window is at rest but
     * still visible (#638); [onMinimizedChanged] covers minimize. Never waits
     * on the swap thread: the event loop is idle, not parked, and a busy swap
     * just moves the purge to the next rest period.
     */
    private val restReclaimer = GpuCacheRestReclaimer { purgeGpuResourceCacheAtRest(swapWaitNs = 0L) }

    private var lastPointerX: Float = 0f
    private var lastPointerY: Float = 0f

    // Sub-pixel deadband (#615): the wire delivers 1/1024-px positions, so
    // click jitter under 1 dp must not reach the scene — Compose's mouse
    // slop is 0.125 dp, and a parent drag gesture consuming that phantom
    // move cancels the child's tap ("buttons need two clicks"). Mouse events
    // dispatched to the scene use the deadband's position, never the raw
    // lastPointerX/Y (SyntheticEventSender would re-inject the difference);
    // the raw position keeps feeding the resize band and gesture centres.
    private val pointerDeadband = TaoPointerDeadband()

    /**
     * Codes of the currently-pressed mouse buttons. While non-empty a drag is
     * in flight: pointer positions may legitimately be OUTSIDE the window (the
     * platform grab keeps delivering them) and must reach Compose — the
     * resize-band hit-test must not swallow them.
     *
     * A set, not a counter, so it can't desync: the GTK backend delivers a
     * duplicate press for the same button when a click triggers a relayout
     * (e.g. the theme toggle re-dispatches the press at the same coords). A
     * counter would go 1→2→1 and stay stuck, permanently disabling the hover
     * resize hit-test; re-adding a code already in the set is a no-op.
     */
    private val pressedButtons = mutableSetOf<Int>()

    /**
     * Tao codes of the buttons whose press Compose handed to an embedded
     * native widget ([TaoNativeViewHost.dispatchPointerToNative]) and whose
     * release has not come back yet.
     *
     * Such a release routinely never comes: the embed's own context menu, or a
     * drag it starts, takes a grab and the release goes there. Compose is then
     * left holding a button forever, and — since a click needs a down
     * *transition* — every later click on Compose is dead, and hover no longer
     * updates the cursor. [healStaleNativePresses] asks GDK which buttons are
     * really down on the next motion and releases the phantoms; the next press
     * releases them regardless, the way the macOS host does.
     */
    private val forwardedNativeButtons = mutableSetOf<Int>()

    /**
     * Buttons whose press a popup layer forwarded from its draw margin
     * ([TaoPopupHostLinux.forwardMarginPointer]) and whose release has not come
     * back the same way.
     *
     * The display server's implicit grab belongs to the popup surface, so the
     * release goes there — and when that press closes the popup (a hover card
     * hides under a tab being clicked), the surface is gone before the release
     * arrives. On Wayland nothing else delivers it: Compose keeps the button
     * down and a click on a tab becomes a drag that follows the pointer.
     * While the grab lives, motion goes to the popup too, so native motion on
     * this window means the button is up: [releaseOrphanedMarginPresses].
     */
    private val marginPressedButtons = mutableSetOf<PointerButton>()

    /** Where the last margin-forwarded event landed, for the release [releaseOrphanedMarginPresses] synthesizes. */
    private var lastMarginPosition: Offset = Offset.Zero

    /** Whether the press being dispatched was handed to a native view — reset at every press. */
    private var nativePointerDispatchedThisEvent = false

    /**
     * Captured at the first composition via [setContent]. Exposes the
     * standard `FocusManager.clearFocus(force = true)` API which the
     * scene-level [androidx.compose.ui.scene.ComposeSceneFocusManager]
     * doesn't surface — needed to break a `BasicTextField`'s
     * "Captured" focus state when the user dismisses a context menu.
     */
    private var capturedFocusManager: androidx.compose.ui.focus.FocusManager? = null

    // Corner-radius mirrors `window-core/DecoratedWindowCore.kt`'s
    // `RoundRectangle2D.Float(0, 0, w, h, gnomeCornerArc, gnomeCornerArc)` —
    // RoundRectangle2D's `arcw`/`arch` arguments are the full arc *width*
    // (= 2 × radius), not the radius itself. So `gnomeCornerArc = 24f` paints
    // a 12 px radius, and `kdeCornerArc = 10f` paints a 5 px radius. These are
    // *logical* pixels: the carve path multiplies by `scale` before drawing
    // (the canvas works in physical pixels with no scale transform).
    // System decorations (#841): the window manager's or GTK's frame rounds
    // (or does not round) the window itself; Compose carves nothing.
    private val cornerRadiusPx: Int =
        when {
            window.hasSystemDecorations -> 0
            LinuxDesktopEnvironment.Current == LinuxDesktopEnvironment.Gnome -> 12
            LinuxDesktopEnvironment.Current == LinuxDesktopEnvironment.KDE -> 5
            else -> 0
        }

    /** Backend kind of the current EGL attachment: 1 = X11, 2 = Wayland. */
    private var attachedKind: Int = 0

    /** True once attached on the X11/XWayland backend (vs native Wayland). */
    val isX11: Boolean get() = attachedKind == 1

    /** True once attached on the native Wayland backend. */
    private val isWayland: Boolean get() = attachedKind == 2

    /**
     * True while a compositor-driven interactive resize/move drag is in
     * flight. The compositor's grab makes GTK report a focus-out for the
     * whole drag, but a native GTK window keeps its active appearance while
     * being resized or moved — so focus loss is masked while this is set.
     * Cleared when focus comes back (the grab ended) or on the next real
     * button press (events only reach us once the grab is over).
     */
    private var compositorDragActive = false

    /**
     * Whether a compositor move or resize grab is currently in flight. Read by
     * [dev.nucleusframework.window.tao.openDecoratedWindow] to hold the
     * chrome's active appearance for the duration of the grab.
     */
    internal val isCompositorGrabActive: Boolean
        get() = compositorDragActive

    /** True while the EGL attachment is torn down because the window is hidden. */
    private var gpuSuspended: Boolean = false

    /**
     * True from a graphics device loss (#1045) until [LinuxGraphicsRecovery]
     * rebuilt this window's EGL context and Skia context: no frame renders
     * meanwhile, since every GL call on a lost context is a no-op at best.
     */
    @Volatile
    private var graphicsDeviceLost: Boolean = false

    /**
     * True when this window was created with the yaru-style hidden-titlebar
     * CSD (decorated GTK toplevel + hidden GtkHeaderBar → GTK draws the native
     * shadow ring). Set by [dev.nucleusframework.window.tao.DecoratedWindow]
     * before [attach]; only effective on Wayland non-popup windows — the
     * native layer never latches CSD elsewhere.
     */
    var nativeCsdDecorations: Boolean = false

    /** Whether the GTK-drawn CSD frame (shadow ring) is live for this window. */
    private val isCsdActive: Boolean
        get() = nativeCsdDecorations && attachedKind == 2 && !window.isPopup

    fun attach() {
        attachGpu()
        LinuxGraphicsRecovery.register(this)
        if (isCsdActive) {
            // Round the GTK frame to the same radius as the Compose corner
            // carve so the native decoration and the content coincide.
            NativeTaoBridge.nativeLinuxSetCsdCornerRadius(window.handle, cornerRadiusPx)
        }

        @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
        val dndManager =
            dev.nucleusframework.window.tao.dnd.TaoDragAndDropManager(
                getRootNode = { scene!!.rootDragAndDropNode },
                outboundLauncher = ::launchLinuxOutboundDrag,
                // The cross-window gestures ride the DnD session on native
                // Wayland; their token-only payload is meaningful here.
                acceptsPrivateData = true,
            )
        liveHosts += this
        window.contentSnapshot = ::snapshotContent
        // IME callbacks edit the focused field through `TextEditingScope`, i.e.
        // they run user code straight off a GTK IM callback — the Tao
        // counterpart of AWT's guarded `inputMethodTextChanged`.
        window.imePreedit = { text -> exceptionHandler.catchExceptions { imeSession.preedit(text) } }
        window.imeCommit = { text -> exceptionHandler.catchExceptions { imeSession.commit(text) } }
        window.imeDeleteSurrounding = { before, after ->
            exceptionHandler.catchExceptions { imeSession.deleteSurrounding(before, after) }
        }
        val platformContext =
            LinuxTaoPlatformContext(
                windowHandle = window.handle,
                dragCursor = dragCursor,
                // The custom CSD title bar is drawn inside the same Compose
                // scene as the rest of the content, so it shares the (0, 0)
                // origin with everything else. We must NOT report it as a
                // `PlatformInsets.top`: Compose's `RootMeasurePolicy` (cf.
                // `RootMeasurePolicy.skiko.kt::positionWithInsets`) applies
                // platform insets as an *additive offset* on the popup
                // position (designed for iOS notches / Android status
                // bars, where the safe area is outside the Compose surface).
                // Reporting `top = titleBarHeight` here shifts every Popup,
                // DropdownMenu, ContextMenu, and Tooltip down by that
                // amount — visible as a consistent "title-bar-height
                // downward drift" of every popup the user opens. Popups
                // are free to overlap the title bar zone; the title bar
                // composable's own z-order keeps it visually on top of
                // the page content but popups (rendered in a higher
                // ComposeSceneLayer) naturally float above both.
                topInsetPx = { 0 },
                scaleProvider = { scale },
                windowInfo = windowInfo,
                architectureComponentsOwner = architectureComponents.owner,
                semanticsOwnerListener = semanticsOwnerListener,
                dragAndDropManager = dndManager,
                textToolbar = textToolbar,
                onInputSession = { imeSession.onInputSession(it) },
                onScreenKeyboard = onScreenKeyboard,
                isWindowTransparent = fullyTransparent,
            )
        sceneBundle =
            if (nativePopupLayers) {
                // Opt-in path: every Popup becomes a Tao popup window owned by
                // this window (override-redirect on X11, wl_subsurface on
                // Wayland), so popup content can extend beyond — and float
                // independently of — the window bounds.
                platformLayersSceneBundle(
                    coroutineContext = coroutineContext + flushingDispatcher,
                    density = Density(scale),
                    layoutDirection = GlobalLayoutDirection,
                    composeSceneContext = TaoComposeSceneContext(platformContext, nativePopupLayerFactory()),
                    requestFrame = { requestRedrawCoalesced() },
                )
            } else {
                // Default: Compose Popup / DropdownMenu / Tooltip content stays
                // in the same EGL render target as the rest of the UI.
                canvasLayersSceneBundle(
                    coroutineContext = coroutineContext + flushingDispatcher,
                    density = Density(scale),
                    layoutDirection = GlobalLayoutDirection,
                    platformContext = platformContext,
                    requestFrame = { requestRedrawCoalesced() },
                )
            }
        scene?.compositionLocalContext = pendingCompositionLocalContext
        configureSceneBundle()

        // Notify popup layers when the host window moves on screen — X11
        // popups are positioned in root coordinates and don't auto-track.
        window.onMoved { _, _ ->
            if (ownerMoveListeners.isNotEmpty()) {
                for (cb in ownerMoveListeners.values.toList()) cb()
            }
        }

        // One source of truth for the scene's drop target: the callback below
        // resolves it through here, and so does an in-process driver.
        window.inboundDragAndDropNode = { scene?.rootDragAndDropNode }
        registerInboundDnD()
        registerTouch()
        architectureComponents.onAttached(focused = window.isFocused, minimized = window.isMinimized)
    }

    /**
     * EGL + Skia half of [attach]: resolves the native window handles, binds
     * an EGL context/surface, creates the per-window [DirectContext] and
     * starts the swap thread. Split out so [resumeGpu] can rebuild the GPU
     * side alone after a hide/show cycle destroyed the native surface.
     */
    private fun attachGpu() {
        check(NativeTaoBridge.isLoaded && NativeTaoEglBridge.isLoaded) {
            "Tao Linux native libraries not loaded"
        }
        // (kind, display, native_window) — see NativeTaoBridge.nativeLinuxHandles.
        //   kind=1 → Xlib  (`display` = X Display*, `native_window` = XID)
        //   kind=2 → Wayland (`display` = wl_display*, `native_window` = wl_surface*)
        // GDK auto-picks the backend: native Wayland on Wayland sessions,
        // X11 on X11 sessions or when NUCLEUS_TAO_LINUX_RENDERER=x11 forces
        // GDK_BACKEND=x11 (see lib.rs).
        val handles = NativeTaoBridge.nativeLinuxHandles(window.handle)
        require(handles != null && handles.size == 3 && handles[0].toInt() != 0) {
            "Linux window handles unavailable; window not yet realised"
        }
        val kind = handles[0].toInt()
        val display = handles[1]
        val nativeWin = handles[2]
        check(kind == 1 || kind == 2) {
            "Unsupported Tao window kind=$kind"
        }

        scale = NativeTaoBridge.nativeScaleFactor(window.handle) / 1000f

        // Initial buffer / child-window size. If we already know widthPx/heightPx
        // (post-Resized) pass those; the X11 helper otherwise queries the
        // parent via XGetWindowAttributes, the Wayland helper falls back to 1×1.
        val initialW = widthPx.coerceAtLeast(0)
        val initialH = heightPx.coerceAtLeast(0)

        attachmentHandle =
            when (kind) {
                1 -> {
                    val h = NativeTaoEglBridge.nativeAttachX11(display, nativeWin, initialW, initialH)
                    require(h != 0L) { "Failed to create EGL context for XID=$nativeWin" }
                    h
                }
                2 -> {
                    // Wayland: render into a wl_subsurface child of GTK's surface
                    // (see nucleus_tao_egl.c). initialW/initialH are already
                    // physical pixels (logical × scale), so they ARE the buffer
                    // size — do NOT multiply by scale again. We pass the integer
                    // surface scale so the child sets `buffer_scale` to match
                    // GTK's parent: a `logical × scale` px buffer is then read as
                    // `logical` surface units, fixing the oversize and input
                    // miscalibration. GTK3 reports integer scale only; true
                    // fractional (wp_viewporter + wp_fractional_scale_v1) is a
                    // future, toplevel-owning effort.
                    val physW = initialW.coerceAtLeast(1)
                    val physH = initialH.coerceAtLeast(1)
                    val bufferScale = scale.roundToInt().coerceAtLeast(1)
                    // Popup overlays: swap interval 0 — their EGL child hangs
                    // off GDK's own synchronized wl_subsurface, where Mesa's
                    // FIFO commit-timing state is never consumed and the next
                    // set_timestamp is a fatal protocol error (see
                    // TaoWindow.isPopup). Pacing there is event-driven anyway.
                    val swapInterval = if (window.isPopup) 0 else 1
                    val h =
                        NativeTaoEglBridge.nativeAttachWayland(
                            display,
                            nativeWin,
                            physW,
                            physH,
                            bufferScale,
                            swapInterval,
                        )
                    require(h != 0L) {
                        "Failed to create EGL context for wl_surface=$nativeWin — libwayland-egl missing?"
                    }
                    h
                }
                else -> error("unreachable")
            }

        // 1 GrDirectContext per window, paired with its own EGL context (see
        // nucleus_tao_egl.c). Skia's intended ownership model: one direct
        // context exclusively drives one GL context, no FBO 0 ambiguity, no
        // manual GL-state reset between frames.
        //
        // We hand Skia an `eglGetProcAddress`-backed proc loader through
        // `GLAssembledInterface` — same trick Skiko uses for Angle on Windows.
        val fnPtr = NativeTaoEglBridge.nativeGetProcAddrFunctionPointer()
        require(fnPtr != 0L) {
            "NativeTaoEglBridge.nativeGetProcAddrFunctionPointer returned 0 — libEGL.so.1 missing?"
        }
        val iface = GLAssembledInterface.createFromNativePointers(0L, fnPtr)
        val ctx = DirectContext.makeGLWithInterface(iface)
        // Anchor the GPU resource cache budget while the fresh EGL context is
        // still the one the native attach left current — writing the limit
        // purges to fit, so like every other use of the context it belongs
        // where the context is usable. See GPU_RESOURCE_CACHE_LIMIT_BYTES for
        // configuration and [purgeResizeScratchIfDue] for reclaiming a drag's
        // per-size scratch.
        ctx.resourceCacheLimit = GPU_RESOURCE_CACHE_LIMIT_BYTES
        directContext = ctx
        // Publish the TextureView handle for the fresh EGL context / Skia
        // context pair (see glTextureHostState).
        val ownAttachment = attachmentHandle
        glTextureHostState.value =
            object : TaoGlTextureHost {
                override val directContext: DirectContext = ctx

                // Bound only while this pair is the live one. A Wayland
                // hide/show rebuilds the EGL context *and* the DirectContext:
                // reading the outer attachment live would bind the *new* EGL
                // context for a consumer still holding this object's closed
                // `ctx` — a `flushAndSubmit` on it is a SIGSEGV in Skia. Once
                // the outer handle moved on (or went to 0 on detach) this
                // pair is gone, and the caller's null means "context gone".
                override fun <T> withContextCurrent(block: () -> T): T? =
                    if (attachmentHandle != ownAttachment ||
                        directContext !== this@TaoComposeSceneHostLinux.directContext
                    ) {
                        null
                    } else {
                        withEglContextCurrent(ownAttachment, block)
                    }
            }

        // The native attach binds the EGL context to *this* thread (the GTK
        // main thread). Release it so the swap thread can take it for
        // `eglSwapBuffers`. We re-bind on the main thread for every render
        // pass via [bindContextForRender].
        NativeTaoEglBridge.nativeReleaseCurrent(attachmentHandle)
        swapThread = SwapThread(attachmentHandle).also { it.start() }
        attachedKind = kind
        // Force the next render to re-push size/scale into the fresh EGL
        // surface and rebuild the Skia render target.
        lastAppliedWidthPx = -1
        lastAppliedHeightPx = -1
        lastAppliedScale = Float.NaN
    }

    /**
     * Tears down the GPU side (swap thread, Skia, EGL attachment) while the
     * window is hidden. Wayland only: `gtk_widget_hide` destroys the parent
     * `wl_surface`, and any `eglSwapBuffers` racing that destruction commits
     * to an orphaned subsurface — the compositor answers with a fatal
     * protocol error (GDK "Error 71", observed as
     * `wp_commit_timer_v1: "Commit already has timestamp"`). On X11 the XID
     * survives a hide, so the attachment is kept.
     *
     * Called synchronously (via [dev.nucleusframework.window.tao.TaoWindow.onWillHide])
     * on the event-loop thread BEFORE the GTK hide runs.
     */
    fun suspendGpu() {
        if (attachmentHandle == 0L || gpuSuspended || attachedKind != 2) return
        gpuSuspended = true
        // Wait out any in-flight swap; after the join no other thread touches
        // the EGL context (same protocol as [detach]).
        swapThread?.shutdownAndJoin()
        swapThread = null
        NativeTaoEglBridge.nativeMakeCurrent(attachmentHandle)
        cachedSurface?.close()
        closeRetainedBackBuffer()
        cachedSurface = null
        cachedRt?.close()
        cachedRt = null
        // Drop TextureView imports made on this context while it is still
        // current and alive; the composition survives the hide, so its leases
        // would otherwise hold Skia images on a destroyed context.
        directContext?.let(::releaseGlTextureImports)
        glTextureHostState.value = null
        // The DirectContext is bound to the EGL context being destroyed; the
        // scene itself survives and renders again once [resumeGpu] rebuilds it.
        directContext?.close()
        directContext = null
        NativeTaoEglBridge.nativeReleaseCurrent(attachmentHandle)
        NativeTaoEglBridge.nativeDetach(attachmentHandle)
        attachmentHandle = 0L
        // The sub-surface went with the attachment; a fresh one starts desync.
        subsurfaceSynced = false
    }

    /**
     * Rebuilds the GPU side after the GTK window was shown again — GDK has
     * created a brand-new `wl_surface`, so the EGL attachment is recreated
     * from scratch. No-op unless [suspendGpu] ran.
     */
    fun resumeGpu() {
        if (!gpuSuspended) return
        gpuSuspended = false
        attachGpu()
        // The redraw gate may have latched while hidden (invalidations with no
        // draw ever arriving); clear it so the re-arm below goes through.
        redrawPending.set(false)
        requestRedrawCoalesced()
    }

    // ── Graphics device loss (#1045) ──────────────────────────────────────

    override fun canRecoverGraphics(): Boolean = sceneBundle != null

    override fun stopGraphics() {
        graphicsDeviceLost = true
    }

    /**
     * Drops the lost GPU side — swap thread, Skia, EGL attachment — the way
     * [suspendGpu] does for a hidden Wayland window, except that the Skia
     * context is abandoned first: its GL objects died with the context, and
     * freeing them through it would be calls into a reset context. The scene,
     * its composition and its state stay; the returned rebuild attaches a
     * fresh robust context and Skia context, and throws if the driver is not
     * back yet (the recovery retries).
     */
    override fun releaseGraphics(): () -> Unit {
        if (attachmentHandle != 0L) {
            swapThread?.shutdownAndJoin()
            swapThread = null
            NativeTaoEglBridge.nativeMakeCurrent(attachmentHandle)
            directContext?.abandon()
            cachedSurface?.close()
            closeRetainedBackBuffer()
            cachedSurface = null
            cachedRt?.close()
            cachedRt = null
            // The composition re-imports its TextureViews onto the new
            // context once the state below is republished.
            directContext?.let(::releaseGlTextureImports)
            glTextureHostState.value = null
            directContext?.close()
            directContext = null
            NativeTaoEglBridge.nativeReleaseCurrent(attachmentHandle)
            NativeTaoEglBridge.nativeDetach(attachmentHandle)
            attachmentHandle = 0L
            subsurfaceSynced = false
        }
        return ::rebuildGraphics
    }

    /**
     * Makes this window's context current for a render pass, or stops on a
     * graphics device loss (#1045) before Skia records a frame onto a dead
     * context, handing the window to the recovery. Returns whether to render.
     */
    private fun bindContextForFrame(): Boolean {
        if (pendingGpuHang) {
            // The swap thread is idle (the render gate passed): the hook binds the context itself.
            pendingGpuHang = false
            NativeTaoEglBridge.nativeDebugInjectContextLoss(attachmentHandle, 1)
        }
        NativeTaoEglBridge.nativeMakeCurrent(attachmentHandle)
        val lossStatus = NativeTaoEglBridge.nativeContextLossStatus(attachmentHandle)
        if (lossStatus == 0) return true
        NativeTaoEglBridge.nativeReleaseCurrent(attachmentHandle)
        graphicsDeviceLost = true
        LinuxGraphicsRecovery.deviceLost(this, lossStatus)
        return false
    }

    private fun rebuildGraphics() {
        // A Wayland window hidden meanwhile rebuilds on show ([resumeGpu]).
        if (gpuSuspended || attachmentHandle != 0L || sceneBundle == null) return
        var attached = false
        try {
            attachGpu()
            attached = true
        } finally {
            // attachGpu failed after the native attach: leave nothing half-built for the retry.
            if (!attached) discardPartialAttach()
        }
        // The new surface starts with an empty opaque region and no content offset.
        lastOpaqueRegion = null
        refreshOpaqueRegion()
        fullPresentPending = true
    }

    private fun discardPartialAttach() {
        swapThread?.shutdownAndJoin()
        swapThread = null
        directContext?.close()
        directContext = null
        glTextureHostState.value = null
        if (attachmentHandle != 0L) {
            NativeTaoEglBridge.nativeDetach(attachmentHandle)
            attachmentHandle = 0L
        }
    }

    override fun resumeGraphics() {
        graphicsDeviceLost = false
        redrawPending.set(false)
        requestRedrawCoalesced()
    }

    /** Set by [debugInjectContextLoss] mode 1: the next render pass hangs the GPU on this context. */
    @Volatile
    private var pendingGpuHang = false

    /** Test hook (#1045): whether this host renders [taoWindow]. */
    internal fun isHostOf(taoWindow: TaoWindow): Boolean = window === taoWindow

    /** Test hook (#1045): whether the live context is robust (can report a loss). */
    internal fun isRobustForTest(): Boolean =
        attachmentHandle != 0L && NativeTaoEglBridge.nativeIsRobust(attachmentHandle)

    /**
     * Test hook (#1045): mode 0 marks the live context lost without touching
     * the GPU; mode 1 has the next render pass hang the GPU on it, for a real
     * driver reset (needs `NUCLEUS_TAO_DEBUG_GPU_HANG=1`). Main thread.
     */
    internal fun debugInjectContextLoss(mode: Int): Boolean {
        if (attachmentHandle == 0L) return false
        if (mode == 0) {
            if (!NativeTaoEglBridge.nativeDebugInjectContextLoss(attachmentHandle, 0)) return false
        } else {
            pendingGpuHang = true
        }
        redrawPending.set(false)
        requestRedrawCoalesced()
        return true
    }

    /**
     * Test hook (#1045): set on the main thread, called by the next rendered
     * frame with the ARGB of the buffer's centre pixel, read back from the GPU
     * before the swap — what this window's current context actually drew.
     */
    @Volatile
    internal var pixelProbeForTest: ((Int) -> Unit)? = null

    private fun readCenterPixel(
        surface: Surface,
        paintSize: IntSize,
    ): Int {
        val bitmap = org.jetbrains.skia.Bitmap()
        return try {
            bitmap.allocN32Pixels(1, 1)
            if (surface.readPixels(bitmap, paintSize.width / 2, paintSize.height / 2)) bitmap.getColor(0, 0) else 0
        } finally {
            bitmap.close()
        }
    }

    /** Test hook (#1045): the live EGL attachment, 0 while none. */
    internal val eglAttachmentForTest: Long get() = attachmentHandle

    /** Test hook (#1045): the live Skia context, null while none. */
    internal val directContextForTest: DirectContext? get() = directContext

    @OptIn(InternalComposeUiApi::class, androidx.compose.ui.ExperimentalComposeUiApi::class)
    private fun launchLinuxOutboundDrag(
        request: dev.nucleusframework.window.tao.dnd.TaoDragAndDropManager.OutboundRequest,
        onCompleted: (androidx.compose.ui.draganddrop.DragAndDropTransferAction?) -> Unit,
    ): Boolean {
        if (!dev.nucleusframework.window.tao.ffi.NativeTaoLinuxDndBridge.isLoaded) return false
        if (window.handle == 0L) return false
        // Synchronous path, unlike Windows (#435): the session cooperatively
        // pumps the GTK main loop, so it completes before this returns and
        // the result is reported inline.
        val action: androidx.compose.ui.draganddrop.DragAndDropTransferAction? =
            dev.nucleusframework.window.tao.dnd.TaoSceneDnD.launchOutboundDrag(
                request = request,
                dropEffectCopy = dev.nucleusframework.window.tao.ffi.NativeTaoLinuxDndBridge.DROP_EFFECT_COPY,
                dropEffectMove = dev.nucleusframework.window.tao.ffi.NativeTaoLinuxDndBridge.DROP_EFFECT_MOVE,
                dropEffectLink = dev.nucleusframework.window.tao.ffi.NativeTaoLinuxDndBridge.DROP_EFFECT_LINK,
            ) { files, text, allowedEffects ->
                // No VSync dance and no post-drag `window.resetRedrawLatch()`,
                // unlike the Windows counterpart: the session's GTK pump consumes
                // no tao event, so the `REDRAW_REQUESTED` matching a latched
                // `redrawPending` still sits in tao's draw channel when the drag
                // ends and the latch un-wedges itself on delivery.
                val icon =
                    dev.nucleusframework.window.tao.dnd.TaoSceneDnD
                        .rasterizeDragDecoration(request, window.scaleFactor)
                dev.nucleusframework.window.tao.ffi.NativeTaoLinuxDndBridge.nativeStartDrag(
                    handle = window.handle,
                    files = files,
                    text = text,
                    privateData = request.privateData,
                    allowedEffects = allowedEffects,
                    iconArgb = icon?.argb,
                    iconWidth = icon?.width ?: 0,
                    iconHeight = icon?.height ?: 0,
                    iconScale = icon?.scale ?: 1f,
                    iconHotX = icon?.hotX ?: 0,
                    iconHotY = icon?.hotY ?: 0,
                    pump = OutboundDragPump(),
                )
            }
        onCompleted(action)
        return true
    }

    /**
     * Draws the scene's current composition into a raster bitmap and returns
     * [rectPx] of it (content pixels), or the whole content when `null`. The
     * same recompose-layout-draw pass the GL frame runs, aimed at a CPU
     * surface, so it costs one extra frame and needs no context. Cleared to
     * the chrome colour like a real frame, so regions without an explicit
     * background come out as the window looks and not transparent.
     */
    private fun snapshotContent(rectPx: IntRect?): androidx.compose.ui.graphics.ImageBitmap? {
        val bundle = sceneBundle ?: return null
        val width = widthPx
        val height = heightPx
        if (width <= 0 || height <= 0) return null
        val full =
            androidx.compose.ui.graphics
                .ImageBitmap(width, height)
        val canvas = Canvas(full.asSkiaBitmap())
        canvas.clear(clearColorArgbState.value)
        bundle.render(canvas, System.nanoTime())
        val crop = rectPx?.intersect(IntRect(0, 0, width, height)) ?: return full
        if (crop.width <= 0 || crop.height <= 0) return null
        if (crop == IntRect(0, 0, width, height)) return full
        val region =
            androidx.compose.ui.graphics
                .ImageBitmap(crop.width, crop.height)
        androidx.compose.ui.graphics.Canvas(region).drawImageRect(
            image = full,
            srcOffset = crop.topLeft,
            srcSize = IntSize(crop.width, crop.height),
            dstSize = IntSize(crop.width, crop.height),
            paint =
                androidx.compose.ui.graphics
                    .Paint(),
        )
        return region
    }

    /**
     * Drives the host while an outbound drag session owns the GTK main thread —
     * see [dev.nucleusframework.window.tao.ffi.NativeTaoLinuxDndBridge.DragPump].
     *
     * Paints directly instead of going through [requestRedrawCoalesced], like
     * the Windows host and unlike the macOS one: on Linux the render happens
     * inline on this thread, and a `requestRedraw` issued during the session
     * would only land in tao's draw channel — undelivered until the drag is
     * over, which is the freeze itself. The timer is therefore the only frame
     * driver for the session, including after a tick that the swap-in-flight
     * gate skipped (the swap thread's re-arm goes through that same dead
     * channel).
     *
     * No VSync toggle and no frame throttle, unlike Windows: `eglSwapBuffers`
     * and its vsync wait run on the swap thread, and [onRedrawRequested]
     * returns immediately rather than blocking when a swap is still in flight,
     * so a tick never parks the GTK pump the drag is running on.
     *
     * Reentrancy, deliberately accepted: every frame painted here renders the
     * scene with a pointer dispatch still on the stack, since Compose enters the
     * session from inside `sendPointerEvent`. There is no way to render during
     * the drag *without* that nesting — refusing to render would just restore
     * the freeze this exists to fix — so the scene is re-entered knowingly. If
     * it proves unsafe, the principled fix is to defer `nativeStartDrag` onto
     * the main dispatcher so the session starts one loop iteration later, with
     * no Compose dispatch below it.
     *
     * Named class (not a lambda) for GraalVM JNI reachability, same as
     * [InboundDnDCallback].
     */
    private inner class OutboundDragPump :
        dev.nucleusframework.window.tao.ffi.NativeTaoLinuxDndBridge.DragPump {
        @NativeImageAccess(jni = true)
        override fun pump() {
            dev.nucleusframework.window.tao.dispatch.TaoMainDispatcher
                .pump()
            onRedrawRequested()
            // The other windows are frozen by the same dead draw channel, and
            // they are where a cross-window drag shows its feedback — the dock
            // zones lighting up in the window the pointer is over. Paint the
            // ones that asked to; their latched `redrawPending` is exactly the
            // request tao could not deliver.
            for (host in liveHosts) {
                if (host !== this@TaoComposeSceneHostLinux && host.redrawPending.get()) host.onRedrawRequested()
            }
        }
    }

    @OptIn(InternalComposeUiApi::class, androidx.compose.ui.ExperimentalComposeUiApi::class)
    private fun registerInboundDnD() {
        if (!dev.nucleusframework.window.tao.ffi.NativeTaoLinuxDndBridge.isLoaded) return
        val callback = InboundDnDCallback()
        dev.nucleusframework.window.tao.ffi.NativeTaoLinuxDndBridge
            .nativeRegister(window.handle, callback)
    }

    /**
     * Named (non-anonymous) callback class so GraalVM JNI reachability metadata
     * can register it explicitly. Anonymous classes inheriting JNI-accessible
     * interface methods aren't picked up by `GetMethodID` under native-image.
     */
    @OptIn(InternalComposeUiApi::class, androidx.compose.ui.ExperimentalComposeUiApi::class)
    private inner class InboundDnDCallback : dev.nucleusframework.window.tao.ffi.NativeTaoLinuxDndBridge.Callback {
        private fun node() = window.inboundDragAndDropNode?.invoke()

        private val dnd =
            dev.nucleusframework.window.tao.dnd.TaoSceneDnD
                .InboundState()

        @NativeImageAccess(jni = true)
        override fun onDragData(
            handle: Long,
            files: Array<String>?,
            text: String?,
            uris: Array<String>?,
        ) {
            dnd.onDragData(
                dev.nucleusframework.window.tao.dnd.TaoSceneDnD
                    .inboundPayload(files = files, text = text, uris = uris),
            )
        }

        // Linux keeps neither the macOS/Windows diagnostic logging nor their
        // `if (!hasData) return NONE` guard, so its overrides delegate straight
        // to the shared helper: `hasData` is also false for the in-process
        // private target (satellite / tab drags), which must be accepted. A
        // drag offering none of the registered targets never gets here —
        // `platform/linux/dnd.rs` refuses it natively (#1027).
        @NativeImageAccess(jni = true)
        override fun onDragEnter(
            handle: Long,
            x: Int,
            y: Int,
            modState: Int,
            hasData: Boolean,
        ): Int =
            if (dnd
                    .onDragEnter(node = node(), x = x, y = y)
            ) {
                dev.nucleusframework.window.tao.ffi.NativeTaoLinuxDndBridge.DROP_EFFECT_COPY
            } else {
                dev.nucleusframework.window.tao.ffi.NativeTaoLinuxDndBridge.DROP_EFFECT_NONE
            }

        @NativeImageAccess(jni = true)
        override fun onDragOver(
            handle: Long,
            x: Int,
            y: Int,
            modState: Int,
            hasData: Boolean,
        ): Int =
            if (dnd
                    .onDragOver(node = node(), x = x, y = y)
            ) {
                dev.nucleusframework.window.tao.ffi.NativeTaoLinuxDndBridge.DROP_EFFECT_COPY
            } else {
                dev.nucleusframework.window.tao.ffi.NativeTaoLinuxDndBridge.DROP_EFFECT_NONE
            }

        @NativeImageAccess(jni = true)
        override fun onDragLeave(handle: Long) {
            dnd
                .onDragLeave(node())
        }

        @NativeImageAccess(jni = true)
        override fun onDrop(
            handle: Long,
            x: Int,
            y: Int,
            modState: Int,
            files: Array<String>?,
            text: String?,
            uris: Array<String>?,
        ): Int =
            if (dnd
                    .onDrop(
                        node(),
                        x,
                        y,
                        dev.nucleusframework.window.tao.dnd.TaoSceneDnD
                            .inboundPayload(files = files, text = text, uris = uris),
                    )
            ) {
                dev.nucleusframework.window.tao.ffi.NativeTaoLinuxDndBridge.DROP_EFFECT_COPY
            } else {
                dev.nucleusframework.window.tao.ffi.NativeTaoLinuxDndBridge.DROP_EFFECT_NONE
            }
    }

    // ── Touch & trackpad gestures (Linux) ─────────────────────────────────
    //
    // Touchscreen multi-touch and trackpad pinch / rotate are bridged from
    // GTK 3 via `platform/linux/touch.rs` (see TOUCH_LINUX_RESEARCH_RESPONSE.md
    // for the full design). The native side translates GdkEventTouch and
    // GdkEventTouchpadPinch into the wire format below; we marshal them
    // into Compose pointer events here.
    //
    // Trackpad gesture path: magnify is forwarded as Compose `ScaleStart` /
    // `ScaleChange` / `ScaleEnd` (#660), matching the macOS host. Rotation
    // has no Compose equivalent, so it still synthesises two Touch pointers
    // around the focal point. Smart-magnify is macOS-only and is never
    // reported on Linux (no GDK equivalent).

    private fun registerTouch() {
        if (!NativeTaoLinuxTouchBridge.isLoaded) return
        val callback = InboundTouchCallback()
        NativeTaoLinuxTouchBridge.nativeRegister(window.handle, callback)
    }

    /**
     * Named (non-anonymous) callback class so GraalVM JNI reachability
     * metadata can register it explicitly — same pattern as
     * [InboundDnDCallback].
     */
    @OptIn(ExperimentalComposeUiApi::class)
    private inner class InboundTouchCallback : NativeTaoLinuxTouchBridge.Callback {
        private val eventTime = TaoTouchEventTime()

        @NativeImageAccess(jni = true)
        override fun onTouchEvent(
            handle: Long,
            eventType: Int,
            count: Int,
            ids: LongArray,
            xsFixed: LongArray,
            ysFixed: LongArray,
            pressedMask: Long,
            timestampMillis: Long,
        ) {
            // Touch runs user pointer-input code exactly like the mouse path,
            // but this bridge calls back outside `EventDispatcher.guarded`, so
            // both of the mouse wire's layers are reproduced by the guard: the
            // window's handler gets the first look, and a rethrow takes the
            // fatal path instead of unwinding into the JNI callback frame.
            guardBridgeCallback {
                val sc = scene ?: return
                if (count <= 0) return

                // Single-finger press in the resize edge band starts a native resize
                // drag — mirrors the mouse path in [onPointerButton]. The press is
                // consumed (never forwarded to Compose) so the compositor owns the
                // whole sequence, exactly like the mouse-driven resize. Positions are
                // physical px (`/ TOUCH_POSITION_SCALE`), matching what
                // [currentResizeDirection] expects. `begin_resize_drag` works during a
                // touch grab the same way `begin_move_drag` does for title-bar touch
                // drag (see the compositor pointer-grab note in [onNativeWindowDragStarted]).
                if (eventType == TaoTouchEvent.PRESS && count == 1) {
                    val direction =
                        currentResizeDirection(
                            xsFixed[0] / TOUCH_POSITION_SCALE,
                            ysFixed[0] / TOUCH_POSITION_SCALE,
                            forTouch = true,
                        )
                    if (resizeDecoration.onLeftPress(direction)) {
                        compositorDragActive = true
                        return
                    }
                    // A new finger means no compositor grab is in flight, as in
                    // [onPointerButton]: a touch-only session has no mouse motion
                    // to end it.
                    endCompositorGrab()
                }

                val pointers = ArrayList<ComposeScenePointer>(count)
                for (i in 0 until count) {
                    val pressed = (pressedMask and (1L shl i)) != 0L
                    pointers.add(
                        ComposeScenePointer(
                            id = PointerId(ids[i]),
                            position =
                                Offset(
                                    xsFixed[i] / TOUCH_POSITION_SCALE,
                                    ysFixed[i] / TOUCH_POSITION_SCALE,
                                ),
                            pressed = pressed,
                            type = PointerType.Touch,
                        ),
                    )
                }
                val composeType =
                    when (eventType) {
                        TaoTouchEvent.PRESS -> PointerEventType.Press
                        TaoTouchEvent.MOVE -> PointerEventType.Move
                        TaoTouchEvent.RELEASE, TaoTouchEvent.CANCEL -> PointerEventType.Release
                        else -> return
                    }
                if (eventType == TaoTouchEvent.RELEASE) onScreenKeyboard.onPointerActivity()
                sc.sendPointerEvent(
                    eventType = composeType,
                    pointers = pointers,
                    timeMillis = eventTime.toMillis(timestampMillis, System.currentTimeMillis()),
                    keyboardModifiers = currentKeyboardModifiers,
                )
                if (eventType == TaoTouchEvent.CANCEL) {
                    sc.cancelPointerInput()
                }
            }
        }

        @NativeImageAccess(jni = true)
        override fun onTrackpadGesture(
            handle: Long,
            kind: Int,
            phase: Int,
            xFixed: Long,
            yFixed: Long,
            valueFixed: Long,
        ) {
            guardBridgeCallback { dispatchTrackpadGesture(kind, phase, xFixed, yFixed, valueFixed) }
        }

        // The native bridge invokes these callbacks directly from its JNI
        // thread, outside `EventDispatcher.guarded`, so reproduce the mouse
        // wire's two layers here: the window's handler first, then the fatal
        // path for anything it rethrows.
        @Suppress("TooGenericExceptionCaught") // a rethrowing handler may throw anything
        private inline fun guardBridgeCallback(block: () -> Unit) {
            try {
                exceptionHandler.catchExceptions(block)
            } catch (t: Throwable) {
                TaoApplication.reportFatal(t)
            }
        }
    }

    // Mirrors `TaoComposeSceneHost.onTrackpadGesture` (macOS) — kept inline
    // rather than abstracted into a shared helper because the two hosts have
    // diverged in other dimensions (rendering, scale handling, lifecycle)
    // and a thin shared trait would obscure more than it factors.
    //
    // The same rule holds as on macOS: the rotation's Touch contacts never
    // coexist with a mouse-only event (a Scale, a scroll, a cursor move, a
    // click), since an event lists every active pointer and one without the
    // contacts reads as their release — a touch tap per step.
    //
    // What differs is the source. AppKit reports magnify and rotate as two
    // gestures, and the first to begin owns the trackpad. GDK reports ONE
    // pinch gesture whose every event carries a scale and an angle, so
    // `touch.rs` forwards a magnify and a rotate step for each, magnify
    // first: first-come would hand every pinch to Scale and make rotation
    // unreachable. So a pinch opens as Scale — no delay for the common case —
    // and its angle is only accumulated; once the rotation clearly dominates
    // (ROTATE_TAKEOVER_DEGREES turned while the scale stayed within
    // ROTATE_TAKEOVER_MAX_ZOOM) the Scale gesture closes and the contacts
    // take over, already turned by that angle so the takeover counts towards
    // `detectTransformGestures`' rotation slop. From there magnify steps
    // widen the contacts, as on macOS.
    private var gestureCenterX = 0f
    private var gestureCenterY = 0f
    private val scaleSession =
        TaoTrackpadScaleSession(cancelPointerInput = { scene?.cancelPointerInput() }) { type, factor ->
            scene?.dispatchTrackpadScale(
                x = gestureCenterX,
                y = gestureCenterY,
                type = type,
                scaleFactor = factor,
                keyboardModifiers = currentKeyboardModifiers,
            )
        }

    // A GDK pinch is in progress (BEGIN..END), whoever owns it.
    private var pinchActive = false

    // Zoom and rotation (degrees) of the pinch while Scale owns it — what the
    // takeover rule reads.
    private var pinchZoom = 1f
    private var pinchAngleDegrees = 0f

    private var rotateActive = false
    private var rotateInterrupted = false
    private var gestureAngle = 0f

    // Spacing of the rotation contacts relative to their start: magnify steps
    // that arrive while the rotation owns the pinch (1 otherwise).
    private var rotateScale = 1f

    // Ctrl+wheel is a discrete stream with no ENDED phase (unlike a native trackpad
    // gesture), so the scale gesture is released by an idle timer on this scope.
    // Deliberately NOT on the #622 fatal path: gesture helpers are isolated
    // (SupervisorJob) — a crash there costs one gesture, logged at SEVERE.
    private val gestureScope =
        CoroutineScope(coroutineContext + flushingDispatcher + SupervisorJob() + TaoNonFatalCoroutineExceptionHandler)
    private var wheelZoomEndJob: Job? = null

    private fun dispatchTrackpadGesture(
        kind: Int,
        phase: Int,
        xFixed: Long,
        yFixed: Long,
        valueFixed: Long,
    ) {
        if (scene == null) return
        gestureCenterX = xFixed / TOUCH_POSITION_SCALE
        gestureCenterY = yFixed / TOUCH_POSITION_SCALE
        val value = valueFixed / TRACKPAD_VALUE_SCALE
        when (kind) {
            TaoTrackpadGesture.MAGNIFY -> onMagnify(phase, value)
            TaoTrackpadGesture.ROTATE -> onRotate(phase, value)
        }
    }

    private fun onMagnify(
        phase: Int,
        value: Float,
    ) {
        val factor = (1f + value).coerceAtLeast(TaoTrackpadScaleSession.MIN_GESTURE_SCALE)
        if (rotateActive) {
            // The rotation owns this pinch: fold the step into the contacts.
            if (phase == TaoTrackpadPhase.BEGAN || phase == TaoTrackpadPhase.CHANGED) {
                // Bounded: past Float range the contacts become Infinity / NaN
                // points and detectZoom hands the app an infinite zoom.
                rotateScale = (rotateScale * factor).coerceIn(MIN_ROTATE_SCALE, MAX_ROTATE_SCALE)
                sendRotatePointers(PointerEventType.Move)
            }
            if (phase == TaoTrackpadPhase.ENDED || phase == TaoTrackpadPhase.CANCELLED) pinchActive = false
            return
        }
        when (phase) {
            TaoTrackpadPhase.BEGAN -> {
                // A Ctrl+wheel burst still closing must not end the pinch's gesture.
                wheelZoomEndJob?.cancel()
                wheelZoomEndJob = null
                pinchActive = true
                rotateInterrupted = false
                pinchZoom = factor
                pinchAngleDegrees = 0f
                scaleSession.start()
                scaleSession.magnifyBy(value)
            }
            TaoTrackpadPhase.CHANGED -> {
                if (rotateInterrupted) return
                pinchZoom *= factor
                scaleSession.magnifyBy(value)
            }
            TaoTrackpadPhase.ENDED, TaoTrackpadPhase.CANCELLED -> {
                pinchActive = false
                scaleSession.end(cancelled = phase == TaoTrackpadPhase.CANCELLED)
            }
        }
    }

    private fun onRotate(
        phase: Int,
        value: Float,
    ) {
        if (phase == TaoTrackpadPhase.ENDED || phase == TaoTrackpadPhase.CANCELLED) {
            rotateInterrupted = false
            endRotate(cancelled = phase == TaoTrackpadPhase.CANCELLED)
            return
        }
        if (rotateInterrupted) return
        if (rotateActive) {
            applyRotateDelta(value)
            sendRotatePointers(PointerEventType.Move)
            return
        }
        // Compose has no rotation event: while Scale owns the pinch the angle
        // only counts towards the takeover.
        pinchAngleDegrees += value
        val zoomed = pinchZoom !in (1f / ROTATE_TAKEOVER_MAX_ZOOM)..ROTATE_TAKEOVER_MAX_ZOOM
        if (!pinchActive || zoomed || abs(pinchAngleDegrees) < ROTATE_TAKEOVER_DEGREES) return
        scaleSession.end()
        rotateActive = true
        rotateScale = 1f
        gestureAngle = 0f
        sendRotatePointers(PointerEventType.Press)
        applyRotateDelta(pinchAngleDegrees)
        sendRotatePointers(PointerEventType.Move)
    }

    /**
     * A mouse-only event is about to reach the scene while the rotation
     * contacts are down: it would read as their release, so end the rotation
     * first — cancelled, so the contacts do not land as a tap. The rest of
     * that pinch is ignored.
     */
    private fun interruptRotation() {
        if (!rotateActive) return
        rotateInterrupted = true
        endRotate(cancelled = true)
    }

    private fun applyRotateDelta(degrees: Float) {
        // `touch.rs` converts GDK's per-event radians into degrees. GDK's
        // angle_delta is positive clockwise on screen, which is Compose's
        // y-down rotation sense too — no flip, unlike AppKit's y-up rotation.
        gestureAngle += degrees * (Math.PI.toFloat() / DEGREES_PER_RADIAN)
    }

    @OptIn(ExperimentalComposeUiApi::class)
    private fun sendRotatePointers(eventType: PointerEventType) {
        val sc = scene ?: return
        val radius = TRACKPAD_BASE_RADIUS_PX * rotateScale
        val dx = radius * cos(gestureAngle)
        val dy = radius * sin(gestureAngle)
        val pressed = eventType != PointerEventType.Release
        val pointers =
            listOf(
                ComposeScenePointer(
                    id = TaoTrackpadRotationContacts.A,
                    position = Offset(gestureCenterX - dx, gestureCenterY - dy),
                    pressed = pressed,
                    type = PointerType.Touch,
                ),
                ComposeScenePointer(
                    id = TaoTrackpadRotationContacts.B,
                    position = Offset(gestureCenterX + dx, gestureCenterY + dy),
                    pressed = pressed,
                    type = PointerType.Touch,
                ),
            )
        sc.sendPointerEvent(
            eventType = eventType,
            pointers = pointers,
            keyboardModifiers = currentKeyboardModifiers,
        )
    }

    private fun endRotate(cancelled: Boolean) {
        if (!rotateActive) return
        // Cancel first: a Release delivered before the cancel is an ordinary
        // unconsumed touch-up, which a tap detector takes as a tap. After it,
        // the Release only clears the scene's record of the contacts.
        if (cancelled) scene?.cancelPointerInput()
        sendRotatePointers(PointerEventType.Release)
        rotateActive = false
        gestureAngle = 0f
        rotateScale = 1f
    }

    /** Current scale factor (logical→physical multiplier). */
    fun density(): Float = scale

    // Hop the debounced semantics walk onto the GTK main thread (it touches
    // Compose state); it runs between frames. See AbstractTaoComposeSceneHost.
    override fun dispatchA11yWalk(block: () -> Unit) {
        flushingDispatcher.enqueue(Runnable { block() })
    }

    // Guarded like AWT's `ComposeSceneMediator.setContent`: the first
    // composition runs inside this call, so content that throws while mounting
    // must reach the window's handler instead of unwinding into the Tao loop.
    fun setContent(content: @Composable () -> Unit) =
        exceptionHandler.catchExceptions {
            scene?.setContent {
                // Capture the standard FocusManager from the composition
                // so the overlay controller can call `clearFocus(force =
                // true)` to break a `BasicTextField`'s "Captured" focus
                // state when a context menu dismisses (the scene-level
                // `releaseFocus()` only clears Active/ActiveParent and
                // leaves the caret visible).
                val fm = androidx.compose.ui.platform.LocalFocusManager.current
                androidx.compose.runtime.SideEffect {
                    capturedFocusManager = fm
                }
                // GTK clipboard instead of AWT's X11-only one: the window lives on
                // whichever GDK backend the session provides, and on Wayland the
                // two selections are not the same one (issue #582).
                ProvideTaoClipboard {
                    TaoTextToolbarHost(textToolbar, content)
                }
            }
        }

    /**
     * Recomposes and lays the scene out without drawing — for a window that is
     * not mapped yet, so no frame will do it (wrap-content sizing, #532).
     */
    fun layoutNow() {
        sceneBundle?.composeAndLayoutNow()
    }

    /**
     * Forwards a parent composition's locals into this scene via
     * `ComposeScene.compositionLocalContext` — applied above the scene's own
     * `LocalComposeSceneContext`, so popups keep routing into THIS scene. See
     * [dev.nucleusframework.window.tao.LocalTaoCompositionLocalContextBridge].
     */
    fun setSceneCompositionLocalContext(context: androidx.compose.runtime.CompositionLocalContext?) {
        pendingCompositionLocalContext = context
        scene?.compositionLocalContext = context
    }

    fun onResized(
        widthPxNew: Int,
        heightPxNew: Int,
    ) {
        // Live DPI changes don't reach us through ScaleFactorChanged on the GTK
        // backend: tao's `connect_scale_factor_notify` only stores the new
        // factor, it never emits the event (unlike Windows/macOS). An integer
        // scale crossing (e.g. 100%→125%, which flips GDK scale 1→2) does fire a
        // GTK configure → a Resized with the new *physical* size, so we re-read
        // the live scale here and apply it before sizing the scene. Without this
        // the new physical size lands with a stale density / buffer_scale and the
        // window renders ~scale× oversized until the app is restarted.
        val liveScale = NativeTaoBridge.nativeScaleFactor(window.handle) / 1000f
        if (liveScale > 0f && liveScale != scale) {
            onScaleFactorChanged(liveScale)
        }
        if (widthPxNew == widthPx && heightPxNew == heightPx) return
        widthPx = widthPxNew
        heightPx = heightPxNew

        // Enter / refresh the resize burst: drop vsync so the next buffer can
        // land without waiting on a frame callback. Wayland only — X11 has no
        // subsurface/geometry lag of this kind. All DEs (GNOME, KDE, …).
        lastResizeEventNs = System.nanoTime()
        if (attachedKind == 2 && !window.isPopup) {
            // Keep VSync when the scene composites a TextureView or holds a
            // TaoGpuRenderContext consumer — the Linux twin of the Windows
            // modal-loop rule (#484). At interval 0 their withFrameNanos
            // producers re-enter the render path at event-pump speed for the
            // whole drag; such a window trades the burst's catch-up latency
            // for a display-paced frame clock. Windows without frame-paced
            // GPU content keep the interval-0 burst unchanged.
            val framePacedContent =
                directContext?.let {
                    hasGlTextureImports(it) || TaoGpuRenderContextConsumers.isActive(it)
                } == true
            if (!resizeBurstActive && !framePacedContent) {
                resizeBurstActive = true
                setSwapIntervalAsync(0)
            }
            // Sync mode for the whole burst (#444): the compositor then applies
            // our buffer *with* GTK's toplevel commit — the one that carries the
            // new geometry — instead of whenever it arrives. That is only
            // atomic if the buffer is committed before GTK's, which is what
            // rendering from the toplevel's `draw` signal guarantees (see
            // [onToplevelDraw]); without that hook sync would just delay every
            // frame by one GTK paint, so it is armed only once the hook is —
            // and only with the interval-0 burst, since a swap that waited for
            // a frame callback would wait for the GTK commit this very frame
            // has yet to make.
            val inFrameWanted = resizeBurstActive && !inFrameBurst && !inFrameStalled && !parentObscured()
            if (inFrameWanted && attachmentHandle != 0L && ensureToplevelDrawHook()) {
                inFrameBurst = true
                // The interval-0 present must be in force before the first
                // synced commit: a synced commit made with interval 1 registers
                // a frame callback that only fires with GTK's commit, and the
                // next swap would wait for it inside GTK's draw.
                setSwapIntervalAsync(0)
            }
            // Two catch-up frames: (1) swap that allocates the new buffer,
            // (2) paint into it. Refreshed on every motion so a continuous
            // drag always has headroom after the last pixel.
            postResizeCatchUpFrames.set(2)
        }

        // Throttle scene.size updates to ~60fps so Compose can reuse its
        // layout cache between resize events. GTK fires an event for every
        // pixel of mouse movement; without throttling every frame is an
        // expensive first-frame-at-new-size (full remeasure: 80-150ms).
        // The EGL surface resize is deferred to `applyPendingNativeResize` in
        // `onRedrawRequested`, so the native side is always in sync.
        val now = System.nanoTime()
        if (now - lastSceneSizeUpdateNs >= sceneSizeUpdateIntervalNs) {
            scene?.size = IntSize(widthPx, heightPx)
            updateWindowInfoSize()
            lastSceneSizeUpdateNs = now
        }
        val opaqueScale = scale.roundToInt().coerceAtLeast(1)
        pushOpaqueRegion(
            (widthPx / opaqueScale).coerceAtLeast(1),
            (heightPx / opaqueScale).coerceAtLeast(1),
        )
        // Arm the periodic in-drag purge of the per-size GPU scratch — see
        // [resizePurgeDue] for why it can't run right here.
        if (now - lastResizePurgeNs >= GPU_RESIZE_PURGE_INTERVAL_NS) {
            lastResizePurgeNs = now
            resizePurgeDue = true
        }
        requestRedrawCoalesced()
    }

    /**
     * Hands the swap thread the interval the burst state calls for.
     * Ends the resize burst once the window has been stable for
     * [RESIZE_BURST_HOLD_NS].
     */
    private fun updateResizeBurstSwapInterval() {
        if (attachmentHandle == 0L || attachedKind != 2 || window.isPopup) return
        endResizeBurstIfStale()
        if (swapThread == null) {
            pendingSwapIntervalNoThread?.let { NativeTaoEglBridge.nativeSetSwapInterval(attachmentHandle, it) }
            pendingSwapIntervalNoThread = null
        }
    }

    /**
     * Ends the resize burst — and with it in-frame rendering — once the
     * window has been still for [RESIZE_BURST_HOLD_NS]. Needs no GL context,
     * so it also runs from [onRedrawRequested]: while in-frame, the render
     * pass only runs from GTK's draw, and the burst's end must not wait for
     * a paint GTK may never make.
     */
    private fun endResizeBurstIfStale() {
        if (attachmentHandle == 0L || attachedKind != 2 || window.isPopup) return
        val burstOver = lastResizeEventNs > 0L && System.nanoTime() - lastResizeEventNs >= RESIZE_BURST_HOLD_NS
        if (!burstOver) return
        if (resizeBurstActive) {
            resizeBurstActive = false
            setSwapIntervalAsync(1)
        }
        inFrameStalled = false
        leaveInFrameRendering()
    }

    /**
     * Back to rendering from the event loop: `set_desync` applies whatever
     * the compositor still caches, so the last in-frame frame is never
     * stranded.
     */
    private fun leaveInFrameRendering() {
        toplevelDrawAskedNs = 0L
        inFrameBurst = false
        if (subsurfaceSynced) {
            subsurfaceSynced = false
            NativeTaoEglBridge.nativeSetSubsurfaceSync(attachmentHandle, false)
        }
    }

    /**
     * Hands the swap thread the `eglSwapInterval` to apply before its next
     * present — the thread that owns the context when it matters. Applied
     * directly when there is no swap thread (X11 fallback paths).
     */
    private fun setSwapIntervalAsync(interval: Int) {
        if (appliedSwapInterval == interval) return
        appliedSwapInterval = interval
        val st = swapThread
        if (st != null) st.requestSwapInterval(interval) else pendingSwapIntervalNoThread = interval
    }

    /** Interval still to apply from the render pass when there is no swap thread to hand it to. */
    private var pendingSwapIntervalNoThread: Int? = null

    /**
     * Keeps the content subsurface aligned with GTK's content area. With the
     * yaru-style hidden-titlebar CSD (Wayland, non-popup), GTK draws its
     * native drop shadow into the toplevel surface and allocates the content
     * child at (marginLeft, marginTop); the EGL subsurface must sit exactly
     * there. (0,0) otherwise — and after maximize/fullscreen/tile, where GTK
     * collapses the margins. Called once per rendered frame; both the origin
     * query and the native set are cheap, and the C side no-ops when the
     * offset is unchanged.
     */
    private fun applyContentOffset() {
        if (attachmentHandle == 0L || attachedKind != 2 || window.handle == 0L) return
        val packed = NativeTaoBridge.nativeLinuxContentOrigin(window.handle)
        val xLogical = (packed shr 32).toInt()
        val yLogical = packed.toInt()
        if (NativeTaoEglBridge.nativeSetContentOffset(attachmentHandle, xLogical, yLogical)) {
            // The new position is pending parent state: GTK's next commit
            // applies it, and after a maximize/restore GTK is idle — ask it
            // to paint. (Committing the parent ourselves is not safe; see the
            // native side.)
            val gtkWindow = NativeTaoBridge.nativeLinuxGtkWindow(window.handle)
            if (gtkWindow != 0L && NativeTaoLinuxWidgetBridge.isLoaded) {
                NativeTaoLinuxWidgetBridge.nativeQueueToplevelDraw(gtkWindow)
            }
        }
    }

    /**
     * Tells the compositor which part of our surface is fully opaque, so it can
     * skip compositing the drop shadow's interior and GTK's toplevel underneath
     * us. Nothing declared this before, so the compositor blended all three
     * across the whole window on every frame — which slows its frame callbacks,
     * which throttles GDK's frame clock, which is what caps how fast the window
     * edge moves during a resize.
     *
     * Cleared when:
     *  - the window is genuinely translucent: [clearColorArgbState] alpha < 255
     *  - a [NativeView] GtkWidget is attached: Compose clears that rect to
     *    alpha 0 so the native widget can show through; claiming the surface
     *    opaque there makes the compositor drop GTK/WebKit underneath and
     *    produces damage/cursor trails
     *
     * The rounded corners are excluded for the same reason — see
     * [applyFrameDecoration], which carves them out.
     */
    private fun pushOpaqueRegion(
        logicalW: Int,
        logicalH: Int,
    ) {
        if (attachmentHandle == 0L) return
        val opaque =
            (clearColorArgbState.value ushr 24) and 0xFF == 0xFF &&
                attachedNativeViews.isEmpty()
        if (!opaque) {
            if (lastOpaqueRegion != null) {
                NativeTaoEglBridge.nativeSetOpaqueRegion(attachmentHandle, 0, 0, 0)
                lastOpaqueRegion = null
            }
            return
        }
        val squared = window.isMaximized || window.isFullscreen || window.isTiled
        val radius = if (cornerRadiusPx > 0 && !squared) cornerRadiusPx else 0
        val key = Triple(logicalW, logicalH, radius)
        if (key == lastOpaqueRegion) return
        lastOpaqueRegion = key
        NativeTaoEglBridge.nativeSetOpaqueRegion(attachmentHandle, logicalW, logicalH, radius)
    }

    /** Re-pushes the opaque region for the current size (e.g. after NativeView attach). */
    private fun refreshOpaqueRegion() {
        if (widthPx <= 0 || heightPx <= 0) return
        val opaqueScale = scale.roundToInt().coerceAtLeast(1)
        pushOpaqueRegion(
            (widthPx / opaqueScale).coerceAtLeast(1),
            (heightPx / opaqueScale).coerceAtLeast(1),
        )
    }

    /**
     * Applies (or clears) the rounded-rectangle XShape on the GL surface.
     * Called on every resize and any time the maximized/fullscreen flag may
     * have changed. Mirrors `window-core/DecoratedWindowCore.kt`'s
     * `updateWindowShape()`: rectangular when the window fills the screen,
     * rounded otherwise.
     */
    fun onScaleFactorChanged(newScale: Float) {
        if (newScale == scale) return
        scale = newScale
        scene?.density = Density(scale)
        updateWindowInfoSize()
        requestRedrawCoalesced()
    }

    /**
     * Pushes the current `widthPx`/`heightPx`/`scale` to the GLX child window
     * + rounded-shape + Skia surface cache, but only if any of them has
     * changed since the last apply. Called from [onRedrawRequested] so a
     * burst of resize events collapses to one X11 round-trip per actual frame.
     */
    private fun applyPendingNativeResize() {
        if (attachmentHandle == 0L) return
        if (widthPx <= 0 || heightPx <= 0) return
        // Layout always tracks the window: Compose measures for the size the
        // window *is*, never for the size its buffer happens to have caught up
        // to. Only the render target follows the buffer (see [resolvePaintSize]).
        val currentSize = IntSize(widthPx, heightPx)
        if (scene?.size != currentSize) {
            scene?.size = currentSize
            updateWindowInfoSize()
            lastSceneSizeUpdateNs = System.nanoTime()
        }
        if (widthPx == lastAppliedWidthPx &&
            heightPx == lastAppliedHeightPx &&
            scale == lastAppliedScale
        ) {
            return
        }
        NativeTaoEglBridge.nativeResize(attachmentHandle, widthPx, heightPx, scale)
        pushedNativeResize = true
        // The Skia surface is rebuilt from the *drawable's* size, so
        // [ensurePaintSurface] decides when to recreate it. A scale change
        // does not resize the drawable at all but changes how the surface is
        // built; that rebuild needs the context, which is not current here.
        if (scale != lastAppliedScale) surfaceRebuildDue = true
        lastAppliedWidthPx = widthPx
        lastAppliedHeightPx = heightPx
        lastAppliedScale = scale
    }

    /**
     * Reclaims the per-size GPU scratch a live resize mints, while the sizes
     * are still streaming — the Linux half of what
     * [TaoComposeSceneHostWindows.onResized] does inside the OS modal
     * resize/move loop. Toggling the limit to 0 runs Skia's `purgeAsNeeded`
     * inline, releasing every unlocked resource; restoring the budget lets the
     * next frame re-mint only what it needs. The only purge primitive skiko
     * exposes — see [GPU_RESOURCE_CACHE_LIMIT_BYTES].
     *
     * Called from the render pass, right after [applyPendingNativeResize] has
     * closed the [cachedSurface]/[cachedRt] of the previous size: their backing
     * render target and stencil are unlocked at exactly this point, so this is
     * where the toggle actually returns memory rather than merely walking the
     * cache. It is also the only point where this host's EGL context is current
     * on this thread — the purge issues `glDelete*`, and the same foreign-context
     * hazard the Windows host documents on its own purge applies here, only
     * worse: every Linux surface owns a *private*, unshared context (a popup
     * layer, a tray panel, a sibling window), so ids collide wholesale and a
     * purge against the wrong binding deletes a sibling's live textures.
     * Binding from [onResized] instead would be both racy (the swap thread may
     * hold our context) and pointless, since the frame that follows re-binds
     * anyway.
     *
     * Deliberately only the *in-drag* half of the Windows behaviour: there is
     * no settle purge and no `System.gc()` nudge, for the same reason macOS has
     * none (see [TaoComposeSceneHost.purgeResizeScratchIfDue]). GTK gives us no
     * drag-end signal to hang them on — the compositor-driven resize grab ends
     * with nothing more than pointer events resuming — and a timer standing in
     * for it buys a stop-the-world collection after every zoom, snap and
     * programmatic resize. The reclaim #638 is really after is at rest, not at
     * drag end.
     */
    private fun purgeResizeScratchIfDue(ctx: DirectContext) {
        if (!resizePurgeDue) return
        resizePurgeDue = false
        ctx.resourceCacheLimit = 0
        ctx.resourceCacheLimit = GPU_RESOURCE_CACHE_LIMIT_BYTES
    }

    /**
     * Minimize is the at-rest moment #638 is after: nothing of the window is
     * visible, so the cache a busy stretch filled can go back to the system and
     * the re-mint is paid at restore, where a first frame redraws everything
     * anyway. Without it the cache stays at its high-water mark for the life
     * of the process — Skia only evicts when a new allocation would exceed the
     * budget, and a minimized window allocates nothing.
     */
    fun onMinimizedChanged(minimized: Boolean) {
        architectureComponents.onMinimizedChanged(minimized)
        if (minimized) purgeGpuResourceCacheAtRest(REST_PURGE_SWAP_WAIT_NS)
    }

    /**
     * [purgeAtRest] outside a frame. It issues `glDelete*`, so this host's EGL
     * context has to be current — which it can only be once the swap thread
     * has handed it back. Only the render thread
     * (this one) queues swaps, so a swap thread found idle stays idle until we
     * release the context again. A present that does not drain within
     * [swapWaitNs] (a Wayland compositor withholding the frame callback of a
     * hidden surface) skips the purge: binding now would steal the context
     * mid-swap. So does a size not yet pushed to the native window —
     * `eglMakeCurrent` would acquire a back buffer at the old one (#444).
     * Returns `false` when skipped, `true` when done or nothing to do (no
     * context: a Wayland hide closed it in [suspendGpu]).
     *
     * Not under a live [TaoGpuRenderContextConsumers] consumer: an in-process
     * renderer drawing on this context must not lose its cache mid-frame (#478).
     */
    private fun purgeGpuResourceCacheAtRest(swapWaitNs: Long): Boolean {
        val ctx = directContext ?: return true
        if (attachmentHandle == 0L || TaoGpuRenderContextConsumers.isActive(ctx)) return true
        if (swapThread?.awaitIdle(swapWaitNs) == false) {
            linuxHostLogger.fine("swap still in flight; GPU resource cache purge skipped")
            return false
        }
        if (widthPx != lastAppliedWidthPx || heightPx != lastAppliedHeightPx || scale != lastAppliedScale) {
            return false
        }
        NativeTaoEglBridge.nativeMakeCurrent(attachmentHandle)
        // Same reason as the frame path: an embed may have run GL on this
        // thread since, leaving Skia's cached GL state stale.
        if (foreignGlInterop) ctx.resetGLAll()
        ctx.purgeAtRest()
        NativeTaoEglBridge.nativeReleaseCurrent(attachmentHandle)
        return true
    }

    /**
     * The compositor grab is over: drops the focus mask and gives the lifecycle
     * the real focus, which a focus-out masked during the grab left behind.
     */
    private fun endCompositorGrab() {
        if (!compositorDragActive) return
        compositorDragActive = false
        architectureComponents.onFocusChanged(windowInfo.isWindowFocused)
    }

    fun onFocusChanged(focused: Boolean) {
        if (!focused) dragCursor.cancel()
        // NB: do NOT clear compositorDragActive on focus-in here. GNOME toggles
        // keyboard focus *during* a compositor resize/move grab, and clearing on
        // that mid-grab focus-in would unmask the following focus-out and flip
        // the chrome inactive for the rest of the drag. The grab-ended signal
        // is real pointer input resuming (see [onPointerMove] / [onPointerButton]),
        // which the compositor withholds for the whole grab.
        windowInfo.isWindowFocused = focused
        // Masked like the chrome is (see [isCompositorGrabActive]): GNOME reports a
        // focus-out for the whole of a resize or move grab, and the lifecycle must
        // not pause and resume on every drag.
        architectureComponents.onFocusChanged(focused || compositorDragActive)
        if (!focused) interruptRotation()
    }

    private fun updateWindowInfoSize() {
        windowInfo.containerSize = IntSize(widthPx, heightPx)
        if (scale > 0f) {
            val dpW = (widthPx / scale)
            val dpH = (heightPx / scale)
            windowInfo.containerDpSize = DpSize(dpW.dp, dpH.dp)
        }
    }

    fun onRedrawRequested() {
        endResizeBurstIfStale()
        if (inFrameRenderActive()) {
            val now = System.nanoTime()
            if (toplevelDrawAskedNs != 0L && now - toplevelDrawAskedNs >= IN_FRAME_DRAW_GRACE_NS) {
                // GTK has not painted since we asked: its frame clock is
                // frozen on a frame callback the compositor is withholding
                // (the parent of a maximized or tiled window is fully covered
                // by our opaque content, and Mutter sends none to an obscured
                // surface). Waiting on it would be waiting forever — render
                // from here for the rest of the burst, as before #444.
                linuxHostLogger.fine("GTK did not answer queue_draw within the grace; leaving in-frame rendering")
                inFrameStalled = true
                leaveInFrameRendering()
            } else {
                // Tao delivers this from its event loop, *after* GTK's paint
                // phase — GDK has already committed the toplevel. Rendering
                // here would put the frame one GTK commit behind its geometry
                // (#444). Ask GTK for a paint instead and render from its
                // `draw` signal; only an invalidation we were asked for
                // warrants one, or Tao's own draw handler (which also posts a
                // redraw) would drive an endless repaint loop.
                if (redrawPending.getAndSet(false)) askToplevelDraw(now)
                return
            }
        }
        renderFrame(inFrame = false)
    }

    /**
     * `queue_draw` on the toplevel, remembering the first unanswered ask and
     * arming a redraw past [IN_FRAME_DRAW_GRACE_NS] so an unanswered one is
     * noticed even when nothing else invalidates — a static UI after a
     * maximize would otherwise sit frozen until its next invalidation.
     */
    private fun askToplevelDraw(now: Long) {
        queueToplevelDraw()
        if (toplevelDrawAskedNs != 0L) return
        toplevelDrawAskedNs = now
        DelayScheduler.schedule(
            { requestRedrawCoalesced() },
            IN_FRAME_DRAW_GRACE_NS / 1_000_000L + IN_FRAME_DRAW_WATCHDOG_SLACK_MS,
            TimeUnit.MILLISECONDS,
        )
    }

    /**
     * GTK's `draw` signal on the toplevel, before GDK commits it (#444). While
     * the content sub-surface is synced this is the only place a frame is
     * rendered: it waits for the previous swap, renders at the window's
     * current size and waits for this frame's swap, so the buffer is cached
     * compositor-side when GTK's commit — geometry included — applies it.
     * Both waits are bounded; a late frame merely shows on the next commit.
     */
    fun onToplevelDraw() {
        if (!isWayland || attachedKind == 0 || window.isPopup) return
        // GTK answered; whether this draw renders is a separate matter.
        toplevelDrawAskedNs = 0L
        // GTK is painting — and about to commit — a configure Tao has not told
        // us about yet: its `configure-event` goes through the same event
        // channel as its draw. Take the size from GTK itself so this very
        // paint gets content of that size.
        adoptGtkClientSize()
        if (!inFrameRenderActive()) return
        if (parentObscured()) {
            // The state flag can land after the Resized that armed the burst;
            // this paint must then be GTK's last, and the invalidation it was
            // asked for goes back to the event loop.
            inFrameStalled = true
            leaveInFrameRendering()
            requestRedrawCoalesced()
            return
        }
        val st = swapThread
        if (st != null && !st.awaitIdleOrMarkOwed(IN_FRAME_SWAP_WAIT_NS)) return
        if (!subsurfaceSynced) {
            // Armed only while no swap is in flight: a commit already on its
            // way with a frame callback attached would otherwise be cached, and
            // its callback — which the next swap waits for — would need the
            // GTK commit this draw has yet to return to.
            subsurfaceSynced = true
            NativeTaoEglBridge.nativeSetSubsurfaceSync(attachmentHandle, true)
        }
        renderFrame(inFrame = true)
        // While synced, frames show only with a GTK commit: keep GTK painting
        // until the burst has ended (the render pass leaves sync mode once the
        // window has been still for the hold), so the last frame is never
        // stranded in the compositor's cache. Watched like any other ask:
        // this paint's commit may be the one the compositor stops answering.
        if (inFrameRenderActive()) askToplevelDraw(System.nanoTime())
    }

    /** Whether frames are rendered from GTK's `draw` signal right now — see [onToplevelDraw]. */
    private fun inFrameRenderActive(): Boolean =
        (subsurfaceSynced || inFrameBurst) &&
            isWayland &&
            attachedKind == 2 &&
            !window.isPopup &&
            toplevelDrawHookId != 0L

    /**
     * Feeds GTK's current client size through [onResized] when it differs from
     * ours — the configure GTK is laying out and painting right now (#444).
     * Physical px, at GDK's integer surface scale like Tao's own report.
     */
    private fun adoptGtkClientSize() {
        if (window.handle == 0L || !NativeTaoLinuxWidgetBridge.isLoaded) return
        val gtkWindow = NativeTaoBridge.nativeLinuxGtkWindow(window.handle)
        if (gtkWindow == 0L) return
        val packed = NativeTaoLinuxWidgetBridge.nativeToplevelClientSize(gtkWindow)
        if (packed == 0L) return
        val s = scale.roundToInt().coerceAtLeast(1)
        val w = (packed ushr 32).toInt() * s
        val h = (packed and 0xFFFFFFFFL).toInt() * s
        if (w > 0 && h > 0 && (w != widthPx || h != heightPx)) onResized(w, h)
    }

    /** Handler id of the toplevel `draw` hook, 0 until connected — see [ensureToplevelDrawHook]. */
    private var toplevelDrawHookId: Long = 0L
    private var toplevelDrawHookWindow: Long = 0L

    /** Connects [onToplevelDraw] to the toplevel once; `true` when the hook is in place. */
    private fun ensureToplevelDrawHook(): Boolean {
        if (!NativeTaoLinuxWidgetBridge.isLoaded || window.handle == 0L) return false
        val gtkWindow = NativeTaoBridge.nativeLinuxGtkWindow(window.handle)
        if (gtkWindow == 0L) return false
        // One attempt per GtkWindow: a refused connection does not heal, and retrying it from
        // every frame floods the log with the same JNI error.
        if (toplevelDrawHookWindow == gtkWindow) return toplevelDrawHookId != 0L
        toplevelDrawHookWindow = gtkWindow
        toplevelDrawHookId =
            NativeTaoLinuxWidgetBridge.nativeConnectToplevelDraw(
                gtkWindow,
                object : NativeTaoLinuxWidgetBridge.ToplevelDrawCallback {
                    override fun onToplevelDraw() = this@TaoComposeSceneHostLinux.onToplevelDraw()
                },
            )
        return toplevelDrawHookId != 0L
    }

    private fun queueToplevelDraw() {
        if (window.handle == 0L || !NativeTaoLinuxWidgetBridge.isLoaded) return
        val gtkWindow = NativeTaoBridge.nativeLinuxGtkWindow(window.handle)
        if (gtkWindow != 0L) NativeTaoLinuxWidgetBridge.nativeQueueToplevelDraw(gtkWindow)
    }

    /**
     * A scale change does not resize the drawable but changes how the Skia
     * surface is built; drop the cached one once the context is current.
     */
    private fun rebuildSurfaceIfDue() {
        if (!surfaceRebuildDue) return
        surfaceRebuildDue = false
        cachedSurface?.close()
        closeRetainedBackBuffer()
        cachedSurface = null
        cachedRt?.close()
        cachedRt = null
    }

    /**
     * The start of [renderFrame]: opens its redraw gate, notes a redraw
     * the scene did not ask for, and returns true when this frame is not drawn
     * now — the window minimized, or held after an idle frame.
     */
    private fun frameDeferred(inFrame: Boolean): Boolean {
        val askedByScene = redrawPending.getAndSet(false)
        // A redraw the scene did not ask for comes from the OS — an expose, a
        // map, a restore — and may mean the window lost its pixels (X11 with
        // no compositor). Whatever the damage, the next frame is presented in
        // full (#755); latched, so a frame deferred behind a busy swap keeps it.
        if (!askedByScene && !inFrame) fullPresentPending = true

        // Minimized: skip before the frame-clock tick so animations park and
        // the loop goes idle. Belt-and-suspenders here — the swap-in-flight
        // back-pressure below already throttles an occluded/minimised window —
        // but this also covers the app-synthesised minimize (Wayland reports no
        // iconified state). redrawPending is already cleared above, so restore's
        // requestRedraw re-arms cleanly. The scene's coroutines keep running
        // meanwhile, between frames (#754). A frame following one that
        // presented nothing waits for the display's rhythm (#755).
        if (window.isMinimized) return true
        return !inFrame && !fullPresentPending && heldByIdleFramePacing()
    }

    /**
     * In-frame only (#444): the swap thread's `eglSwapBuffers` (interval 0 for
     * the burst, so no frame-callback wait) attaches and commits the buffer;
     * in sync mode the compositor caches it until the parent commits — which
     * GDK does right after the draw handler returns. Waiting here is what puts
     * geometry and content in that one commit.
     */
    private fun awaitInFrameSwap() {
        if (swapThread?.awaitIdle(IN_FRAME_SWAP_WAIT_NS) == false) {
            linuxHostLogger.fine("in-frame swap did not complete within the budget; frame lands late")
        }
    }

    private fun renderFrame(inFrame: Boolean) {
        // Open the redraw gate first thing: any invalidation triggered while
        // we're in this method (state writes inside scene.render, animation
        // continuations resuming under sendFrame, observers firing during
        // sendApplyNotifications) can re-arm a redraw for the next tick.
        // Resetting *after* the early-return below would leave the gate
        // armed permanently if we skip this frame, and Compose would never
        // be able to schedule another redraw — i.e. the app would freeze.
        if (frameDeferred(inFrame)) return
        if (graphicsDeviceLost) return

        // Wait for the previous frame's `eglSwapBuffers` to complete on the
        // swap thread before issuing the next render. This is what gives us
        // hardware vsync without melting CPU: the swap thread parks in
        // `eglSwapBuffers` until the compositor signals it can present
        // (16.7 ms on a 60 Hz display, 6.9 ms on a 144 Hz display, etc.),
        // and only then releases the EGL context back to us.
        //
        // If the swap is still in flight after the timeout (occluded /
        // minimised window — Wayland compositors stop sending frame
        // callbacks in that state), skip this redraw. Compose's
        // invalidation machinery will naturally re-arm via
        // [requestRedrawCoalesced] when there's actual work; binding the
        // context now would race the swap thread.
        // During active resize use a very short idle-wait timeout. The swap
        // thread is doing eglSwapBuffers (which on EGL/Wayland blocks for the
        // compositor's frame callback ~16ms). Waiting the full 100ms makes the
        // Non-blocking pacing: if the previous frame's swap is still in flight,
        // do NOT stall this thread — it is the Tao event-loop thread and also
        // dispatches all input. Record that a render is owed and return
        // immediately; the swap thread re-arms the redraw the instant it
        // finishes presenting, so the frame lands on the next tick without ever
        // freezing input. (Blocking here on the swap is what made a
        // subsurface-backed dialog feel unresponsive while its parent kept
        // rendering — the parent's swap latency was paid on the input thread.)
        val st = swapThread
        if (st != null && !st.beginRenderOrMarkOwed(inFrame)) {
            // The GPU is busy presenting. The scene's coroutines do not wait
            // for it: they run between frames (SceneMainDispatcher).
            skippedFrames++
            TaoWaylandFrameDiagnostics.noteSkipped()
            if (skippedFrameStartNanos == 0L) skippedFrameStartNanos = System.nanoTime()
            return
        }
        if (skippedFrameStartNanos != 0L) {
            val stalledMs = (System.nanoTime() - skippedFrameStartNanos) / 1_000_000
            if (stalledMs >= FRAME_STALL_TRACE_MILLIS) {
                linuxHostLogger.fine("frame stalled ${stalledMs}ms on the swap ($skippedFrames skipped)")
            }
            skippedFrameStartNanos = 0L
            skippedFrames = 0
        }

        val ctx = directContext ?: return
        val bundle = sceneBundle ?: return
        if (widthPx <= 0 || heightPx <= 0) return
        restReclaimer.onFrame()
        if (isWayland && attachedKind == 2 && !window.isPopup) ensureToplevelDrawHook()

        val now = System.nanoTime()

        // Drain queued main-thread work before the frame. The scene's frame
        // clock is ticked inside `bundle.render` (FrameRecomposer.performFrame),
        // so `withFrameNanos`-driven animations apply on the current frame
        // instead of lagging by one — same guarantee as before, now atomic with
        // the recompose → layout → draw the render call performs.
        flushingDispatcher.drain()

        // Coalesced size change goes to the native window *before* the context
        // is made current (#444). Mesa's `wl_egl_window` resize callback only
        // adopts the new size while no back buffer is acquired — and
        // `eglMakeCurrent` acquires one, at whatever size the window had. A
        // resize pushed after it lands in the buffer of the *next* frame: this
        // frame paints the previous size and, in a resize burst, the content
        // trails the window by one configure on every commit. Pushed here,
        // `eglMakeCurrent` acquires a buffer of the size this frame is for.
        applyPendingNativeResize()
        if (!bindContextForFrame()) return
        // An embedded NativeView's GPU compositor ran GL on this thread since
        // the last frame — drop Skia's cached GL state before any GPU work.
        if (foreignGlInterop) ctx.resetGLAll()
        rebuildSurfaceIfDue()
        purgeResizeScratchIfDue(ctx)
        updateResizeBurstSwapInterval()

        pinDrawableIfResized(ctx)
        val paintSize = resolvePaintSize()
        // Layout is the window's business; the render target is the buffer's.
        // Sizing the scene from the drawable instead is what made the content
        // lag the window through a resize — the regression that sent the
        // drawable-sized paint back behind a KDE-only check. Compose measures
        // for the size the window *is*, and a frame whose buffer is a step
        // behind simply leaves that step uncovered for one frame.
        val sceneSize = IntSize(widthPx, heightPx)
        if (bundle.scene.size != sceneSize) {
            bundle.scene.size = sceneSize
            lastSceneSizeUpdateNs = now
        }

        val surface = ensurePaintSurface(ctx, paintSize.width, paintSize.height) ?: return
        probeResizeFrame(paintSize)

        val frameDamage = drawFrame(ctx, bundle, surface, paintSize, inFrame, now)

        surface.flushAndSubmit(syncCpu = false)
        closeResizeProbeFrame()
        pixelProbeForTest?.let { probe ->
            pixelProbeForTest = null
            probe(readCenterPixel(surface, paintSize))
        }
        NativeTaoEglBridge.nativeReleaseCurrent(attachmentHandle)
        present(frameDamage, paintSize, inFrame)

        // Re-align the content subsurface with GTK's content area AFTER the
        // swap was requested, so the repositioning (which the native side
        // applies with an explicit parent commit) lands in the compositor in
        // the same frame as the newly-sized buffer — offset changes only ever
        // accompany a size change (maximize/restore/tile collapse the CSD
        // shadow margins).
        applyContentOffset()
        drainPopupRenderers()
    }

    /**
     * Hands the frame to the swap thread with its [frameDamage] — unless
     * nothing changed on screen (#755): an animation off screen or clipped
     * away, a recomposition that drew nothing new. Presenting that would only
     * wake the GPU and the compositor for an identical picture; the next frame
     * is paced by [idleFrameDeadlineNs] instead.
     */
    private fun present(
        frameDamage: IntRect?,
        paintSize: IntSize,
        inFrame: Boolean,
    ) {
        if (frameIdle) {
            idleFrameDeadlineNs = System.nanoTime() + presentPeriodNs
            idleSincePresent = true
            return
        }
        if (frameDamage == null) fullPresentPending = false
        damageHistory.push(frameDamage)
        swapThread?.requestSwap(frameDamage?.let { PartialRedraw.eglRects(it.orAPixel(), paintSize.height) })
        if (inFrame) awaitInFrameSwap()
    }

    /**
     * Clears, draws the scene and decorates the frame into [surface], partially
     * when it can (#755), and returns the frame's damage — what changed since
     * the previous present, `null` for everything.
     */
    @Suppress("LongParameterList")
    private fun drawFrame(
        ctx: DirectContext,
        bundle: TaoSceneBundle,
        surface: Surface,
        paintSize: IntSize,
        inFrame: Boolean,
        now: Long,
    ): IntRect? {
        // Partial redraw (#755): how old the back buffer is, -1 when this frame
        // repaints in full whatever changed. Queried before any drawing.
        val bufferAge = partialRedrawBufferAge(paintSize, inFrame)
        // Read once the scene has composed (in beforeDraw): the TitleBar sets
        // the clear colour and a dialog its scrim during composition.
        var frameKey = lastPartialFrameKey
        val retained = retainedBackBufferFor(ctx, paintSize)
        val canvas = retained?.canvas ?: surface.canvas
        var frameDamage: IntRect? = null
        var repaint: IntRect? = null
        var tintDamage: IntRect? = null
        var cleared = false
        frameIdle = false
        // Verifying, the scene is recorded once and that recording is drawn
        // both here and into the full reference — the same frame, by
        // construction. A second live draw would not be: layers invalidated
        // during the first one record their next content in the second.
        val verifyRecorder = if (PartialRedraw.verify) org.jetbrains.skia.PictureRecorder() else null
        val sceneCanvas =
            verifyRecorder?.beginRecording(
                org.jetbrains.skia.Rect
                    .makeWH(paintSize.width.toFloat(), paintSize.height.toFloat()),
            ) ?: canvas
        bundle.render(sceneCanvas, now) { _ ->
            // Asked on every frame that could be partial, now or soon: the
            // tracker compares each frame with the one before, so it must see
            // them all. Partial redraw off or unsupported, it is not walked.
            val damage =
                if (PartialRedraw.enabled && !partialSurfaceUnsupported) bundle.frameDamage(widthPx, heightPx) else null
            frameKey = partialRedrawFrameKey()
            frameDamage =
                if (bufferAge >= 0 && frameKey == lastPartialFrameKey && !fullPresentPending) damage else null
            repaint = damageHistory.repaintRegion(frameDamage, bufferAge)
            // Idle only when the history confirms the buffer needs nothing:
            // a new surface, an unknown age or a full frame before all repaint.
            frameIdle = !inFrame && repaint?.isIdle() == true
            if (PartialRedraw.debug) {
                logFullFrameReason(bundle, bufferAge, damage, frameKey)
                partialStats
                    .frame(
                        repaint,
                        widthPx * heightPx,
                        bundle.damageSources,
                        bufferAge,
                    )?.let { linuxHostLogger.info(it) }
            }
            tintDamage = frameDamage
            repaint = PartialRedraw.debugRepaint(repaint)
            frameDamage = PartialRedraw.debugRepaint(frameDamage)
            canvas.save()
            repaint?.let { canvas.clipRect(it.toSkiaRect()) }
            // Clear to the resolved title-bar background (pushed by `TitleBar` via
            // [LocalRequestedClearColor]) so any Compose region without an explicit
            // background matches the chrome color — aligned with the macOS / Windows
            // Tao hosts and the AWT backends, instead of showing the desktop through
            // a transparent clear. The rounded corners are carved back to
            // transparent by [applyFrameDecoration] below.
            canvas.clear(clearColorArgbState.value)
            cleared = true
        }
        if (!cleared) {
            // The frame failed before drawing: present it cleared, as before.
            canvas.save()
            canvas.clear(clearColorArgbState.value)
            frameDamage = null
        }
        val verifyPicture = verifyRecorder?.finishRecordingAsPicture()
        verifyRecorder?.close()
        verifyPicture?.let { canvas.drawPicture(it) }
        lastPartialFrameKey = frameKey
        // bundle.render runs composition effects: an embed's WebKit can do
        // GL right here (webkit_web_view_load_uri in update{}, realize on
        // mount) and leave ITS EGL context current on this thread. All the
        // GL Skia issues below — the whole frame's flush, including the new
        // tab's glyph-atlas uploads — would then land in the foreign
        // context: those atlas entries stay blank forever and text renders
        // with randomly missing glyphs (Mutter+NVIDIA, #NativeView). Re-bind
        // before any GPU work.
        if (foreignGlInterop) {
            NativeTaoEglBridge.nativeMakeCurrent(attachmentHandle)
            ctx.resetGLAll()
        }
        applyFrameDecoration(canvas, paintSize.width, paintSize.height)
        if (PartialRedraw.debugTint && !frameIdle) {
            PartialRedraw.drawDebugTint(canvas, tintDamage, paintSize.width, paintSize.height, partialDebugFrame++)
        }
        canvas.restore()
        retained?.let { blitRetainedBackBuffer(it, surface) }
        verifyPicture?.let {
            verifyPartialFrame(ctx, it, surface, repaint)
            it.close()
        }
        return frameDamage
    }

    /**
     * Age of the back buffer for a partial frame (#755), or -1 when this frame
     * repaints in full: partial redraw off or unsupported by the surface, a
     * frame rendered inside GTK's `draw` during a resize burst (#444), a buffer
     * not yet at the window's size, or a foreign GL context sharing the thread
     * (an embedded WebKit). Must run with the context current, before drawing.
     */
    private fun partialRedrawBufferAge(
        paintSize: IntSize,
        inFrame: Boolean,
    ): Int {
        if (damageHistoryHandle != attachmentHandle) {
            damageHistory.clear()
            damageHistoryHandle = attachmentHandle
            partialSurfaceUnsupported = false
            zeroAgeFrames = 0
        }
        val eligible =
            PartialRedraw.enabled &&
                !partialSurfaceUnsupported &&
                !inFrame &&
                !resizeBurstActive &&
                !foreignGlInterop &&
                paintSize.width == widthPx &&
                paintSize.height == heightPx
        if (!eligible) return -1
        val age = NativeTaoEglBridge.nativeBufferAge(attachmentHandle)
        if (age < 0) {
            partialSurfaceUnsupported = true
            return -1
        }
        if (!retainedBackBufferMode) {
            zeroAgeFrames = if (age == 0) zeroAgeFrames + 1 else 0
            if (zeroAgeFrames < RETAINED_AFTER_ZERO_AGE_FRAMES) return age
            zeroAgeFrames = 0
            // A driver that never knows its back buffer's age (NVIDIA on X11):
            // a preserved swap if the surface can, else keep our own copy —
            // see [retainedBackBuffer].
            damageHistory.clear()
            if (NativeTaoEglBridge.nativeTryPreserve(attachmentHandle)) return 0
            retainedBackBufferMode = true
        }
        // The retained buffer holds the last frame drawn, unless it is new.
        val retained = retainedBackBuffer
        return if (retained != null &&
            retained.width == paintSize.width &&
            retained.height == paintSize.height
        ) {
            1
        } else {
            0
        }
    }

    /**
     * The surface frames are drawn into in [retainedBackBufferMode], created
     * or resized to [paintSize]; null outside that mode.
     */
    private fun retainedBackBufferFor(
        ctx: DirectContext,
        paintSize: IntSize,
    ): Surface? {
        if (!retainedBackBufferMode) return null
        val existing = retainedBackBuffer
        if (existing != null &&
            existing.width == paintSize.width &&
            existing.height == paintSize.height
        ) {
            return existing
        }
        closeRetainedBackBuffer()
        val info =
            org.jetbrains.skia.ImageInfo(
                paintSize.width,
                paintSize.height,
                org.jetbrains.skia.ColorType.RGBA_8888,
                org.jetbrains.skia.ColorAlphaType.PREMUL,
                org.jetbrains.skia.ColorSpace.sRGB,
            )
        return Surface
            .makeRenderTarget(
                ctx,
                false,
                info,
                0,
                org.jetbrains.skia.SurfaceOrigin.BOTTOM_LEFT,
                lcdSurfaceProps(fullyTransparent),
            ).also { retainedBackBuffer = it }
    }

    private fun closeRetainedBackBuffer() {
        retainedBackBuffer?.close()
        retainedBackBuffer = null
    }

    /** Copies the whole [retained] frame into the back buffer it is presented from. */
    private fun blitRetainedBackBuffer(
        retained: Surface,
        target: Surface,
    ) {
        org.jetbrains.skia.Paint().use { paint ->
            paint.blendMode = org.jetbrains.skia.BlendMode.SRC
            retained.draw(target.canvas, 0, 0, paint)
        }
    }

    /**
     * Everything outside the scene that shapes a frame's pixels: size, clear
     * colour, the rounded-corner carve and the popup scrims painted over the
     * content (uniform, so a partial frame re-dims exactly what it repaints).
     * A frame whose key differs from the previous one repaints in full.
     */
    private fun partialRedrawFrameKey(): Long {
        val roundCorners = cornerRadiusPx > 0 && !window.isMaximized && !window.isFullscreen && !window.isTiled
        val radius = if (roundCorners) (cornerRadiusPx * scale).roundToInt().coerceAtLeast(1) else 0
        var key = widthPx.toLong() shl 32 or (heightPx.toLong() and 0xFFFFFFFFL)
        key = key * 31 + clearColorArgbState.value
        key = key * 31 + radius
        key = key * 31 + popupScrims.all().hashCode()
        return key
    }

    /**
     * The previous frame changed nothing on screen and presented nothing
     * (#755), so no swap paces this one: holds it to the display's rhythm,
     * re-arming the redraw for when it is due. Returns true when held.
     */
    private fun heldByIdleFramePacing(): Boolean {
        if (idleFrameDeadlineNs != 0L) {
            val wait = idleFrameDeadlineNs - System.nanoTime()
            if (wait > 0L) {
                // One wake-up per hold. Cleared below, on this thread, once the
                // deadline has passed — never from the scheduler's thread.
                if (!idleWakeScheduled) {
                    idleWakeScheduled = true
                    DelayScheduler.schedule({ requestRedrawCoalesced() }, wait, TimeUnit.NANOSECONDS)
                }
                return true
            }
        }
        idleFrameDeadlineNs = 0L
        idleWakeScheduled = false
        return false
    }

    /**
     * Swap thread, after a present: back-to-back presents are one display
     * frame apart, which is what an idle frame waits (#755).
     */
    private fun notePresented() {
        val now = System.nanoTime()
        val interval = now - lastSwapDoneNs
        lastSwapDoneNs = now
        // An idle frame in between makes the interval several periods long:
        // averaging it would stretch every later idle hold (30 fps content on
        // a 60 Hz panel drifting the period towards 33 ms).
        val consecutive = !idleSincePresent
        idleSincePresent = false
        if (consecutive && interval in MIN_PRESENT_PERIOD_NS..presentPeriodNs * 3 / 2) {
            presentPeriodNs = (presentPeriodNs * (PERIOD_SMOOTHING - 1) + interval) / PERIOD_SMOOTHING
        }
    }

    /** `-Dnucleus.tao.partialRedraw.debug=true`: logs why frames repaint in full, when that changes. */
    private fun logFullFrameReason(
        bundle: TaoSceneBundle,
        bufferAge: Int,
        damage: IntRect?,
        frameKey: Long,
    ) {
        val reason =
            when {
                !PartialRedraw.enabled -> "partial redraw disabled"
                bufferAge < 0 -> "no partial frame on this surface now (unsupported, resizing or foreign GL)"
                damage == null -> bundle.fullFrameReason
                frameKey != lastPartialFrameKey -> "size, clear colour, corners or scrims changed"
                else -> null
            }
        if (reason != lastFullFrameReason) {
            lastFullFrameReason = reason
            linuxHostLogger.info("Partial redraw: ${reason?.let { "full frames — $it" } ?: "partial frames"}")
        }
    }

    /**
     * `-Dnucleus.tao.partialRedraw.verify=true`: draws the frame's recording
     * again, in full, into an offscreen surface and compares it with the
     * partial frame pixel for pixel — the partial frame is the previous buffer
     * contents plus [repaint], so any damage the tracker missed shows up as a
     * difference.
     */
    private fun verifyPartialFrame(
        ctx: DirectContext,
        scene: org.jetbrains.skia.Picture,
        surface: Surface,
        repaint: IntRect?,
    ) {
        val width = surface.width
        val height = surface.height
        val info =
            org.jetbrains.skia.ImageInfo
                .makeN32Premul(width, height)
        val reference = Surface.makeRenderTarget(ctx, false, info) ?: return
        try {
            reference.canvas.clear(clearColorArgbState.value)
            reference.canvas.drawPicture(scene)
            applyFrameDecoration(reference.canvas, width, height)
            val partialPixels =
                org.jetbrains.skia
                    .Bitmap()
                    .apply { allocPixels(info) }
            val fullPixels =
                org.jetbrains.skia
                    .Bitmap()
                    .apply { allocPixels(info) }
            if (!surface.readPixels(partialPixels, 0, 0) || !reference.readPixels(fullPixels, 0, 0)) return
            PartialRedrawVerifier.compare(partialPixels, fullPixels, repaint)
            partialPixels.close()
            fullPixels.close()
        } finally {
            reference.close()
        }
    }

    /**
     * Records this frame's paint size against the size of the buffer it will
     * actually land in (#444). Inert unless a test armed
     * [TaoWaylandFrameDiagnostics].
     */
    private fun probeResizeFrame(paintSize: IntSize) {
        TaoWaylandFrameDiagnostics.record {
            val queried = NativeTaoEglBridge.nativeQueryDrawableSize(attachmentHandle)
            val attached = NativeTaoEglBridge.nativeAttachedSize(attachmentHandle)
            TaoWaylandFrameDiagnostics.Frame(
                nanos = System.nanoTime(),
                windowPx = IntSize(widthPx, heightPx),
                paintPx = paintSize,
                attachedPx = IntSize((attached ushr 32).toInt(), (attached and 0xFFFFFFFFL).toInt()),
                queriedPx = IntSize((queried ushr 32).toInt(), (queried and 0xFFFFFFFFL).toInt()),
                queriedAfterPx = IntSize.Zero,
                requestedPx =
                    IntSize(
                        NativeTaoEglBridge.nativeWidth(attachmentHandle),
                        NativeTaoEglBridge.nativeHeight(attachmentHandle),
                    ),
            )
        }
    }

    /**
     * Second half of [probeResizeFrame]: samples the drawable again once the
     * frame's GL work has been submitted, so a buffer reallocation that landed
     * mid-frame is visible rather than inferred.
     */
    private fun closeResizeProbeFrame() {
        if (!TaoWaylandFrameDiagnostics.isRecording) return
        val queried = NativeTaoEglBridge.nativeQueryDrawableSize(attachmentHandle)
        val after = IntSize((queried ushr 32).toInt(), (queried and 0xFFFFFFFFL).toInt())
        TaoWaylandFrameDiagnostics.completeLast { it.copy(queriedAfterPx = after) }
    }

    /**
     * Makes the pending `wl_egl_window_resize` land in the buffer now, so the
     * query behind [resolvePaintSize] describes the buffer this frame will
     * actually be drawn into rather than whatever the driver has not got round
     * to yet. Only on the frames that pushed a resize: it costs a Skia GL state
     * reset, because the touch changes the binding behind Skia's back.
     */
    private fun pinDrawableIfResized(ctx: DirectContext) {
        if (!pushedNativeResize) return
        pushedNativeResize = false
        if (!isWayland) return
        NativeTaoEglBridge.nativeTouchDrawable(attachmentHandle)
        ctx.resetGLAll()
    }

    /**
     * The size the frame must be painted at: the size of the buffer it will
     * actually land in (#444).
     *
     * On Wayland `wl_egl_window_resize` only records a *pending* size — the
     * buffer behind the default framebuffer is reallocated inside the next
     * `eglSwapBuffers`. Skia's render target wraps that framebuffer
     * (`fbId = 0`), so building it from the size we just *requested* overstates
     * it for one frame, and under [SurfaceOrigin.BOTTOM_LEFT] the whole frame
     * lands that many rows off the top of the real drawable: a band of clear
     * colour along the top edge, on roughly a third of the frames of a drag.
     *
     * So ask the driver instead of predicting it. Earlier attempts predicted:
     * first "the buffer follows the request" (the flash), then "the buffer is
     * one present behind" (KWin-only, because that guess was wrong elsewhere —
     * it fixed Fedora Mutter and regressed Ubuntu GNOME). `eglQuerySurface` is
     * neither guess but the answer, so there is no desktop environment in this
     * decision any more.
     *
     * The answer is only authoritative if the driver cannot act on the pending
     * resize *after* giving it. Mesa cannot — it defers the reallocation to
     * `eglSwapBuffers` — but the NVIDIA proprietary driver reallocates when the
     * back buffer is first used for rendering, which unaided is in the middle
     * of the frame, after this render target was built. So the caller pins that
     * moment first (`nativeTouchDrawable`) rather than relying on either
     * driver's timing; see the call site in the render pass.
     *
     * The window's own size still drives *layout* — only the render target
     * follows the buffer. A frame painted while the buffer is a step behind is
     * therefore anchored correctly and merely leaves the last strip of a
     * growing window uncovered until the catch-up frame, instead of displacing
     * everything by the size of the step.
     */
    private fun resolvePaintSize(): IntSize {
        if (isWayland) {
            val packed = NativeTaoEglBridge.nativeQueryDrawableSize(attachmentHandle)
            val drawableW = (packed ushr 32).toInt()
            val drawableH = (packed and 0xFFFFFFFFL).toInt()
            if (drawableW > 0 && drawableH > 0) return IntSize(drawableW, drawableH)
        }
        return IntSize(widthPx, heightPx)
    }

    /**
     * Rebuilds the Skia RT/surface when the paint size changed. Returns null if
     * surface creation fails (EGL context already released by this call).
     */
    private fun ensurePaintSurface(
        ctx: DirectContext,
        paintW: Int,
        paintH: Int,
    ): Surface? {
        val existing = cachedSurface
        if (existing != null && existing.width == paintW && existing.height == paintH) {
            return existing
        }
        cachedSurface?.close()
        closeRetainedBackBuffer()
        cachedSurface = null
        cachedRt?.close()
        cachedRt = null
        val rt =
            BackendRenderTarget.makeGL(
                width = paintW,
                height = paintH,
                sampleCnt = 0,
                stencilBits = 8,
                fbId = 0,
                fbFormat = FramebufferFormat.GR_GL_RGBA8,
            )
        val surface = makeTaoGlSurface(ctx, rt, fullyTransparent)
        if (surface == null) {
            rt.close()
            NativeTaoEglBridge.nativeReleaseCurrent(attachmentHandle)
            return null
        }
        cachedRt = rt
        cachedSurface = surface
        return surface
    }

    /**
     * Drain popup-layer renderers after the host context was released.
     * Each layer binds its own private EGL context on this thread (the
     * swap thread holds the *host* context on its own thread — EGL allows
     * one current context per thread), paints, presents with swap
     * interval 0 (non-blocking) and releases. Snapshot: rendering one
     * layer can recompose and close a sibling.
     */
    private fun drainPopupRenderers() {
        if (popupRenderers.isEmpty()) return
        val snapshot = popupRenderers.values.toList()
        for (render in snapshot) render()
    }

    /**
     * Post-render frame decoration: carves the rounded corners out of the
     * fully-rendered surface. Clears everything outside the rounded frame to
     * transparent so the compositor blends the content behind those corner
     * pixels — dropped for maximized, fullscreen and tiled windows, which sit
     * flush against a screen edge and square off.
     */
    private fun applyFrameDecoration(
        canvas: Canvas,
        surfaceW: Int = widthPx,
        surfaceH: Int = heightPx,
    ) {
        val isMaximized = window.isMaximized
        val isFullscreen = window.isFullscreen
        val isTiled = window.isTiled
        // Drop the rounding when tiled/snapped (Aero Snap): a half/quarter
        // screen window sits flush against the screen edge, so rounded corners
        // there look wrong — native CSD windows square off when tiled too.
        val roundCorners = cornerRadiusPx > 0 && !isMaximized && !isFullscreen && !isTiled
        if (roundCorners) {
            // Coordinates are physical pixels and the canvas has no scale
            // transform, so scale the logical radius up to physical to keep the
            // corner curvature constant across DPI.
            val radiusPhysical = (cornerRadiusPx * scale).roundToInt().coerceAtLeast(1)
            carveOutsideFrame(
                canvas,
                left = 0,
                top = 0,
                right = surfaceW,
                bottom = surfaceH,
                surfaceW = surfaceW,
                surfaceH = surfaceH,
                radius = radiusPhysical,
            )
        }
    }

    /**
     * Alpha-blended clip of everything outside the visible rounded frame.
     * Paints the cut-outs with `BlendMode.CLEAR` (destination alpha → 0) so
     * the compositor blends the content behind those pixels — works
     * uniformly on X11 and Wayland (no XShape needed).
     *
     * The frame equals the surface, so this clears exactly the four corner
     * pieces.
     *
     * The path is `surface_rect XOR rounded_frame_rect` via `EVEN_ODD` fill;
     * AA at the rounded edge stays in the destination, only the strictly
     * outside pixels are zeroed. All coordinates are physical pixels.
     */
    @Suppress("LongParameterList")
    private fun carveOutsideFrame(
        canvas: Canvas,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
        surfaceW: Int,
        surfaceH: Int,
        radius: Int,
    ) {
        if (right <= left || bottom <= top) return
        PathBuilder(PathFillMode.EVEN_ODD)
            .addRect(Rect.makeXYWH(0f, 0f, surfaceW.toFloat(), surfaceH.toFloat()))
            .addRRect(
                RRect.makeLTRB(
                    left.toFloat(),
                    top.toFloat(),
                    right.toFloat(),
                    bottom.toFloat(),
                    radius.toFloat(),
                ),
            ).detach()
            .use { frame ->
                Paint().use { paint ->
                    paint.blendMode = BlendMode.CLEAR
                    paint.isAntiAlias = true
                    canvas.drawPath(frame, paint)
                }
            }
    }

    fun onPointerMove(
        aFixed: Int,
        bFixed: Int,
    ) {
        val xPx = aFixed / 1024f
        val yPx = bFixed / 1024f
        lastPointerX = xPx
        lastPointerY = yPx
        if (forwardedNativeButtons.isNotEmpty()) healStaleNativePresses()
        if (marginPressedButtons.isNotEmpty()) releaseOrphanedMarginPresses()
        // Real pointer motion resuming means the compositor released any
        // resize/move grab — that's our grab-ended signal (the compositor
        // withholds motion for the whole grab), so drop the focus mask here
        // rather than on focus-in, which can toggle mid-grab. See
        // [onFocusChanged].
        endCompositorGrab()
        currentKeyboardModifiers = taoKeyboardModifiers(window.modifierState)
        windowInfo.keyboardModifiers = currentKeyboardModifiers

        // JBR-style peer hook: hit-test the resize edge band BEFORE forwarding
        // the move to Compose. When the pointer is inside the band we set the
        // resize cursor and swallow the event so Compose's own cursor /
        // `PointerIcon` plumbing can't overwrite it on the next motion.
        //
        // Skip entirely while a button is held: during a drag the platform
        // grab delivers positions outside the window, which the band test
        // would otherwise classify as "on the edge" and swallow — freezing
        // any Compose gesture (e.g. a cross-window tab drag) the moment the
        // pointer crosses the window border.
        val direction = if (pressedButtons.isEmpty()) currentResizeDirection(xPx, yPx) else null
        if (resizeDecoration.onMove(direction)) return

        if (!pointerDeadband.shouldDispatchMove(xPx, yPx, scale)) return
        interruptRotation()
        scene?.sendPointerEvent(
            eventType = PointerEventType.Move,
            position = Offset(pointerDeadband.x, pointerDeadband.y),
            type = window.pointerType,
            keyboardModifiers = currentKeyboardModifiers,
        )
    }

    /**
     * Called when a native compositor-driven window move begins (title-bar
     * drag → [dev.nucleusframework.window.tao.TaoWindow.dragWindow]). The
     * compositor takes a pointer grab and swallows the button release, so
     * Compose never sees it: its gesture detectors stay stuck "pressed" and the
     * window ignores hover/clicks until a fresh click completes the sequence.
     * Reset the scene's pointer state to recover — same mechanism the touch
     * CANCEL path uses. Deferred onto the main dispatcher because this fires
     * reentrantly from inside the very Move dispatch that started the drag.
     */
    fun onNativeWindowDragStarted() {
        // The move grab also steals the focus notify — keep the active
        // chrome for the whole drag (see [compositorDragActive]).
        compositorDragActive = true
        // The compositor's interactive-move grab swallows the button release, so
        // neither the Compose scene nor the title-bar drag gesture ever see it:
        // the pointer stays "pressed" and the window ignores hover/clicks until a
        // fresh click. Synthesize the missing LEFT release to complete the
        // press/release pair (a Cancel isn't enough — the title-bar gesture only
        // resets its flags on a real Release). Deferred onto the main dispatcher
        // because this fires reentrantly from inside the Move dispatch that
        // started the drag.
        flushingDispatcher.enqueue(
            Runnable {
                onPointerButton(dev.nucleusframework.window.tao.TaoMouseButton.LEFT, pressed = false)
            },
        )
    }

    fun onPointerExited() {
        // ⚠️ Don't dispatch PointerEventType.Exit here on Linux.
        //
        // tao's GTK backend turns every `leave-notify` GDK event into a
        // CursorLeft event — including the "virtual" leaves GTK fires every
        // time the pointer crosses an internal sub-widget boundary, even
        // though the pointer is still over the same logical window. Forwarding
        // those as Exit invalidates Compose's hover state, so Compose
        // re-Enters on the next Move and we get oscillating PointerIcon
        // updates whose visible effect is "the I-beam only flashes for one
        // pixel as you cross widget seams".
        //
        // Compose's hit-test on Move is enough to track hover state cleanly;
        // when the pointer truly leaves the OS window, no further Move events
        // are sent and the hover modifier naturally stays inactive.
    }

    fun onPointerButton(
        buttonCode: Int,
        pressed: Boolean,
    ) {
        // JBR-style peer hook: a LMB press inside the resize band starts the
        // native resize drag and is NOT forwarded to Compose. Matches
        // `WLDecoratedPeer.postMouseEvent` calling
        // `FrameDecoration.processMouseEvent` first.
        //
        // Checked BEFORE the pressedButtons bookkeeping: the compositor's
        // resize grab swallows the matching button release, so recording this
        // press would leave the button stuck in the set — and the hover
        // hit-test only runs while no button is held, so the resize cursor
        // would never show again after the first edge drag.
        if (pressed && buttonCode == dev.nucleusframework.window.tao.TaoMouseButton.LEFT) {
            val direction = currentResizeDirection(lastPointerX, lastPointerY)
            if (resizeDecoration.onLeftPress(direction)) {
                compositorDragActive = true
                return
            }
        }
        // Any other real press means no compositor grab is in flight.
        if (pressed) {
            endCompositorGrab()
            nativePointerDispatchedThisEvent = false
            // A button an embed swallowed the release of must not still be
            // "down" when this press is hit-tested — see [forwardedNativeButtons].
            for (stale in forwardedNativeButtons.toList()) {
                if (stale != buttonCode && stale in pressedButtons) onPointerButton(stale, pressed = false)
            }
            if (marginPressedButtons.isNotEmpty()) releaseOrphanedMarginPresses()
        } else {
            forwardedNativeButtons.remove(buttonCode)
            marginPressedButtons.remove(mapButton(buttonCode))
        }
        if (pressed) pressedButtons.add(buttonCode) else pressedButtons.remove(buttonCode)
        if (mapButton(buttonCode) == PointerButton.Primary) {
            dragCursor.onPrimaryButton(pressed)
            onScreenKeyboard.onPointerActivity()
        }
        interruptRotation()

        // A press reaching the parent scene is outside every popup layer — the
        // Linux stand-in for macOS's NSEvent monitor / Windows' WH_MOUSE_LL hook.
        if (pressed) dismissPopupsBeforePress(mapButton(buttonCode))

        currentKeyboardModifiers = taoKeyboardModifiers(window.modifierState)
        windowInfo.keyboardModifiers = currentKeyboardModifiers
        scene?.sendPointerEvent(
            eventType = if (pressed) PointerEventType.Press else PointerEventType.Release,
            position = Offset(pointerDeadband.x, pointerDeadband.y),
            type = window.pointerType,
            keyboardModifiers = currentKeyboardModifiers,
            button = mapButton(buttonCode),
        )
        if (pressed && !nativePointerDispatchedThisEvent && attachedNativeViews.isNotEmpty()) {
            // Compose kept the press, so the keyboard is Compose's: an embed
            // the user clicked into earlier would otherwise keep GTK focus
            // and every keystroke, while Compose shows a focused text field.
            // The macOS host does the same with `makeFirstResponder`.
            val gtkWindow = NativeTaoBridge.nativeLinuxGtkWindow(window.handle)
            if (gtkWindow != 0L && NativeTaoLinuxWidgetBridge.isLoaded) {
                NativeTaoLinuxWidgetBridge.nativeClaimKeyboardForCompose(gtkWindow)
            }
        }
    }

    /**
     * Releases every [forwardedNativeButtons] entry GDK reports as up. Only
     * called while there is one, so a window without embeds never pays the
     * device query.
     */
    private fun healStaleNativePresses() {
        if (!NativeTaoLinuxWidgetBridge.isLoaded) return
        val gtkWindow = NativeTaoBridge.nativeLinuxGtkWindow(window.handle)
        if (gtkWindow == 0L) return
        val mask = NativeTaoLinuxWidgetBridge.nativeQueryPointerButtons(gtkWindow)
        if (mask < 0) return
        for (button in forwardedNativeButtons.toList()) {
            val bit =
                when (button) {
                    dev.nucleusframework.window.tao.TaoMouseButton.LEFT -> GDK_BUTTON1_MASK
                    dev.nucleusframework.window.tao.TaoMouseButton.MIDDLE -> GDK_BUTTON2_MASK
                    dev.nucleusframework.window.tao.TaoMouseButton.RIGHT -> GDK_BUTTON3_MASK
                    else -> 0
                }
            if (mask and bit == 0) {
                forwardedNativeButtons.remove(button)
                if (button in pressedButtons) onPointerButton(button, pressed = false)
            }
        }
    }

    /**
     * Completes every [marginPressedButtons] entry with the release its popup
     * surface took with it, at the point the press landed, so a click stays a
     * click.
     */
    private fun releaseOrphanedMarginPresses() {
        for (button in marginPressedButtons.toList()) {
            marginPressedButtons.remove(button)
            if (button == PointerButton.Primary) dragCursor.onPrimaryButton(false)
            scene?.sendPointerEvent(
                eventType = PointerEventType.Release,
                position = lastMarginPosition,
                type = PointerType.Mouse,
                keyboardModifiers = currentKeyboardModifiers,
                button = button,
            )
        }
    }

    /**
     * Runs the popup dismissal a press outside every layer implies, and lets
     * the scene apply it before that press is dispatched.
     *
     * The listeners close whatever popup was open by writing Compose state, and
     * the press is about to be dispatched in the same turn — so a node that is
     * *disabled while the popup is open* would still be disabled when the press
     * arrives, and the press would do nothing. Compose's own
     * `contextMenuOpenDetector` is exactly that node, which is why a second
     * right click used to close the context menu instead of moving it to the
     * new spot, the way every OS menu does. One extra composition per outside
     * press, and only while a popup is open.
     */
    private fun dismissPopupsBeforePress(button: PointerButton?) {
        if (outsidePressListeners.isEmpty()) return
        for (cb in outsidePressListeners.values.toList()) cb(button)
        Snapshot.sendApplyNotifications()
        sceneBundle?.composeAndLayoutNow()
    }

    /**
     * Hit-test the resize band at the given **physical**-pixel pointer
     * position. Returns `null` (no resize) when the window is non-resizable,
     * maximized, or fullscreen — same gating as JBR's
     * `peer.isInteractivelyResizable()`.
     *
     * [onPointerMove] ships physical pixels (`aFixed / 1024`), but
     * [ResizeFrameDecoration.hitTest] works in logical pixels (its `edge` band
     * is 5 logical px). So we divide BOTH the pointer and the frame size by
     * [scale] — comparing physical coords against a logical frame would treat
     * the entire right/bottom half of a HiDPI window as the resize edge and
     * swallow every event there (input dead outside the top-left quadrant).
     */
    private fun currentResizeDirection(
        xPx: Float,
        yPx: Float,
        forTouch: Boolean = false,
    ): ResizeFrameDecoration.Direction? {
        // System decorations (#841): the window manager or GTK resizes from
        // its own frame; the content has no resize band.
        if (window.hasSystemDecorations) return null
        if (!window.isResizable) return null
        if (window.isFullscreen) return null
        if (window.isMaximized) return null
        val s = if (scale > 0f) scale else 1f
        var xl = xPx / s
        var yl = yPx / s
        val wl = (widthPx / s).toInt()
        val hl = (heightPx / s).toInt()
        // With the native CSD frame, GTK's shadow ring around the content is
        // part of the window: a pointer inside the ring resolves to the
        // nearest content edge so this band is the single resize authority
        // over the whole frame — ring included — with no dead zone between
        // the GTK margins and the Compose edge band.
        val outside = xl < 0f || yl < 0f || xl >= wl || yl >= hl
        if (isCsdActive && outside) {
            val inRing =
                xl >= -CSD_RING_MAX_LOGICAL &&
                    yl >= -CSD_RING_MAX_LOGICAL &&
                    xl <= wl + CSD_RING_MAX_LOGICAL &&
                    yl <= hl + CSD_RING_MAX_LOGICAL
            if (!inRing) return null
            xl = xl.coerceIn(0f, (wl - 1).toFloat())
            yl = yl.coerceIn(0f, (hl - 1).toFloat())
        }
        return resizeDecoration.hitTest(xl, yl, wl, hl, forTouch)
    }

    fun onPointerScroll(event: TaoPointerScrollEvent) {
        currentKeyboardModifiers = taoKeyboardModifiers(window.modifierState)
        windowInfo.keyboardModifiers = currentKeyboardModifiers
        // A rotation owns the fingers: a mouse-only Scroll would release its contacts.
        if (rotateActive) return

        // Ctrl+wheel → Scale gesture, never a scroll. On Windows the native
        // layer routes WM_MOUSEWHEEL+Ctrl to the magnify hook; GTK delivers it here as a
        // plain scroll, so we do the same routing in Kotlin. Keeps Ctrl+wheel = zoom (not
        // zoom-and-scroll) and matches the Windows backend — the AWT backend has no
        // pinch-zoom to mirror. Real (non-Ctrl) scroll falls through to the list.
        if ((window.modifierState and TaoModifierMask.CONTROL) != 0) {
            val delta = if (abs(event.dyAwt) >= abs(event.dxAwt)) event.dyAwt else event.dxAwt
            onCtrlWheelZoom(delta)
            return
        }

        scene?.dispatchAwtShapedScroll(
            x = pointerDeadband.x,
            y = pointerDeadband.y,
            event = event,
            keyboardModifiers = currentKeyboardModifiers,
        )
    }

    /**
     * Feeds one Ctrl+wheel tick into the shared scale-gesture session, so the
     * app's pinch-zoom handler receives it exactly like a trackpad pinch. The
     * gesture is opened on the first tick, moved on each tick, and released by
     * an idle timer once ticks stop ([scheduleWheelZoomEnd]).
     */
    private fun onCtrlWheelZoom(deltaAwt: Float) {
        if (scene == null) return
        // AWT sign: wheel-up (zoom in) is a negative rotation, so negate to get a
        // positive magnify value that grows the scale factor.
        val step = TaoWheelPinchZoom.stepFromWheelDelta(-deltaAwt)
        gestureCenterX = lastPointerX
        gestureCenterY = lastPointerY
        scaleSession.change(step)
        scheduleWheelZoomEnd()
    }

    /** Re-arms the idle timer that releases the wheel-driven scale gesture. */
    private fun scheduleWheelZoomEnd() {
        wheelZoomEndJob?.cancel()
        wheelZoomEndJob =
            gestureScope.launch {
                delay(WHEEL_ZOOM_IDLE_END_MS)
                wheelZoomEndJob = null
                scaleSession.end()
            }
    }

    fun onKeyEvent(
        type: Int,
        vkCode: Int,
        keyLocation: Int,
        modifiers: Int,
        codePoint: Int,
        isRepeat: Boolean = false,
    ): Boolean {
        val sc = scene ?: return false
        currentKeyboardModifiers = taoKeyboardModifiers(modifiers)
        windowInfo.keyboardModifiers = currentKeyboardModifiers
        val isCtrl = (modifiers and TaoModifierMask.CONTROL) != 0
        val isMeta = (modifiers and TaoModifierMask.META) != 0
        val isAlt = (modifiers and TaoModifierMask.ALT) != 0
        val isShift = (modifiers and TaoModifierMask.SHIFT) != 0
        val composeEvent =
            when (type) {
                TaoEventCode.KEY_DOWN, TaoEventCode.KEY_UP ->
                    taoKeyEvent(
                        keyDown = type == TaoEventCode.KEY_DOWN,
                        vkCode = vkCode,
                        keyLocation = keyLocation,
                        isShift = isShift,
                        isCtrl = isCtrl,
                        isAlt = isAlt,
                        isMeta = isMeta,
                        codePoint = codePoint,
                        isRepeat = isRepeat,
                    )
                TaoEventCode.KEY_TYPED ->
                    taoTypedKeyEvent(codePoint, keyLocation, isShift, isCtrl, isAlt, isMeta)
                else -> return false
            }
        if (previewKeyHandler?.invoke(composeEvent) == true) return true
        // Popup layers get a chance to consume the event before the main
        // scene — popup windows never own keyboard focus on Linux, so the
        // parent forwards. Mirrors the macOS popupKeyHandlers chain.
        if (popupKeyHandlers.isNotEmpty()) {
            for (handler in popupKeyHandlers.values.toList()) {
                if (handler(composeEvent)) return true
            }
        }
        return sc.sendKeyEvent(composeEvent) ||
            keyHandler?.invoke(composeEvent) == true ||
            architectureComponents.onUnhandledKeyEvent(composeEvent)
    }

    /** Native popup layers handed out by [nativePopupLayerFactory] and not yet closed — swept by [detach]. */
    @OptIn(androidx.compose.ui.InternalComposeUiApi::class)
    private val liveNativePopupLayers = linkedSetOf<androidx.compose.ui.scene.ComposeSceneLayer>()

    /**
     * Builds this window's native popup layers ([TaoPopupSceneLayerLinux]).
     * The factory behind [nativePopupLayers], and the one `NativePopupLayers { }`
     * hands to a subtree that wants native surfaces while the window's own
     * popups stay in-scene. [popupHost] is resolved per layer, as it always
     * was: a Wayland hide/show rebuilds the EGL pair and the host reads the
     * live one.
     */

    fun nativePopupLayerFactory(): TaoPopupLayerFactory =
        { density, layoutDirection, focusable, consumeOutside ->
            TaoPopupSceneLayerLinux(
                host = popupHost(),
                initialDensity = density,
                initialLayoutDirection = layoutDirection,
                initialFocusable = focusable,
                initialConsumePointerInputOutside = consumeOutside,
            ).also { liveNativePopupLayers += it }
        }

    /**
     * Plumbing handed to [TaoPopupSceneLayerLinux] instances by
     * [nativePopupLayerFactory]. Mirrors the Windows
     * [TaoComposeSceneHostWindows.popupHost] contract, adapted to the Linux
     * backend: layers are Tao popup windows keyed on [parentWindow], and each
     * owns a private EGL context so there is no shared DirectContext.
     */
    private fun popupHost(): TaoPopupHostLinux {
        val outer = this
        return object : TaoPopupHostLinux {
            override val parentWindow: TaoWindow get() = outer.window
            override val scale: Float get() = outer.scale
            override val exceptionHandler: WindowExceptionHandler?
                get() = outer.exceptionHandler
            override val parentWindowSize: IntSize get() = IntSize(outer.widthPx, outer.heightPx)
            override val parentWindowInfo: androidx.compose.ui.platform.WindowInfo get() = outer.windowInfo
            override val workAreaSize: IntSize get() =
                NativeTaoBridge
                    .nativeLinuxPrimaryMonitorWorkArea(outer.window.handle)
                    ?.takeIf { it.size >= 4 && it[2] > 0 && it[3] > 0 }
                    ?.let { IntSize(it[2].toInt(), it[3].toInt()) }
                    ?: parentWindowSize

            // Wayland popups are subsurfaces positioned relative to the
            // parent surface — no global origin exists (or is needed).
            override val parentScreenOriginPx: IntOffset get() =
                if (outer.attachedKind != 1) {
                    IntOffset.Zero
                } else {
                    NativeTaoBridge
                        .nativeLinuxGetWindowRect(outer.window.handle)
                        ?.takeIf { it.size >= 2 }
                        ?.let { IntOffset(it[0].toInt(), it[1].toInt()) }
                        ?: IntOffset.Zero
                }

            // #569: clamp popups into the real display's work area instead of
            // the work-area-sized virtual screen Compose positions against.
            // Null on Wayland for the same reason parentScreenOriginPx is zero
            // there — a subsurface has no global position to clamp.
            override val popupScreenGeometry: PopupScreenGeometry? get() {
                if (!outer.isX11) return null
                val origin = parentScreenOriginPx
                // `reported`, not `all` — see the macOS resolver: a synthesized
                // monitor is a guess, and a clamp is only safe on a real one.
                val areas = TaoMonitors.reported(outer.window).map { it.workAreaPx }
                if (areas.isEmpty()) return null
                return PopupScreenGeometry(parentContentOriginPx = origin, workAreasPx = areas)
            }

            /**
             * Nested-scene origin only. The hidden-titlebar CSD content origin
             * used to live here, but [TaoWindow.setOuterPosition] now applies it
             * for every Linux popup overlay (`popupOf`) — including in-scene
             * layers and app-level drag ghosts — so callers can stay in parent
             * **content** coordinates. Adding it again would double-offset.
             */
            override val coordinateOffset: IntOffset get() = IntOffset.Zero

            override val sceneCoroutineContext: CoroutineContext
                get() = outer.coroutineContext + outer.flushingDispatcher

            override val popupScrims: PopupScrimRegistry get() = outer.popupScrims

            override fun requestRedraw() = outer.requestRedrawCoalesced()

            override fun registerRenderer(
                token: Any,
                render: () -> Unit,
            ) {
                outer.popupRenderers[token] = render
            }

            override fun unregisterRenderer(token: Any) {
                outer.popupRenderers.remove(token)
            }

            @OptIn(androidx.compose.ui.InternalComposeUiApi::class)
            override fun onLayerClosed(layer: androidx.compose.ui.scene.ComposeSceneLayer) {
                outer.liveNativePopupLayers.remove(layer)
            }

            override fun registerKeyHandler(
                token: Any,
                handler: (KeyEvent) -> Boolean,
            ) {
                outer.popupKeyHandlers[token] = handler
            }

            override fun unregisterKeyHandler(token: Any) {
                outer.popupKeyHandlers.remove(token)
            }

            override fun registerOwnerMoveListener(
                token: Any,
                onMoved: () -> Unit,
            ) {
                outer.ownerMoveListeners[token] = onMoved
            }

            override fun unregisterOwnerMoveListener(token: Any) {
                outer.ownerMoveListeners.remove(token)
            }

            override fun registerOutsidePressListener(
                token: Any,
                onPress: (androidx.compose.ui.input.pointer.PointerButton?) -> Unit,
            ) {
                outer.outsidePressListeners[token] = onPress
            }

            override fun unregisterOutsidePressListener(token: Any) {
                outer.outsidePressListeners.remove(token)
            }

            override fun forwardMarginPointer(
                eventType: PointerEventType,
                positionPx: Offset,
                button: PointerButton?,
            ) {
                if (eventType == PointerEventType.Press) outer.dismissPopupsBeforePress(button)
                outer.lastMarginPosition = positionPx
                if (button != null) {
                    when (eventType) {
                        PointerEventType.Press -> outer.marginPressedButtons += button
                        PointerEventType.Release -> outer.marginPressedButtons -= button
                    }
                }
                if (button == PointerButton.Primary && eventType != PointerEventType.Move) {
                    outer.dragCursor.onPrimaryButton(eventType == PointerEventType.Press)
                }
                outer.currentKeyboardModifiers = taoKeyboardModifiers(outer.window.modifierState)
                outer.windowInfo.keyboardModifiers = outer.currentKeyboardModifiers
                outer.scene?.sendPointerEvent(
                    eventType = eventType,
                    position = positionPx,
                    type = PointerType.Mouse,
                    keyboardModifiers = outer.currentKeyboardModifiers,
                    button = button,
                )
            }

            override fun acquireCompositorPopup(token: Any): Boolean {
                val owner = outer.compositorPopupOwner
                if (owner != null && owner !== token) return false
                outer.compositorPopupOwner = token
                return true
            }

            override fun releaseCompositorPopup(token: Any) {
                if (outer.compositorPopupOwner === token) outer.compositorPopupOwner = null
            }
        }
    }

    /**
     * One host instance per scene. The composition local built from it keys
     * `NativeView`'s attach effect: a fresh object on every recomposition of
     * the window root would detach and re-attach every embed each time.
     */
    private var nativeViewHostInstance: dev.nucleusframework.window.tao.TaoNativeViewHost? = null

    fun nativeViewHost(): dev.nucleusframework.window.tao.TaoNativeViewHost? =
        nativeViewHostInstance ?: createNativeViewHost()?.also { nativeViewHostInstance = it }

    /**
     * Plumbing for the `GtkWidget` variant of `NucleusPlatformView`.
     * Resolves Tao's `GtkApplicationWindow*` once (it doesn't change
     * for the lifetime of the window), routes attach/detach/setFrame
     * calls to the C-side widget bridge, and converts Compose's
     * physical-pixel coords to GTK's logical-pixel coords.
     *
     * Returns null until [attach] has run *and* the widget bridge
     * library is available (missing on non-Linux builds and on Linux
     * builds that didn't ship the .so).
     */
    private fun createNativeViewHost(): dev.nucleusframework.window.tao.TaoNativeViewHost? {
        if (window.handle == 0L) return null
        if (!dev.nucleusframework.window.tao.ffi.NativeTaoLinuxWidgetBridge.isLoaded) return null
        val gtkWindow =
            dev.nucleusframework.window.tao.ffi.NativeTaoBridge
                .nativeLinuxGtkWindow(window.handle)
        if (gtkWindow == 0L) return null
        val outer = this
        return object : dev.nucleusframework.window.tao.TaoNativeViewHost {
            override fun attach(
                childHandle: Long,
                regionToken: Any,
            ) {
                // The sink must be the first focusable child of the overlay,
                // ahead of the embed — see [TaoLinuxOverlayControllerImpl.ensureFocusSink].
                outer.overlayController.ensureFocusSink()
                dev.nucleusframework.window.tao.ffi.NativeTaoLinuxWidgetBridge
                    .nativeAttach(gtkWindow, childHandle)
                outer.foreignGlInterop = true
                outer.detachedNativeViews.remove(childHandle)
                if (childHandle != 0L && outer.attachedNativeViews.add(childHandle)) {
                    // Force a re-push: lastOpaqueRegion may still hold the full
                    // opaque key from before the embed existed.
                    outer.lastOpaqueRegion = Triple(-1, -1, -1)
                    outer.refreshOpaqueRegion()
                }
            }

            override fun detach(
                childHandle: Long,
                regionToken: Any,
            ) {
                outer.nativeViewRects.remove(childHandle)
                outer.overlayController.unregisterRegion(regionToken)
                outer.detachedNativeViews += childHandle
                dev.nucleusframework.window.tao.ffi.NativeTaoLinuxWidgetBridge
                    .nativeDetach(childHandle)
                if (childHandle != 0L && outer.attachedNativeViews.remove(childHandle)) {
                    outer.lastOpaqueRegion = null
                    outer.refreshOpaqueRegion()
                }
            }

            override fun setFrame(
                handle: Long,
                xPx: Int,
                yPx: Int,
                widthPx: Int,
                heightPx: Int,
                regionToken: Any,
            ) {
                // A layout pass can still report the slot of an embed whose
                // detach already ran (the node is placed once more in the
                // frame that removes it); the widget may be gone by then. Only
                // *detached* handles are refused: the first setFrame routinely
                // lands before the attach effect, and it is what mounts the
                // widget (the C side defers the mount to the first real rect).
                if (handle in outer.detachedNativeViews) return
                // Compose feeds physical pixels; GTK 3 lays out in
                // logical pixels (the compositor applies the device
                // scale on its own).
                val s = if (outer.scale > 0f) outer.scale else 1f
                val xLogical = (xPx / s).toInt()
                val yLogical = (yPx / s).toInt()
                val wLogical = (widthPx / s).toInt().coerceAtLeast(1)
                val hLogical = (heightPx / s).toInt().coerceAtLeast(1)
                dev.nucleusframework.window.tao.ffi.NativeTaoLinuxWidgetBridge
                    .nativeSetFrame(gtkWindow, handle, xLogical, yLogical, wLogical, hLogical)
                // Capture the whole NativeView rect in a GtkEventBox so
                // Compose sees hits first (siblings / content slot);
                // unconsumed events are synthesised back onto the widget.
                outer.nativeViewRects[handle] = intArrayOf(xPx, yPx, widthPx, heightPx)
                outer.overlayController.registerRegion(regionToken, xPx, yPx, widthPx, heightPx)
            }

            override fun setCornerRadius(
                handle: Long,
                radiusPx: Float,
            ) {
                // Per-widget rounded clipping isn't trivial in GTK 3
                // (would need a GtkCssProvider with a unique class
                // name and a `border-radius` declaration). Leaving as
                // a no-op for now; callers that need rounded corners
                // on Linux fall back to drawing a Compose
                // RoundedCornerShape on top of the widget area.
            }

            override fun dispatchPointerToNative(
                handle: Long,
                type: Int,
                xPx: Float,
                yPx: Float,
                button: Int,
                pressed: Boolean,
            ) {
                val s = if (outer.scale > 0f) outer.scale else 1f
                val rect = outer.nativeViewRects[handle]
                val xLogical = ((xPx - (rect?.get(0)?.toFloat() ?: 0f)) / s).toInt()
                val yLogical = ((yPx - (rect?.get(1)?.toFloat() ?: 0f)) / s).toInt()
                if (type == NATIVE_POINTER_PRESS) {
                    // NativeView numbers buttons 1 = primary, 2 = secondary.
                    outer.forwardedNativeButtons +=
                        if (button == NATIVE_SECONDARY_BUTTON) {
                            dev.nucleusframework.window.tao.TaoMouseButton.RIGHT
                        } else {
                            dev.nucleusframework.window.tao.TaoMouseButton.LEFT
                        }
                    // The embed takes the keyboard with this press (the bridge
                    // grabs GTK focus for it before forwarding): a Compose text
                    // field must not keep showing a caret beside the embed's.
                    // Deferred — this runs inside the Press dispatch.
                    outer.flushingDispatcher.enqueue(
                        Runnable { outer.capturedFocusManager?.clearFocus(force = true) },
                    )
                }
                dev.nucleusframework.window.tao.ffi.NativeTaoLinuxWidgetBridge
                    .nativeDispatchPointer(handle, type, xLogical, yLogical, button, pressed)
            }

            override fun noteNativePointerDispatch() {
                outer.nativePointerDispatchedThisEvent = true
            }

            override fun dispatchScrollToNative(
                handle: Long,
                xPx: Float,
                yPx: Float,
                dx: Float,
                dy: Float,
            ) {
                val s = if (outer.scale > 0f) outer.scale else 1f
                val rect = outer.nativeViewRects[handle]
                val xLogical = ((xPx - (rect?.get(0)?.toFloat() ?: 0f)) / s).toInt()
                val yLogical = ((yPx - (rect?.get(1)?.toFloat() ?: 0f)) / s).toInt()
                dev.nucleusframework.window.tao.ffi.NativeTaoLinuxWidgetBridge
                    .nativeDispatchScroll(handle, xLogical, yLogical, dx, dy)
            }
        }
    }

    /**
     * GtkEventBox capture for NativeView rects. The EGL subsurface is
     * input-transparent; each NativeView registers its bounds so Compose
     * sees hits first. One controller per window.
     */
    private val overlayController: TaoLinuxOverlayControllerImpl =
        TaoLinuxOverlayControllerImpl(
            // Resolve lazily — the GtkApplicationWindow handle is
            // stable after attach() but Tao may not have wired it
            // yet at host construction time.
            gtkWindowProvider = {
                if (window.handle == 0L) {
                    0L
                } else {
                    dev.nucleusframework.window.tao.ffi.NativeTaoBridge
                        .nativeLinuxGtkWindow(window.handle)
                }
            },
            scaleProvider = { scale },
            hostSizeProvider = { IntSize(widthPx, heightPx) },
            moveDispatcher = { xPx, yPx ->
                // Reuse the same fixed-precision wire format as Tao's
                // native CursorMoved dispatcher (×1024). `onPointerMove`
                // divides back by 1024 to recover the physical-px
                // float position.
                if (!sceneClosing) onPointerMove(xPx * 1024, yPx * 1024)
            },
            buttonDispatcher = { button, pressed ->
                if (!sceneClosing) onPointerButton(button, pressed)
            },
            scrollDispatcher = scroll@{ xPx, yPx, dx, dy ->
                if (sceneClosing) return@scroll
                // Route the position through the regular move dispatch so the
                // sub-pixel deadband tracks it — the scroll then lands at the
                // deadband position like every other scene event (#615).
                onPointerMove(xPx * 1024, yPx * 1024)
                onPointerScroll(
                    TaoPointerScrollEvent(dxAwt = dx, dyAwt = dy, scrollAmount = 1),
                )
            },
            focusReleaseDispatcher = release@{
                if (sceneClosing) return@release
                // 1) Deselect the currently-focused widget (e.g. the
                //    URL field's BasicTextField) — mirrors macOS's
                //    `resignFirstResponder` callback. Without this,
                //    a focused TextField keeps showing the caret
                //    after the user clicks elsewhere.
                //    `clearFocus(force = true)` (via the standard
                //    `FocusManager` captured in [setContent]) is
                //    needed to break a TextField's "Captured" focus
                //    state during active editing — the scene-level
                //    `releaseFocus()` only clears Active/ActiveParent.
                capturedFocusManager?.clearFocus(force = true)
                    ?: scene?.focusManager?.releaseFocus()

                // 2) Synthesize an outside-click so any open Compose
                //    Popup (e.g. the BasicTextField's Cut/Copy/Paste
                //    context menu) hits its `dismissOnClickOutside`
                //    handler and closes. focusManager.releaseFocus()
                //    alone doesn't dismiss popups — they're tied to
                //    pointer hit-testing, not the focus chain. We
                //    target window-corner (1, 1): inside window
                //    bounds (so Compose accepts the event) but
                //    outside any Compose interactive widget in the
                //    sample, so no other onClick fires.
                val sc = scene ?: return@release
                val dismissPos =
                    androidx.compose.ui.geometry
                        .Offset(1f, 1f)
                sc.sendPointerEvent(
                    eventType = androidx.compose.ui.input.pointer.PointerEventType.Move,
                    position = dismissPos,
                    type = androidx.compose.ui.input.pointer.PointerType.Mouse,
                )
                sc.sendPointerEvent(
                    eventType = androidx.compose.ui.input.pointer.PointerEventType.Press,
                    position = dismissPos,
                    type = androidx.compose.ui.input.pointer.PointerType.Mouse,
                    button = androidx.compose.ui.input.pointer.PointerButton.Primary,
                )
                sc.sendPointerEvent(
                    eventType = androidx.compose.ui.input.pointer.PointerEventType.Release,
                    position = dismissPos,
                    type = androidx.compose.ui.input.pointer.PointerType.Mouse,
                    button = androidx.compose.ui.input.pointer.PointerButton.Primary,
                )
            },
        )

    fun overlayController(): TaoLinuxOverlayController? {
        if (window.handle == 0L) return null
        return overlayController
    }

    fun detach() {
        // Paused and stopped while the content is still composed, so its
        // lifecycle observers see the window go; see [TaoArchitectureComponents.onDetaching].
        architectureComponents.onDetaching()
        liveHosts -= this
        LinuxGraphicsRecovery.unregister(this)
        // Layers whose dismiss animation was still running: Compose closes a
        // native popup layer only when its own disappearance finishes, so an
        // owner destroyed mid-animation left the layer's popup window mapped
        // for good — an invisible rectangle eating every click under it.
        for (layer in liveNativePopupLayers.toList()) layer.close()
        liveNativePopupLayers.clear()
        window.contentSnapshot = null
        window.inboundDragAndDropNode = null
        window.imePreedit = null
        window.imeCommit = null
        window.imeDeleteSurrounding = null
        imeSession.onInputSession(null)
        shutdownA11yScheduler()
        textToolbar.hide()
        if (dev.nucleusframework.window.tao.ffi.NativeTaoLinuxDndBridge.isLoaded &&
            window.handle != 0L
        ) {
            dev.nucleusframework.window.tao.ffi.NativeTaoLinuxDndBridge
                .nativeRevoke(window.handle)
        }
        if (NativeTaoLinuxTouchBridge.isLoaded && window.handle != 0L) {
            NativeTaoLinuxTouchBridge.nativeRevoke(window.handle)
        }
        restReclaimer.close()
        // Stop the swap thread first. It may be waiting on a frame callback
        // in `nativePresent` — joining without a wakeup would hang.
        // `shutdownAndJoin` requests shutdown, signals, and cuts that wait
        // short (#958); the swap thread bails out once the current present
        // (if any) returns. After it joins, no other thread holds the EGL
        // context, so we can safely re-bind here for Skia teardown.
        swapThread?.shutdownAndJoin()
        swapThread = null

        // Close the scene BEFORE re-binding the host EGL context: with
        // nativePopupLayers, closing a PlatformLayersComposeScene tears down
        // its live popup layers, and each layer binds *its own* EGL context
        // to free its Skia resources — leaving that context current. The
        // host re-bind below must come after so the host's GPU releases land
        // on the right context.
        sceneClosing = true
        try {
            sceneBundle?.close()
        } finally {
            sceneClosing = false
        }
        window.clearContentMeasurer()
        sceneBundle = null
        // After the composition is gone, so no onDispose meets a cleared view model.
        architectureComponents.onDetached()

        // Re-bind THIS window's EGL context before tearing down Skia. The
        // GPU-resource releases that follow (glDeleteFramebuffers /
        // glDeleteTextures inside Surface.close + DirectContext.close) reach
        // GL through the `GrGLInterface` function pointers we resolved via
        // eglGetProcAddress; those pointers expect *some* valid context to
        // be current, and on a multi-window app (main + popup/dialog) the
        // currently-current context may belong to another window or be
        // unbound altogether — leading to a segfault deep inside the
        // driver. Making the local context current first guarantees the
        // releases land on the right resources.
        if (attachmentHandle != 0L) {
            NativeTaoEglBridge.nativeMakeCurrent(attachmentHandle)
        }
        cachedSurface?.close()
        closeRetainedBackBuffer()
        cachedSurface = null
        cachedRt?.close()
        cachedRt = null
        // Belt for TextureView imports a leaked composition may still hold:
        // scene.close() above released the leases of every live one.
        directContext?.let(::releaseGlTextureImports)
        glTextureHostState.value = null
        directContext?.close()
        directContext = null
        // Clear any input region we may have set while the window was
        // alive; harmless even if the EGL surface is about to go away.
        overlayController.dispose()
        if (attachmentHandle != 0L) {
            NativeTaoEglBridge.nativeReleaseCurrent(attachmentHandle)
            NativeTaoEglBridge.nativeDetach(attachmentHandle)
            attachmentHandle = 0L
            // The sub-surface went with the attachment; a fresh one starts desync.
            subsurfaceSynced = false
        }
    }

    private companion object {
        /** Frame period assumed until two back-to-back presents measured one (#755). */
        const val DEFAULT_PRESENT_PERIOD_NS = 16_666_667L

        /**
         * Shortest interval taken for one display frame (a 480 Hz panel is ~2.1 ms).
         * The longest is 1.5x the current period: two refreshes (a slow frame,
         * 30 fps content on a 60 Hz panel) would drift it otherwise.
         */
        const val MIN_PRESENT_PERIOD_NS = 2_000_000L

        /**
         * Eligible frames in a row with a buffer age of 0 after which the
         * driver is taken never to know it (#755). A resize or a new surface
         * gives a few; a driver that never tracks it, every one.
         */
        const val RETAINED_AFTER_ZERO_AGE_FRAMES = 30

        /** Weight of the running average of the present period. */
        const val PERIOD_SMOOTHING = 8L

        /** A run of skipped frames is only worth a line past this. */
        private const val FRAME_STALL_TRACE_MILLIS = 100L

        /**
         * Every attached Linux host, so an outbound drag session can keep
         * painting the windows it is *not* running in (see [OutboundDragPump]).
         * Touched on the event-loop thread only; copy-on-write so the pump can
         * iterate while a drop closes a window.
         */
        val liveHosts = java.util.concurrent.CopyOnWriteArrayList<TaoComposeSceneHostLinux>()

        /** Keep swap-interval 0 briefly after the last pixel of resize motion. */
        private const val RESIZE_BURST_HOLD_NS = 100_000_000L // 100 ms

        /**
         * Longest an in-frame render waits on the swap thread, before and after
         * its own swap (#444). Well past a swap with interval 0 (a few ms even
         * on virgl); past it the frame simply lands one GTK commit late.
         */
        private const val IN_FRAME_SWAP_WAIT_NS = 50_000_000L // 50 ms

        // Longest the minimize purge waits for an in-flight present to hand the
        // context back — a few vsyncs; past that the purge is skipped.
        private const val REST_PURGE_SWAP_WAIT_NS = 50_000_000L // 50 ms

        /**
         * Longest a `queue_draw` may go unanswered before in-frame rendering
         * is abandoned for the burst — three 60 Hz frames, past the two GDK's
         * frame clock takes when a frame callback is already in flight.
         */
        private const val IN_FRAME_DRAW_GRACE_NS = 50_000_000L // 50 ms

        /** How long after the grace the watchdog redraw lands. */
        private const val IN_FRAME_DRAW_WATCHDOG_SLACK_MS = 10L

        /**
         * How far outside the content (logical px) a pointer still counts as
         * the CSD shadow ring for resize hit-testing. Theme margins run
         * ~23-30px; anything farther is a stray coordinate from a drag grab.
         */
        private const val CSD_RING_MAX_LOGICAL: Float = 48f

        // Wire scales — must match Rust `CURSOR_FIXED_SCALE` and
        // `TRACKPAD_VALUE_FIXED_SCALE` in `events.rs`.
        private const val TOUCH_POSITION_SCALE: Float = 1024f
        private const val TRACKPAD_VALUE_SCALE: Float = 10_000f

        // Synth rotate radius — same value as the macOS host (see
        // `TaoComposeSceneHost`'s companion); kept in sync manually.
        private const val TRACKPAD_BASE_RADIUS_PX: Float = 120f
        private const val DEGREES_PER_RADIAN: Float = 180f

        // Spacing range of the rotation contacts relative to their start, as
        // on macOS: a rotation that owns a pinch zooms through it and stops
        // there instead of reaching 0 or Infinity.
        private const val MIN_ROTATE_SCALE: Float = 0.05f
        private const val MAX_ROTATE_SCALE: Float = 20f

        // A GDK pinch is handed to the rotation once it has turned this far
        // while its zoom stays within this ratio either way. A real pinch
        // carries a few degrees of noise and zooms past 10 % long before it
        // turns 10°; a deliberate twist does the opposite.
        private const val ROTATE_TAKEOVER_DEGREES: Float = 10f
        private const val ROTATE_TAKEOVER_MAX_ZOOM: Float = 1.1f
        private const val WHEEL_ZOOM_IDLE_END_MS: Long = 120L
    }

    /**
     * Owns the EGL context during `eglSwapBuffers`. The render thread (GTK
     * main thread) hands the context off via
     * [NativeTaoEglBridge.nativeReleaseCurrent] before signalling
     * [requestSwap]; the swap thread then re-binds via `nativeMakeCurrent`,
     * presents (waiting for the compositor's vsync), and releases the
     * context again. The render thread gates on [tryBeginRenderOrMarkOwed]
     * (non-blocking) before its next render; the swap thread re-arms a skipped
     * frame on completion — that's what gives us hardware-vsync pacing without
     * ever stalling the event-loop thread.
     *
     * The two threads never hold the context simultaneously: the render
     * thread always releases before `requestSwap`, the swap thread waits
     * on the work signal before binding, releases before signalling done.
     */
    private inner class SwapThread(
        private val handle: Long,
    ) : Thread("TaoSwapThread-${java.lang.Long.toHexString(handle)}") {
        private val lock = ReentrantLock()
        private val workCond = lock.newCondition()
        private val idleCond = lock.newCondition()
        private val requestedInterval = AtomicInteger(-1)
        private var presentInterval = 1
        private var swapPending = false
        private var swapping = false
        private var shutdown = false

        // Set (under [lock]) when [tryBeginRenderOrMarkOwed] finds a swap in
        // flight and the render thread bails instead of blocking. The swap
        // thread re-arms exactly one redraw when it finishes presenting, so the
        // skipped frame lands on the next event-loop tick without the render
        // (= input) thread ever having stalled on the swap.
        private var renderOwed = false

        init {
            isDaemon = true
        }

        /** `eglSwapInterval` to apply, with the context current, before the next present. */
        fun requestSwapInterval(interval: Int) {
            requestedInterval.set(interval)
        }

        /** The pending swap's damage, EGL rectangles (#755); `null` presents the whole buffer. */
        private var pendingDamage: IntArray? = null

        /**
         * Called on the GTK main thread after `flushAndSubmit` + release.
         * [damage] is what changed since the previous present, as EGL
         * rectangles (bottom-left origin), or `null` for everything.
         */
        fun requestSwap(damage: IntArray?) {
            lock.withLock {
                // Never more than one swap pending (the render gate waits for
                // it), but if one were, it must not lose the earlier damage.
                pendingDamage = if (swapPending) null else damage
                swapPending = true
                workCond.signal()
            }
        }

        /**
         * Non-blocking render gate for [onRedrawRequested]. Returns `true` when
         * the EGL context is free and the caller may render now. Returns `false`
         * when a swap is still in flight — and atomically records that a render
         * is owed, so [run]'s swap-completion path re-arms the redraw. Never
         * blocks the calling (event-loop / input) thread, which is the whole
         * point: blocking here previously stalled input for the full swap
         * latency, making a subsurface-backed dialog feel unresponsive.
         */
        fun tryBeginRenderOrMarkOwed(): Boolean =
            lock.withLock {
                if (swapPending || swapping) {
                    renderOwed = true
                    false
                } else {
                    true
                }
            }

        /**
         * Blocks until no swap is pending or in flight, at most [timeoutNanos].
         * Only for the in-frame path (#444), where the caller is inside GTK's
         * `draw` and the swap runs with interval 0 — it never waits on a frame
         * callback that this thread's return would have to produce.
         */
        fun awaitIdle(timeoutNanos: Long): Boolean =
            lock.withLock {
                var left = timeoutNanos
                while ((swapPending || swapping) && left > 0L) left = idleCond.awaitNanos(left)
                !(swapPending || swapping)
            }

        /**
         * The render gate: [tryBeginRenderOrMarkOwed] for a frame from the
         * event loop, a bounded wait for one rendered inside GTK's `draw`
         * (#444) — marking a render owed either way when the swap is still busy.
         */
        fun beginRenderOrMarkOwed(inFrame: Boolean): Boolean =
            if (inFrame) awaitIdleOrMarkOwed(IN_FRAME_SWAP_WAIT_NS) else tryBeginRenderOrMarkOwed()

        /** [awaitIdle], marking a render owed when the wait runs out so the swap thread re-arms it. */
        fun awaitIdleOrMarkOwed(timeoutNanos: Long): Boolean =
            lock.withLock {
                var left = timeoutNanos
                while ((swapPending || swapping) && left > 0L) left = idleCond.awaitNanos(left)
                if (swapPending || swapping) {
                    renderOwed = true
                    false
                } else {
                    true
                }
            }

        fun shutdownAndJoin() {
            lock.withLock {
                shutdown = true
                workCond.signalAll()
            }
            // A present waiting for the frame callback — forever, on a
            // window the compositor is not showing — returns now without
            // swapping (#958).
            NativeTaoEglBridge.nativeWakePresent(handle)
            // Best-effort join: the thread is at most finishing a swap that
            // no longer waits on the compositor. Past the headroom, leak the
            // thread rather than risk hanging the host shutdown.
            join(50)
        }

        @Suppress("NestedBlockDepth", "TooGenericExceptionCaught", "PrintStackTrace")
        override fun run() {
            try {
                while (true) {
                    var damage: IntArray? = null
                    val doSwap =
                        lock.withLock {
                            while (!shutdown && !swapPending) workCond.await()
                            if (shutdown) return
                            swapPending = false
                            swapping = true
                            damage = pendingDamage
                            pendingDamage = null
                            true
                        }
                    if (doSwap) {
                        try {
                            NativeTaoEglBridge.nativeMakeCurrent(handle)
                            val interval = requestedInterval.getAndSet(-1)
                            if (interval >= 0 && interval != presentInterval) {
                                NativeTaoEglBridge.nativeSetSwapInterval(handle, interval)
                                presentInterval = interval
                            }
                            val rects = damage
                            if (rects != null) {
                                NativeTaoEglBridge.nativePresentWithDamage(handle, rects, rects.size / 4)
                            } else {
                                NativeTaoEglBridge.nativePresent(handle)
                            }
                            // A reset that hit between two frames shows here
                            // first (#1045); a static window may not render
                            // another frame that would notice it.
                            val lossStatus = NativeTaoEglBridge.nativeContextLossStatus(handle)
                            if (lossStatus != 0) {
                                graphicsDeviceLost = true
                                LinuxGraphicsRecovery.deviceLost(this@TaoComposeSceneHostLinux, lossStatus)
                            } else {
                                notePresented()
                            }
                        } catch (t: Throwable) {
                            linuxHostLogger.log(java.util.logging.Level.WARNING, "EGL present failed", t)
                        } finally {
                            try {
                                NativeTaoEglBridge.nativeReleaseCurrent(handle)
                            } catch (_: Throwable) {
                                // Detached underneath us; the host's
                                // detach() handles cleanup.
                            }
                            val rearm =
                                lock.withLock {
                                    swapping = false
                                    idleCond.signalAll()
                                    // Decoupled pacing: hand the owed frame back
                                    // to the render thread now that the context
                                    // is free. Checked + cleared under the same
                                    // lock as the render thread's mark, so there
                                    // is no lost-wakeup window.
                                    val owed = renderOwed
                                    renderOwed = false
                                    owed
                                }
                            // Catch-up after size change: the buffer matching the
                            // request only exists *after* this swap — paint it
                            // without waiting for more motion (all Wayland DEs).
                            val catchUp = postResizeCatchUpFrames.get() > 0
                            if (catchUp) {
                                postResizeCatchUpFrames.updateAndGet { n ->
                                    (n - 1).coerceAtLeast(0)
                                }
                            }
                            if (rearm || catchUp) requestRedrawCoalesced()
                        }
                    }
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }
}

@OptIn(InternalComposeUiApi::class)
private class LinuxTaoPlatformContext(
    private val windowHandle: Long,
    private val dragCursor: TaoDragCursor,
    private val topInsetPx: () -> Int,
    /** Live px-per-dp factor of the owning scene — see [TaoPlatformContextBase.sceneScale]. */
    private val scaleProvider: () -> Float,
    override val windowInfo: androidx.compose.ui.platform.WindowInfo,
    override val architectureComponentsOwner: androidx.compose.ui.platform.PlatformArchitectureComponentsOwner,
    override val semanticsOwnerListener: androidx.compose.ui.platform.PlatformContext.SemanticsOwnerListener?,
    override val dragAndDropManager: androidx.compose.ui.platform.PlatformDragAndDropManager,
    override val textToolbar: androidx.compose.ui.platform.TextToolbar,
    /** Publishes the active text-input session to the host's [TaoImeSession] (#558). */
    private val onInputSession: (androidx.compose.ui.platform.PlatformTextInputMethodRequest?) -> Unit = {},
    private val onScreenKeyboard: TaoOnScreenKeyboard,
    // #559: forwarded to Compose so `CanvasLayersComposeScene` picks the
    // alpha-aware dialog-scrim blend mode (`BlendMode.SrcAtop`) on windows
    // created with `transparent = true` — same as Compose Desktop's
    // `DesktopPlatformContext` forwarding `windowContext.isWindowTransparent`.
    override val isWindowTransparent: Boolean,
) : TaoPlatformContextBase() {
    override val sceneScale: Float get() = scaleProvider()

    override val windowInsets: androidx.compose.ui.platform.PlatformWindowInsets =
        object : androidx.compose.ui.platform.PlatformWindowInsets {
            override val systemBars: androidx.compose.ui.platform.PlatformInsets =
                androidx.compose.ui.platform
                    .PlatformInsets(getTop = topInsetPx)
            override val captionBar: androidx.compose.ui.platform.PlatformInsets get() = systemBars
        }

    /**
     * Keeps the GTK input context focused and anchored to the caret for as
     * long as a field owns the input (#558).
     *
     * Like the macOS twin activating the view's `NSTextInputContext`, the
     * context is only focused for the session (#842): it follows the window's
     * focus natively, but a window with no field must not focus it, or Wayland
     * compositors raise the on-screen keyboard on every activation. The caret
     * rect goes through the same `nativeSetImeRect` contract Windows uses.
     *
     * The text around the caret goes with it (#1133), sent before the context is
     * focused so the input method never reads the previous field's.
     */
    @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
    override suspend fun startInputMethod(
        request: androidx.compose.ui.platform.PlatformTextInputMethodRequest,
    ): Nothing {
        onInputSession(request)
        val masked = request.imeOptions.keyboardType.hidesText()
        pushSurroundingText(imeSurroundingText(request.value(), masked))
        NativeTaoBridge.nativeSetImeAllowed(windowHandle, true)
        onScreenKeyboard.onSessionStarted()
        try {
            coroutineScope {
                launch {
                    androidx.compose.runtime
                        .snapshotFlow {
                            request.focusedRectInRoot()
                        }.collect { rect ->
                            if (rect != null) {
                                NativeTaoBridge.nativeSetImeRect(
                                    windowHandle,
                                    rect.left.toInt(),
                                    rect.top.toInt(),
                                    rect.width.toInt().coerceAtLeast(1),
                                    rect.height.toInt().coerceAtLeast(1),
                                )
                            }
                        }
                }
                launch {
                    androidx.compose.runtime
                        .snapshotFlow { imeSurroundingText(request.value(), masked) }
                        .collect(::pushSurroundingText)
                }
                awaitCancellation()
            }
        } finally {
            onScreenKeyboard.onSessionEnded()
            NativeTaoBridge.nativeSetImeAllowed(windowHandle, false)
            pushSurroundingText(TaoImeSurroundingText.Empty)
            onInputSession(null)
        }
    }

    private fun pushSurroundingText(surrounding: TaoImeSurroundingText) {
        val caret = surrounding.cursor.toLong()
        NativeTaoBridge.nativeSetImeDocument(windowHandle, surrounding.text, 0L, caret, caret)
    }

    /**
     * Compose reaches the keyboard only through this deprecated service
     * (CMP-9858): it is where `SoftwareKeyboardController.show()` ends, for a tap
     * in a focused field as for a call of the app. There is no way to hide the
     * keyboard in the version of text-input-v3 GTK 3 speaks.
     */
    @Suppress("DEPRECATION")
    @Deprecated("See PlatformContext.textInputService")
    override val textInputService: androidx.compose.ui.text.input.PlatformTextInputService =
        object : androidx.compose.ui.text.input.PlatformTextInputService by super.textInputService {
            override fun showSoftwareKeyboard() = onScreenKeyboard.show()
        }

    override fun setPointerIcon(pointerIcon: androidx.compose.ui.input.pointer.PointerIcon) {
        dragCursor.setIcon(pointerIcon)
    }
}

private val linuxHostLogger: Logger = Logger.getLogger("dev.nucleusframework.window.tao.scene")

/** `TaoNativeViewHost.dispatchPointerToNative` type codes and button numbers, as `NativeView` sends them. */
private const val NATIVE_POINTER_PRESS = 1
private const val NATIVE_SECONDARY_BUTTON = 2

/** GDK button bits in a modifier mask. */
private const val GDK_BUTTON1_MASK = 1 shl 8
private const val GDK_BUTTON2_MASK = 1 shl 9
private const val GDK_BUTTON3_MASK = 1 shl 10
