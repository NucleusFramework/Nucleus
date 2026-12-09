@file:Suppress("MagicNumber")

package dev.nucleusframework.window.tao.scene

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerKeyboardModifiers
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.scene.ComposeScene
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.WindowExceptionHandler
import dev.nucleusframework.window.tao.GlobalLayoutDirection
import dev.nucleusframework.window.tao.TaoApplication
import dev.nucleusframework.window.tao.TaoEventCode
import dev.nucleusframework.window.tao.TaoModifierMask
import dev.nucleusframework.window.tao.TaoMonitors
import dev.nucleusframework.window.tao.TaoNonFatalCoroutineExceptionHandler
import dev.nucleusframework.window.tao.TaoPointerScrollEvent
import dev.nucleusframework.window.tao.TaoTouchEvent
import dev.nucleusframework.window.tao.TaoWindow
import dev.nucleusframework.window.tao.clearContentMeasurer
import dev.nucleusframework.window.tao.dispatch.DelayScheduler
import dev.nucleusframework.window.tao.dispatch.TaoMainDispatcher
import dev.nucleusframework.window.tao.event.ProvideTaoWindowsScrollConfig
import dev.nucleusframework.window.tao.event.TaoDirectManipulationEvent
import dev.nucleusframework.window.tao.event.dispatchAwtShapedScroll
import dev.nucleusframework.window.tao.event.taoKeyEvent
import dev.nucleusframework.window.tao.event.taoKeyboardModifiers
import dev.nucleusframework.window.tao.event.taoTypedKeyEvent
import dev.nucleusframework.window.tao.event.toTaoCursorIconCode
import dev.nucleusframework.window.tao.event.win32WheelToAwtScrollEvent
import dev.nucleusframework.window.tao.ffi.NativeTaoBridge
import dev.nucleusframework.window.tao.ffi.NativeTaoGlBridge
import dev.nucleusframework.window.tao.ffi.NativeTaoWindowsDecoBridge
import dev.nucleusframework.window.tao.ffi.NativeTaoWindowsDirectManipulationBridge
import dev.nucleusframework.window.tao.ffi.NativeTaoWindowsOverlayBridge
import dev.nucleusframework.window.tao.hasWindowsTextureImports
import dev.nucleusframework.window.tao.installContentMeasurer
import dev.nucleusframework.window.tao.popup.PopupScreenGeometry
import dev.nucleusframework.window.tao.popup.PopupScrimRegistry
import dev.nucleusframework.window.tao.popup.TaoPopupHostWindows
import dev.nucleusframework.window.tao.popup.TaoPopupSceneLayerWindows
import dev.nucleusframework.window.tao.releaseWindowsTextureImports
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.jetbrains.skia.BackendRenderTarget
import org.jetbrains.skia.Canvas
import org.jetbrains.skia.DirectContext
import org.jetbrains.skia.FramebufferFormat
import org.jetbrains.skia.GLAssembledInterface
import org.jetbrains.skia.PathBuilder
import org.jetbrains.skia.Rect
import org.jetbrains.skia.SurfaceOrigin
import org.jetbrains.skia.makeGLWithInterface
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/**
 * Windows variant of [TaoComposeSceneHost]. Drives a Compose scene onto the
 * Tao-owned HWND via the ANGLE helper, with custom title-bar decoration applied
 * by [NativeTaoWindowsDecoBridge].
 *
 * Threading: every public method runs on the thread that owns the Tao event
 * loop (Windows imposes no main-thread constraint, but the GL context is bound
 * to whatever thread called `nativeAttach`, so all rendering must stay on it).
 */
@OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class)
@Suppress("LargeClass", "TooManyFunctions")
internal class TaoComposeSceneHostWindows(
    private val window: TaoWindow,
    private val coroutineContext: CoroutineContext = EmptyCoroutineContext,
    // Full-window per-pixel transparency (#416). Creation-time; pairs with
    // tao `with_transparent` (DWM blur-behind empty region).
    private val fullyTransparent: Boolean = false,
    // Fully borderless overlay (`DecoratedWindow(undecorated = true)`): no
    // Compose CSD stroke and no DWM caption/border/shadow contour.
    private val borderlessChrome: Boolean = false,
) : AbstractTaoComposeSceneHost() {
    /**
     * IME preedit / commit routing (#558).
     *
     * No typed-key fallback: that argument exists for the macOS PressAndHold
     * accent picker, which has no Windows counterpart — IMM32 only ever
     * delivers text while a text-input session is up.
     */
    private val imeSession = TaoImeSession()

    val titleBarHeightDpState: androidx.compose.runtime.MutableState<Float> =
        androidx.compose.runtime.mutableStateOf(0f)

    /**
     * ARGB color the render loop clears the surface to each frame, pushed in
     * via [LocalRequestedClearColor] by the themed window (window background)
     * and by `TitleBar` (resolved title-bar background). Defaults to opaque
     * white until the first composition. Aligns
     * the Windows host with macOS / Linux (and the AWT backends) so a Compose
     * region without an explicit background matches the chrome color instead
     * of a hardcoded white. Fully transparent windows start at alpha 0.
     */
    val clearColorArgbState: androidx.compose.runtime.MutableState<Int> =
        androidx.compose.runtime.mutableStateOf(
            if (fullyTransparent) 0 else 0xFFFFFFFF.toInt(),
        )

    /**
     * Whether the client area must stay transparent — set while a DWM system
     * backdrop is applied (see `WindowsBackdrop`). The render loop then clears
     * to the backdrop tint instead of [clearColorArgbState], so the material
     * shows wherever Compose paints nothing.
     *
     * Fully transparent windows (#416) do **not** arm this flag: they clear
     * with [clearColorArgbState] (alpha-0 by default) on a top-level that
     * already has tao's DWM blur-behind empty region.
     *
     * The Windows counterpart of the macOS host's `glassBackgroundState`;
     * unlike macOS the surface needs no native flag to carry alpha — the ANGLE
     * swapchain already presents it (verified on the child render surface).
     */
    val transparentBackgroundState: androidx.compose.runtime.MutableState<Boolean> =
        androidx.compose.runtime.mutableStateOf(false)

    /**
     * ARGB the render loop clears to while [transparentBackgroundState] is
     * active — the app's tint layer over the DWM material, composited by the
     * per-pixel-alpha swapchain. `0` (fully transparent) shows the raw
     * material; an app-themed translucent colour is what keeps Acrylic — whose
     * DWM tint is a generic system grey — coherent with the app's palette.
     */
    val backdropTintArgbState: androidx.compose.runtime.MutableState<Int> =
        androidx.compose.runtime.mutableStateOf(0)

    /** App-level pre-dispatch hook. See [TaoComposeSceneHost.previewKeyHandler]. */
    var previewKeyHandler: ((KeyEvent) -> Boolean)? = null

    /** App-level post-dispatch hook. See [TaoComposeSceneHost.keyHandler]. */
    var keyHandler: ((KeyEvent) -> Boolean)? = null

    /**
     * SemanticsOwnerListener installed when the host carries an a11y
     * controller. Wired through [WindowsTaoPlatformContext] so Compose's
     * BaseComposeScene picks it up. Set once before [attach].
     */
    var semanticsOwnerListener: androidx.compose.ui.platform.PlatformContext.SemanticsOwnerListener? = null

    /**
     * When true, Compose Popup / DropdownMenu / Tooltip layers materialise as
     * real per-pixel-transparent top-level HWNDs ([TaoPopupSceneLayerWindows])
     * instead of drawing inside this window's render target. Opt-in because
     * the inline default avoids Windows-only compositor artifacts in the
     * custom title-bar path. Set before [attach].
     */
    var nativePopupLayers: Boolean = false

    private val windowInfo = TaoWindowInfo()

    /** This window's view-model store, lifecycle and saved state; see [TaoArchitectureComponents]. */
    private val architectureComponents = TaoArchitectureComponents()
    private var currentKeyboardModifiers: PointerKeyboardModifiers = PointerKeyboardModifiers()
    private var attachmentHandle: Long = 0
    private var graphicsDeviceLost = false
    private var hwnd: Long = 0
    private var directContext: DirectContext? = null

    /**
     * Handle for `TextureView`s composed in this window's scene. Narrower than
     * [popupHost] on purpose — see [TaoWindowsTextureHost].
     *
     * Published as **state**, like the Linux twin's `glTextureHostState`, for two
     * reasons: the composition reads it, so clearing it in [detach] takes effect
     * instead of leaving a live composition importing onto a context that is
     * about to be destroyed; and its identity is stable, whereas a value freshly
     * built on every read of the composition local would re-key the imports'
     * `remember` on every recomposition of the window root.
     */
    val windowsTextureHostState: MutableState<TaoWindowsTextureHost?> = mutableStateOf(null)

    private var sceneBundle: TaoSceneBundle? = null
    private val scene: ComposeScene? get() = sceneBundle?.scene

    override fun captureContent(): org.jetbrains.skia.Image? = sceneBundle?.captureContent(resolveClientClearArgb())

    init {
        // Reads `scene` lazily, so it is valid before the bundle exists (null)
        // and across bundle swaps; cleared in dispose().
        window.installContentMeasurer { constraints -> scene?.measureContent(constraints) }
    }

    /** Parent locals bridged via [setSceneCompositionLocalContext]; applied to the scene once created. */
    private var pendingCompositionLocalContext: androidx.compose.runtime.CompositionLocalContext? = null
    private val flushingDispatcher = SceneMainDispatcher()

    /**
     * Scope for host-owned gesture work (trackpad-pinch idle-end debounce)
     * and the confirmation present after a show (see [attach]).
     * Runs on [flushingDispatcher] so resumed continuations land on the
     * event-loop thread; `delay` itself ticks on the shared coroutines
     * scheduler. Cancelled in [detach]. Deliberately NOT on the #622 fatal
     * path: gesture helpers are isolated (SupervisorJob) — a crash there
     * costs one gesture, logged at SEVERE.
     */
    private val gestureScope =
        CoroutineScope(coroutineContext + flushingDispatcher + SupervisorJob() + TaoNonFatalCoroutineExceptionHandler)

    /** Floating text-selection bar shown on touch selection. */
    private val textToolbar = TaoTextToolbar()

    private var widthPx: Int = 0
    private var heightPx: Int = 0
    private var scale: Float = 1f
    private val scaleState: MutableState<Float> = mutableStateOf(1f)

    /** True while the OS modal resize/move loop is active. */
    private var resizeLoopActive: Boolean = false

    /**
     * The active modal loop has changed the window's size: it is a resize, not
     * a pure move, and every frame of it presents (see [mustPresent]).
     */
    private var resizeLoopResized: Boolean = false

    /** Monotonic ns of the last in-drag GPU cache purge (see [onResized]). */
    private var lastResizePurgeNs: Long = 0L

    /** Reclaims the cache an animation filled once the window is at rest (#638). */
    private val restReclaimer = GpuCacheRestReclaimer { purgeGpuResourceCacheAtRest() }

    /** A size change awaits push into the GL surface + ComposeScene at the next paint. */
    private var pendingResizeApply: Boolean = false

    private var lastPointerX: Float = 0f
    private var lastPointerY: Float = 0f

    // Sub-pixel deadband (#615): the wire delivers 1/1024-px positions, so
    // click jitter under 1 dp must not reach the scene — Compose's mouse
    // slop is 0.125 dp, and a parent drag gesture consuming that phantom
    // move cancels the child's tap ("buttons need two clicks"). Mouse events
    // dispatched to the scene use the deadband's position, never the raw
    // lastPointerX/Y (SyntheticEventSender would re-inject the difference);
    // the raw position keeps feeding the pinch-gesture centre.
    private val pointerDeadband = TaoPointerDeadband()

    /**
     * Renderers registered by overlay/popup scenes. Drained AFTER the
     * main scene's render in [onRedrawRequested] so each tick paints
     * into every live overlay/popup HWND in the same Tao event-loop wake.
     *
     * Cross-surface sync: before draining, the host surface was flushed
     * (flushAndSubmit) so the GPU sees host commands first; each renderer
     * binds its own pbuffer surface on the shared EGLContext and calls
     * `resetGLAll()` on the shared DirectContext; afterwards the host
     * re-binds its window surface before presenting.
     */
    private val popupRenderers: MutableMap<Any, () -> Unit> = LinkedHashMap()

    /**
     * Dialog scrims of the native popup layers, painted over the main scene at
     * the end of every frame — see [PopupScrimRegistry].
     */
    private val popupScrims =
        PopupScrimRegistry {
            sceneBundle?.visualDirty?.set(true)
            window.requestRedraw()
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
     * Key handlers consulted before the main scene's key dispatch
     * (Phase 8). Overlay scenes register here when they hold a focusable
     * Compose node.
     */
    private val popupKeyHandlers: MutableMap<Any, (KeyEvent) -> Boolean> = LinkedHashMap()

    /** Callbacks invoked when the owner window's screen position changes. */
    private val ownerMoveListeners: MutableMap<Any, () -> Unit> = LinkedHashMap()

    /** Callbacks invoked when the host window loses keyboard focus. */
    private val ownerFocusLostListeners: MutableMap<Any, () -> Unit> = LinkedHashMap()

    /** Callbacks invoked when the host window regains keyboard focus. */
    private val ownerFocusGainedListeners: MutableMap<Any, () -> Unit> = LinkedHashMap()

    /**
     * Callbacks invoked just before a popup scene layer
     * ([TaoPopupSceneLayerWindows]) destroys its HWND. Used by parent
     * scenes (overlay) to flush stuck focus state.
     */
    private val popupClosingListeners: MutableMap<Any, () -> Unit> = LinkedHashMap()

    /**
     * Set whenever something on the same thread might have changed the
     * bound EGL surface behind Skia's back — a popupRenderers tick ran
     * (each renderer binds its pbuffer surface). Consumed at the start
     * of [onRedrawRequested] — calls `directContext.resetGLAll()` on
     * the host's DirectContext so Skia re-fetches GL state before
     * `flushAndSubmit` issues commands.
     *
     * Without this, the host's DirectContext keeps a stale GL state
     * cache after an overlay's first paint and `flushAndSubmit` reaches
     * a NULL bind point inside the driver (reproduced on NVIDIA).
     */
    private var hostContextDirtied: Boolean = false

    private val nativeViewBlending = WindowsNativeViewBlendingOverlay(BlendingHost())

    /**
     * True while an unconsumed Compose pointer event is being replayed
     * onto a native view (synchronous SendMessage on this thread). For
     * hwnd==0 WebView2 composition hosting the message targets the main
     * HWND so the embedder's parent subclass can feed the
     * CompositionController — but Tao's WndProc then processes that same
     * message and would hand it to the ComposeScene a second time
     * (double text-field context menus, doubled moves). The guard drops
     * that synchronous echo; the native side still sees the message.
     *
     * It cannot see the echo Tao itself makes: a replay dispatched from
     * inside Tao's event handler is buffered and handed out after this
     * flag is cleared — a fresh press over the view, replayed again,
     * forever. The bridge marks the window for the replay so the vendored
     * Tao procedure drops it (docs/internals/tao-windows-native-view-input.md).
     */
    private var nativePointerRedispatchInFlight: Boolean = false

    /** Whether the press being dispatched was handed to a native view — reset at every press. */
    private var nativePointerDispatchedThisEvent: Boolean = false

    /**
     * Buttons whose press was forwarded to an embedded child HWND and whose
     * release Compose has not seen. A child that `SetCapture`s on the press
     * (every EDIT does, so does WebView2) gets the release alone; Compose
     * would keep the button down and every later click would have no down
     * transition. Healed from Win32's own button state on the next move and
     * released before a new press — see [healStaleNativePresses].
     */
    private val forwardedNativeButtons = mutableSetOf<PointerButton>()

    /** Buttons the scene currently holds down, so a release Compose never saw the press of is dropped. */
    private val pressedButtons = mutableSetOf<PointerButton>()

    /** Live `NativeView` embeds; the keyboard reclaim only runs while there is one. */
    private var attachedNativeViewCount: Int = 0

    /**
     * Captured at the first composition via [setContent]. Exposes the
     * standard `FocusManager.clearFocus(force = true)` the scene-level
     * focus manager doesn't, so a press that hands the keyboard to an embed
     * also drops the Compose text field's caret.
     */
    private var capturedFocusManager: androidx.compose.ui.focus.FocusManager? = null

    // Frame pacing is delegated to VSync — `eglSwapInterval(1)` makes
    // eglSwapBuffers pace off the display refresh, which keeps Compose
    // animations (smooth scroll, etc.) aligned on the display cadence at the
    // monitor's native refresh rate (60/120/144/240 Hz — one frame per VBlank).
    // VSync stays on during the OS modal resize/move loop too: pacing the
    // per-WM_SIZE present at the display rate is what keeps the resize from
    // leaking native memory under native-image (see onResizeLoopChanged). The
    // present runs INLINE on the event-loop thread: a cross-thread present
    // on ANGLE's shared per-display D3D11 device deadlocks the global display
    // lock (seen when a sibling host such as a DecoratedDialog detaches).
    // ANGLE's eglSwapBuffers paces fine inline — the input starvation that
    // motivated the old WGL swap thread never applied to this backend.

    // A clean frame (a frame-clock tick that draws nothing: an FPS readout, a `withFrameNanos` loop) skips the present
    // below, and with it the VSync pacing, so a scene asking for its next frame right away ticked as fast as the event
    // loop turns: hundreds of frames a second for nothing, a core kept busy. The frame after a clean one is requested
    // at the next refresh instead, from a timer rather than by blocking this thread (which every window shares).
    // Frames that draw are unchanged: the paced swap keeps them on the refresh, and the next one is asked at once.
    @Volatile private var lastFrameClean = false

    @Volatile private var lastFrameStartNanos = 0L

    private val pacedFrameScheduled = AtomicBoolean(false)

    /** The scene's frame request: at once, or at the next refresh after a clean frame (see [lastFrameClean]). */
    private fun requestFrame() {
        if (!lastFrameClean) return window.requestRedraw()
        val delay = lastFrameStartNanos + presentPeriodNs - System.nanoTime()
        if (delay <= 0) return window.requestRedraw()
        if (!pacedFrameScheduled.compareAndSet(false, true)) return
        DelayScheduler.schedule({
            pacedFrameScheduled.set(false)
            window.requestRedraw()
        }, delay, TimeUnit.NANOSECONDS)
    }

    /**
     * Installs the window's frame: the Nucleus custom decoration (WndProc subclass +
     * DwmExtendFrameIntoClientArea), or the Win32 caption and frame for system
     * decorations (#841).
     */
    private fun installChrome() {
        // Install custom decoration (WndProc subclass + DwmExtendFrameIntoClientArea).
        // Title-bar height is set later — the value the TitleBar composable publishes
        // via SideEffect arrives after first composition.
        scale = NativeTaoBridge.nativeScaleFactor(window.handle) / 1000f
        scaleState.value = scale
        // Borderless overlays have no caption chrome: keep the deco zone at 0
        // so we don't reserve a phantom 28px title-bar hit band.
        val initialTitleBarPx =
            if (borderlessChrome) {
                0
            } else {
                (titleBarHeightDpState.value * scale).toInt().coerceAtLeast(28)
            }
        if (window.hasSystemDecorations) {
            // #841: keep the Win32 caption and frame; the subclass still
            // serves fullscreen, the startup erase and dark mode.
            NativeTaoWindowsDecoBridge.nativeInstallSystemFrame(hwnd)
        } else {
            NativeTaoWindowsDecoBridge.nativeInstallDecoration(hwnd, initialTitleBarPx)
        }
        // A system frame (#841) stays the system's even when the content is
        // transparent: it is real non-client area, not a contour to hide.
        if (!window.hasSystemDecorations && (borderlessChrome || fullyTransparent)) {
            // Kill DWM 1px contour + shadow margin (Compose border is already
            // skipped by the openDecoratedWindowWindows undecorated path).
            // Fully transparent windows (#416) need the same treatment even
            // with chrome: the DWM frame, drop shadow and rounded clip all
            // trace the rectangular HWND, betraying the content-defined shape.
            NativeTaoWindowsDecoBridge.nativeSetBorderlessChrome(hwnd, true)
        }
    }

    fun attach() {
        check(NativeTaoBridge.isLoaded && NativeTaoGlBridge.isLoaded && NativeTaoWindowsDecoBridge.isLoaded) {
            "Tao Windows native libraries not loaded"
        }
        hwnd = NativeTaoBridge.nativeHwndHandle(window.handle)
        require(hwnd != 0L) { "HWND unavailable; window not yet realised" }

        // The swap after a show() must always happen, clean scene or not —
        // see [forcePresentOnce] and [armShowPresents]. A window shown before
        // this attach gets the same through the initial forcePresentOnce and
        // the confirmation armed here.
        window.showHook = ::armShowPresents
        armShowPresents()
        // Same for the show Win32 does on its own when this window's owner is
        // restored (a satellite or dialog of a minimized window): DWM dropped
        // the frame, and the clean scene would otherwise present nothing.
        NativeTaoWindowsDecoBridge.setOwnerShowHook(hwnd) {
            forcePresentOnce = true
            window.requestRedraw()
        }
        // And when the console display comes back on (#962): DWM dropped
        // every present made while it was off — a window opened in the dark
        // has never shown a frame, one already open shows the frame from
        // before — and a clean scene would present nothing more.
        NativeTaoWindowsDecoBridge.setDisplayOnHook(hwnd, ::armShowPresents)

        installChrome()

        attachRenderer()

        @OptIn(ExperimentalComposeUiApi::class)
        val dndManager =
            dev.nucleusframework.window.tao.dnd.TaoDragAndDropManager(
                getRootNode = { scene!!.rootDragAndDropNode },
                outboundLauncher = ::launchWindowsOutboundDrag,
            )
        // Match the Linux backend for the main scene: keep Compose Popup /
        // DropdownMenu / Tooltip layers inside the same GL render target
        // instead of materialising them as native WS_POPUP windows. This
        // avoids Windows-only GL/native-window compositor artifacts in the
        // custom title bar path. NativeView overlay scenes can still opt into
        // TaoComposeSceneContextWindows when they need popups outside their
        // overlay bounds.
        // IME callbacks edit the focused field through `TextEditingScope`, i.e.
        // they run user code straight off an IMM32 callback — the Tao
        // counterpart of AWT's guarded `inputMethodTextChanged`.
        window.imePreedit = { text -> exceptionHandler.catchExceptions { imeSession.preedit(text) } }
        window.imeCommit = { text -> exceptionHandler.catchExceptions { imeSession.commit(text) } }
        val platformContext =
            WindowsTaoPlatformContext(
                windowHandle = window.handle,
                // The custom title bar is drawn inside the same Compose scene as
                // the rest of the content, so it shares the (0, 0) origin with
                // everything else. We must NOT report it as a `PlatformInsets.top`:
                // Compose's `RootMeasurePolicy` (cf. RootMeasurePolicy.skiko.kt::
                // positionWithInsets) applies platform insets as an *additive
                // offset* on the popup position (designed for iOS notches /
                // Android status bars, where the safe area is outside the Compose
                // surface). Reporting `top = titleBarHeight` here shifts every
                // Popup, DropdownMenu, ContextMenu, and Tooltip down by that
                // amount — visible as a consistent "title-bar-height downward
                // drift" of every popup the user opens. Popups are free to
                // overlap the title bar zone; popup scene layers naturally float
                // above content via z-order. Same fix as Linux (commit 2d8ca500).
                topInsetPx = { 0 },
                scaleProvider = { scale },
                windowInfo = windowInfo,
                architectureComponentsOwner = architectureComponents.owner,
                semanticsOwnerListener = semanticsOwnerListener,
                dragAndDropManager = dndManager,
                textToolbar = textToolbar,
                onInputSession = { imeSession.onInputSession(it) },
                isWindowTransparent = fullyTransparent,
            )
        sceneBundle =
            if (nativePopupLayers) {
                // Opt-in path (e.g. tray popups): every Popup becomes a
                // transparent WS_POPUP HWND owned by this window, so popup
                // content can extend beyond — and float independently of —
                // the window bounds. The factory is non-null here: hwnd and
                // directContext were both set above.
                platformLayersSceneBundle(
                    coroutineContext = coroutineContext + flushingDispatcher,
                    density = Density(scale),
                    layoutDirection = GlobalLayoutDirection,
                    composeSceneContext =
                        TaoComposeSceneContext(platformContext, requireNotNull(nativePopupLayerFactory())),
                    requestFrame = { requestFrame() },
                )
            } else {
                canvasLayersSceneBundle(
                    coroutineContext = coroutineContext + flushingDispatcher,
                    density = Density(scale),
                    layoutDirection = GlobalLayoutDirection,
                    platformContext = platformContext,
                    requestFrame = { requestFrame() },
                )
            }
        scene?.compositionLocalContext = pendingCompositionLocalContext
        configureSceneBundle()

        publishWindowsTextureHost()
        // One source of truth for the scene's drop target: the callback below
        // resolves it through here, and so does an in-process driver.
        window.inboundDragAndDropNode = { scene?.rootDragAndDropNode }
        registerInboundDnD()
        registerTouchInput()

        // Notify overlay/popup layers when the host window moves on screen
        // — top-level WS_POPUP children of the owner don't auto-track.
        // Re-present a frame when the frame mirror does not cover the move
        // (NativeTaoGlBridge.nativeNeedsRepaintOnMove): without a working
        // mirror — per-pixel-alpha windows, a driver without DirectComposition —
        // the ANGLE child-HWND swapchain presents through the GDI redirection
        // surface clipped to the visible region, leaving a window presented
        // partly off-screen with unpainted (white) pixels there until the next
        // frame; and a mirror allocated while the window overhung the desktop
        // is released by the first frame swapped fully on-screen. Only then:
        // a frame per move blocks the loop on the vsync swap between two steps
        // of the drag, which stutters at the refresh rate.
        window.onMoved { _, _ ->
            onOwnerMoved()
            if (NativeTaoGlBridge.nativeNeedsRepaintOnMove(attachmentHandle)) {
                // The frame is the point, not its content: a clean frame would
                // otherwise be skipped (mustPresent) and nothing reach DWM.
                forcePresentOnce = true
                window.requestRedraw()
            }
        }

        // Notify overlay/popup layers when the host window loses keyboard
        // focus — for instance, the user clicked the embedded WebView,
        // which grabs Win32 focus and holds it. The overlay's
        // Compose-side TextField focus should release so its visual
        // indicator (highlight border, blinking caret) goes away.
        window.onFocusChanged { focused ->
            if (focused) onOwnerFocusGained() else onOwnerFocusLost()
        }
        architectureComponents.onAttached(focused = window.isFocused, minimized = window.isMinimized)
    }

    private fun attachRenderer(surfaceHwnd: Long = 0L) {
        // ANGLE/D3D11 (WARP-capable on RDP/VMs) is the only Windows backend.
        // Skia needs an EGL-assembled GL interface — the default makeGL()
        // resolves entry points via WGL/opengl32 and fails under ANGLE.
        val handle = NativeTaoGlBridge.nativeAttach(hwnd, surfaceHwnd)
        require(handle != 0L) {
            "Failed to create ANGLE render context for HWND " +
                "(libEGL/libGLESv2 missing or Direct3D 11 unavailable)"
        }
        if (surfaceHwnd == 0L) {
            NativeTaoWindowsDirectManipulationBridge.nativeBindInputWindow(
                window.handle,
                NativeTaoGlBridge.nativeRenderSurfaceHandle(handle),
            )
        }
        val ctx =
            try {
                val intf = GLAssembledInterface.createFromNativePointers(0L, NativeTaoGlBridge.nativeEglGetProcFn())
                DirectContext.makeGLWithInterface(intf)
            } catch (_: RuntimeException) {
                null
            }
        attachmentHandle = handle
        syncMirror()
        directContext =
            (ctx ?: error("Failed to create Skia DirectContext on the ANGLE ES context")).also {
                // Anchor the GPU resource cache budget. Each frame wraps the
                // default framebuffer in a fresh BackendRenderTarget + Surface,
                // and Skia allocates a stencil/scratch attachment sized to the
                // current window for it; during a border drag every new window
                // size mints scratch no later frame reuses.
                //
                // This write is a no-op at the current value — Ganesh's own
                // default is the same 256 MiB (measured) — and it does NOT, as
                // this comment used to claim, "force purgeAsNeeded on each
                // flush": Skia purges to fit its budget whether or not we set
                // one. What actually reclaims the drag's scratch is the purge,
                // in onResized and onResizeLoopChanged. Keep the write anyway:
                // it is the value the limit-toggle restores and the one place
                // to change if the hosts ever run below Skia's default.
                it.resourceCacheLimit = GPU_RESOURCE_CACHE_LIMIT_BYTES
            }
        rendererHosts.add(this)
        attachedHostCount.incrementAndGet()
    }

    private fun onOwnerFocusLost() {
        if (ownerFocusLostListeners.isEmpty()) return
        for (cb in ownerFocusLostListeners.values.toList()) cb()
    }

    private fun onOwnerFocusGained() {
        if (ownerFocusGainedListeners.isEmpty()) return
        for (cb in ownerFocusGainedListeners.values.toList()) cb()
    }

    private fun markOwnerFocusedFromPointerInput() {
        if (windowInfo.isWindowFocused) return
        windowInfo.isWindowFocused = true
        architectureComponents.onFocusChanged(true)
        onOwnerFocusGained()
    }

    // ── Touch (Windows) ───────────────────────────────────────────────────
    //
    // Tao routes Windows touchscreen input through WM_POINTER. Without routing
    // `WindowEvent::Touch` to Compose, `LazyColumn` scroll, drag gestures, and
    // `detectTransformGestures` (pinch / rotate) would not react on tablets /
    // 2-in-1s - same gap Compose Desktop officiel hits on this platform
    // (JBR-2702).
    //
    // The Rust side dispatches one event per finger update; we accumulate
    // the active set here and issue a single `sendPointerEvent` with the
    // full pointer list every time, since Compose treats absence as a
    // release.
    //
    // A pen comes through the same WM_POINTER path (#827), tagged Stylus or
    // Eraser — see [TaoTouchContacts]. Compose Desktop tracks hover for the
    // mouse only, so no Enter / Exit reaches a modifier for now.

    private val touches = TaoTouchContacts()

    private fun registerTouchInput() {
        // Touch runs user pointer-input code (clickable, drag) exactly like the
        // mouse path, so it gets the same guard as the pointer wraps in
        // DecoratedWindow; a rethrow unwinds into `EventDispatcher.guarded`,
        // i.e. the fatal path, just like every other input entry.
        window.onTouchInput { phase, id, xFixed, yFixed, forceFixed ->
            exceptionHandler.catchExceptions { onTouchInput(phase, id, xFixed, yFixed, forceFixed) }
        }
    }

    @OptIn(ExperimentalComposeUiApi::class)
    private fun onTouchInput(
        phase: Int,
        id: Long,
        xFixed: Int,
        yFixed: Int,
        forceFixed: Int,
    ) {
        val sc = scene ?: return
        val xPx = xFixed / TOUCH_POSITION_SCALE
        val yPx = yFixed / TOUCH_POSITION_SCALE
        val type = window.touchPointerType
        val pen = type != PointerType.Touch
        window.updateWindowsTitleBarTouchDrag(phase, id, xPx, yPx)
        val pressure =
            if (forceFixed == TaoTouchEvent.FORCE_UNKNOWN) {
                // No digitizer pressure data — Compose expects a non-zero value
                // for an active contact, so report the standard "average touch".
                1f
            } else {
                forceFixed / TOUCH_FORCE_SCALE
            }

        val composeType =
            touches.update(phase, id, xPx, yPx, pressure, type, ::markOwnerFocusedFromPointerInput) ?: return

        // Match Compose iOS (`ComposeSceneMediator.uikit.kt`): direct
        // touchscreen contacts are PointerType.Touch events with no
        // event-level button and an empty button mask. Skiko's primary
        // matcher treats Touch itself as primary; synthesising BUTTON1 here
        // prevents touch long-press/onClick matchers from recognizing it.
        // A pen does press the primary button, as on Linux and macOS where it
        // comes through the mouse path.
        val penButtonChanged =
            pen && (composeType == PointerEventType.Press || composeType == PointerEventType.Release)
        // Cancel first: a Release delivered before the cancel is an ordinary
        // touch-up, which a tap detector takes as a tap (#892).
        if (phase == TaoTouchEvent.CANCEL && composeType == PointerEventType.Release) {
            sc.cancelPointerInput()
        }
        sc.sendPointerEvent(
            eventType = composeType,
            pointers = touches.pointers(),
            buttons = PointerButtons(isPrimaryPressed = touches.penPressed),
            keyboardModifiers = currentKeyboardModifiers,
            button = if (penButtonChanged) PointerButton.Primary else null,
        )

        // Purge after the dispatch so the JVM saw the released finger one
        // last time with `pressed=false` — same convention as Linux.
        touches.purgeAfterDispatch(phase, id)
    }

    // ── Precision touchpad: pan and pinch ─────────────────────────────────
    //
    // DirectManipulation (#706) and the legacy Ctrl+wheel emulation — see
    // [TaoWindowsTouchpadInput].

    private val touchpad =
        TaoWindowsTouchpadInput(
            object : TaoWindowsTouchpadInput.Target {
                override val scene: ComposeScene? get() = this@TaoComposeSceneHostWindows.scene
                override val scale: Float get() = this@TaoComposeSceneHostWindows.scale
                override val keyboardModifiers: PointerKeyboardModifiers get() = currentKeyboardModifiers

                // The raw position, not the deadband's: the zoom centre.
                override val pointerPosition: Offset get() = Offset(lastPointerX, lastPointerY)

                override fun guard(block: () -> Unit) = exceptionHandler.catchExceptions(block)
            },
            gestureScope,
        )

    /**
     * One step of the window's DirectManipulation viewport (#706). Delivered
     * while the window takes no input too ([inputEnabled] false), so a gesture
     * a modal child interrupts still closes.
     */
    fun onDirectManipulation(
        event: TaoDirectManipulationEvent,
        inputEnabled: Boolean,
    ) {
        if (scene == null) return
        currentKeyboardModifiers = taoKeyboardModifiers(window.modifierState)
        windowInfo.keyboardModifiers = currentKeyboardModifiers
        touchpad.onDirectManipulation(event, inputEnabled)
    }

    /**
     * Forwards one Ctrl+wheel pinch tick (the legacy emulation, or a mouse)
     * as a Compose scale step. [valueFixed] is the normalized wheel delta ×
     * [TRACKPAD_VALUE_SCALE] (positive = zoom in). Only magnify gestures are
     * produced on Windows, so kind/phase/x/y from the shared
     * `onTrackpadGesture` wire are ignored.
     */
    fun onTrackpadGesture(
        @Suppress("UNUSED_PARAMETER") kind: Int,
        @Suppress("UNUSED_PARAMETER") phase: Int,
        @Suppress("UNUSED_PARAMETER") xFixed: Int,
        @Suppress("UNUSED_PARAMETER") yFixed: Int,
        valueFixed: Int,
    ) {
        if (scene == null) return
        currentKeyboardModifiers = taoKeyboardModifiers(window.modifierState)
        windowInfo.keyboardModifiers = currentKeyboardModifiers
        touchpad.onCtrlWheel(valueFixed / TRACKPAD_VALUE_SCALE)
    }

    @OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class)
    private fun launchWindowsOutboundDrag(
        request: dev.nucleusframework.window.tao.dnd.TaoDragAndDropManager.OutboundRequest,
        onCompleted: (androidx.compose.ui.draganddrop.DragAndDropTransferAction?) -> Unit,
    ): Boolean {
        if (!dev.nucleusframework.window.tao.ffi.NativeTaoWindowsDndBridge.isLoaded) return false
        if (hwnd == 0L) return false
        // Defer DoDragDrop by one event-loop iteration (#435). Compose calls
        // this launcher from inside `sendPointerEvent`; entering the modal
        // session here would make every frame painted by [OutboundDragPump]
        // re-enter the scene while that pointer dispatch is still on the
        // stack — a recomposition applied mid-dispatch can detach the node
        // whose pointer-input handler is suspended underneath. Started from
        // the dispatcher's pump instead, the session has no Compose dispatch
        // below it. The mouse button is still down when the block runs one
        // iteration later, so the session starts normally. The *thread* must
        // not change — DoDragDrop takes the mouse capture on the calling
        // thread and only the HWND owner ever sees the mouse-up.
        dev.nucleusframework.window.tao.dispatch.TaoMainDispatcher
            .dispatch(kotlin.coroutines.EmptyCoroutineContext) {
                onCompleted(runWindowsOutboundDrag(request))
            }
        return true
    }

    @OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class)
    private fun runWindowsOutboundDrag(
        request: dev.nucleusframework.window.tao.dnd.TaoDragAndDropManager.OutboundRequest,
    ): androidx.compose.ui.draganddrop.DragAndDropTransferAction? {
        // Re-checked at execution time: the window may have closed between
        // the pointer dispatch that scheduled the session and this tick.
        if (!dev.nucleusframework.window.tao.ffi.NativeTaoWindowsDndBridge.isLoaded) return null
        if (hwnd == 0L) return null
        return dev.nucleusframework.window.tao.dnd.TaoSceneDnD.launchOutboundDrag(
            request = request,
            dropEffectCopy = dev.nucleusframework.window.tao.ffi.NativeTaoWindowsDndBridge.DROP_EFFECT_COPY,
            dropEffectMove = dev.nucleusframework.window.tao.ffi.NativeTaoWindowsDndBridge.DROP_EFFECT_MOVE,
            dropEffectLink = dev.nucleusframework.window.tao.ffi.NativeTaoWindowsDndBridge.DROP_EFFECT_LINK,
        ) { files, text, allowedEffects ->
            // Drop VSync for the session, like the fullscreen transition does
            // (see fullscreenTransitionResized). Frames painted from inside
            // DoDragDrop's modal loop are presented inline on this thread, and
            // this thread is what the OS drag loop — holder of the system-wide
            // mouse capture — is waiting on. A vsync-paced present would park it
            // until the next VBlank on every frame, which is felt as a laggy
            // drag cursor and late drop-target feedback. Interval 0 also
            // replaces the queued frame rather than lining up behind it, so
            // what the user sees during the drag stays current.
            val pacedByVSync = attachmentHandle != 0L
            if (pacedByVSync) setVSyncEnabled(false)
            try {
                dev.nucleusframework.window.tao.ffi.NativeTaoWindowsDndBridge.nativeStartDrag(
                    hwnd = hwnd,
                    files = files,
                    text = text,
                    allowedEffects = allowedEffects,
                    pump = OutboundDragPump(),
                )
            } finally {
                if (pacedByVSync) setVSyncEnabled(true)
                // Unwedge rendering: an invalidation raised during the drag
                // latched `redrawPending` while DoDragDrop's pump ate the
                // matching REDRAW_REQUESTED, which suppresses every later
                // request. See TaoWindow.resetRedrawLatch.
                window.resetRedrawLatch()
            }
        }
    }

    /**
     * Drives the host from inside `DoDragDrop`'s modal loop — see
     * [dev.nucleusframework.window.tao.ffi.NativeTaoWindowsDndBridge.DragPump].
     *
     * No Compose reentrancy (#435): `DoDragDrop` is deferred onto
     * [dev.nucleusframework.window.tao.dispatch.TaoMainDispatcher] by
     * [launchWindowsOutboundDrag], so the modal session starts from a pump
     * tick with no `sendPointerEvent` dispatch below it, and every frame
     * painted here is a plain top-level render.
     *
     * Named class (not a lambda) for GraalVM JNI reachability, same as
     * [InboundDnDCallback].
     */
    private inner class OutboundDragPump :
        dev.nucleusframework.window.tao.ffi.NativeTaoWindowsDndBridge.DragPump {
        // Not a nanoTime sentinel: `System.nanoTime()`'s origin is arbitrary and
        // may be negative, in which case `now - 0L` is below any threshold and
        // the very first frame — and so every frame — would be throttled away,
        // silently restoring the freeze this class exists to fix.
        private var rendered = false
        private var lastRenderNanos = 0L

        override fun pump() {
            // Draining is cheap and never blocks, so it runs on every callback.
            dev.nucleusframework.window.tao.dispatch.TaoMainDispatcher
                .pump()

            // Rendering is not: the present is inline and VSync-paced
            // (eglSwapInterval(1)), so each frame parks this thread until the
            // next VBlank — and this thread is currently holding up the OS drag
            // loop, which owns the mouse capture system-wide. Windows calls
            // QueryContinueDrag on every mouse-move message, well above the
            // display rate, so without this throttle a fast drag would block on
            // VSync several times per frame and visibly lag the drag cursor and
            // the destination's drop feedback.
            val now = System.nanoTime()
            if (rendered && now - lastRenderNanos < MIN_DRAG_FRAME_INTERVAL_NANOS) return
            rendered = true
            lastRenderNanos = now
            onRedrawRequested()
        }
    }

    @OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class)
    private fun registerInboundDnD() {
        if (!dev.nucleusframework.window.tao.ffi.NativeTaoWindowsDndBridge.isLoaded) {
            dev.nucleusframework.window.tao.TaoDnDDiagnostics.log(
                "windows DnD lib not loaded — inbound disabled",
            )
            return
        }
        val callback = InboundDnDCallback()
        val rc =
            dev.nucleusframework.window.tao.ffi.NativeTaoWindowsDndBridge
                .nativeRegister(hwnd, callback)
        dev.nucleusframework.window.tao.TaoDnDDiagnostics
            .log("RegisterDragDrop rc=$rc")
    }

    /**
     * Named (non-anonymous) callback class so GraalVM JNI reachability metadata
     * can register it explicitly. Anonymous classes inheriting JNI-accessible
     * interface methods aren't picked up by `GetMethodID` under native-image.
     */
    @OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class)
    private inner class InboundDnDCallback :
        dev.nucleusframework.window.tao.ffi.NativeTaoWindowsDndBridge.Callback {
        private fun node() = window.inboundDragAndDropNode?.invoke()

        private val dnd =
            dev.nucleusframework.window.tao.dnd.TaoSceneDnD
                .InboundState()

        override fun onDragData(
            hwnd: Long,
            files: Array<String>?,
            text: String?,
            uris: Array<String>?,
        ) {
            dnd.onDragData(
                dev.nucleusframework.window.tao.dnd.TaoSceneDnD
                    .inboundPayload(files = files, text = text, uris = uris),
            )
        }

        override fun onDragEnter(
            hwnd: Long,
            x: Int,
            y: Int,
            keyState: Int,
            hasData: Boolean,
        ): Int {
            dev.nucleusframework.window.tao.TaoDnDDiagnostics.log(
                "onDragEnter x=$x y=$y hasData=$hasData",
            )
            if (!hasData) {
                return dev.nucleusframework.window.tao.ffi.NativeTaoWindowsDndBridge.DROP_EFFECT_NONE
            }
            return if (dnd
                    .onDragEnter(node = node(), x = x, y = y)
            ) {
                dev.nucleusframework.window.tao.ffi.NativeTaoWindowsDndBridge.DROP_EFFECT_COPY
            } else {
                dev.nucleusframework.window.tao.ffi.NativeTaoWindowsDndBridge.DROP_EFFECT_NONE
            }
        }

        override fun onDragOver(
            hwnd: Long,
            x: Int,
            y: Int,
            keyState: Int,
            hasData: Boolean,
        ): Int =
            if (dnd
                    .onDragOver(node = node(), x = x, y = y)
            ) {
                dev.nucleusframework.window.tao.ffi.NativeTaoWindowsDndBridge.DROP_EFFECT_COPY
            } else {
                dev.nucleusframework.window.tao.ffi.NativeTaoWindowsDndBridge.DROP_EFFECT_NONE
            }

        override fun onDragLeave(hwnd: Long) {
            dev.nucleusframework.window.tao.TaoDnDDiagnostics
                .log("onDragLeave")
            dnd
                .onDragLeave(node())
        }

        override fun onDrop(
            hwnd: Long,
            x: Int,
            y: Int,
            keyState: Int,
            files: Array<String>?,
            text: String?,
            uris: Array<String>?,
        ): Int {
            dev.nucleusframework.window.tao.TaoDnDDiagnostics.log(
                "onDrop x=$x y=$y files=${files?.size ?: 0} text=${text != null} uris=${uris?.size ?: 0}",
            )
            return if (dnd
                    .onDrop(
                        node(),
                        x,
                        y,
                        dev.nucleusframework.window.tao.dnd.TaoSceneDnD
                            .inboundPayload(files = files, text = text, uris = uris),
                    )
            ) {
                dev.nucleusframework.window.tao.ffi.NativeTaoWindowsDndBridge.DROP_EFFECT_COPY
            } else {
                dev.nucleusframework.window.tao.ffi.NativeTaoWindowsDndBridge.DROP_EFFECT_NONE
            }
        }
    }

    // Guarded like AWT's `ComposeSceneMediator.setContent`: the first
    // composition runs inside this call, so content that throws while mounting
    // must reach the window's handler instead of unwinding into the Tao loop.
    fun setContent(content: @Composable () -> Unit) =
        exceptionHandler.catchExceptions {
            scene?.setContent {
                val fm = androidx.compose.ui.platform.LocalFocusManager.current
                androidx.compose.runtime.SideEffect { capturedFocusManager = fm }
                // Stock Compose Desktop Windows wheel behavior; only the
                // lines-per-notch factor is reapplied (see TaoWindowsScrollConfig).
                ProvideTaoWindowsScrollConfig {
                    TaoTextToolbarHost(textToolbar) {
                        CompositionLocalProvider(
                            LocalDensity provides Density(scaleState.value),
                        ) {
                            content()
                        }
                    }
                }
            }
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

    /**
     * Fullscreen-toggle pre-layout: measures + lays out the scene at the
     * TARGET client size WITHOUT presenting anything — the draw goes into a
     * throwaway recording canvas. Called before the toggle's geometry
     * change so the synchronous WM_WINDOWPOSCHANGED prepare (see
     * [NativeTaoWindowsDecoBridge.onFullscreenSizeChanged]) only has to
     * re-draw an already-laid-out scene, which keeps it within the geometry
     * change instead of leaving DWM a stale frame to composite. The Windows
     * analog of the macOS `windowWillEnterFullScreen:` prepare (issue 413).
     */
    fun fullscreenPreLayout(
        targetWidthPx: Int,
        targetHeightPx: Int,
    ) {
        val bundle = sceneBundle ?: return
        if (targetWidthPx <= 0 || targetHeightPx <= 0) return
        bundle.scene.size = IntSize(targetWidthPx, targetHeightPx)
        // Apply pending snapshot writes (the chrome flip pushed just before
        // this call) so the warmed layout already has the right chrome.
        flushingDispatcher.drain()
        recordSceneToPicture(bundle, targetWidthPx, targetHeightPx).close()
    }

    /**
     * The fullscreen-transition render (invoked synchronously from the deco
     * WndProc's WM_WINDOWPOSCHANGED). Presents at swap interval 0: a
     * vsync-paced present would line up BEHIND the frames already queued in
     * the flip-model swapchain, reaching the screen 1-3 vblanks after the
     * geometry change no matter how early it was rendered — an interval-0
     * present replaces the queued frame instead.
     */
    fun fullscreenTransitionResized(
        widthPxNew: Int,
        heightPxNew: Int,
    ) {
        if (attachmentHandle == 0L) {
            onResized(widthPxNew, heightPxNew)
            return
        }
        setVSyncEnabled(false)
        try {
            if (widthPxNew != widthPx || heightPxNew != heightPx) {
                // Resize the child + immediately present a themed clear:
                // DWM sees the HWND resize right away but the resized
                // swapchain's first buffer only lands at the next present —
                // a composition falling into that gap otherwise shows an
                // uninitialized black buffer (captured on the exit path).
                // The sub-ms clear shrinks the gap and colours it.
                NativeTaoGlBridge.nativeResize(attachmentHandle, widthPxNew, heightPxNew, scale)
                NativeTaoGlBridge.nativeClearPresent(attachmentHandle, resolveClientClearArgb())
                // The buffer no longer holds the last frame (#755).
                fullRepaintPending = true
                pendingPresentDamage = null
                // Raw GL clear-color/scissor calls happened behind Skia's
                // state cache; resync before the Skia render below.
                directContext?.resetGLAll()
            }
            onResized(widthPxNew, heightPxNew)
        } finally {
            setVSyncEnabled(true)
        }
    }

    /**
     * Swap interval as this host last set it — `true` = 1 (pace on the
     * display refresh), `false` = 0 (present immediately, replacing a queued
     * frame). Starts at ANGLE's default of 1; the modal resize/move loop, the
     * outbound drag session and the fullscreen transition drop it for their
     * duration.
     */
    private var vsyncEnabled = true

    private fun setVSyncEnabled(enabled: Boolean) {
        vsyncEnabled = enabled
        NativeTaoGlBridge.nativeSetVSyncEnabled(attachmentHandle, enabled)
    }

    fun onResized(
        widthPxNew: Int,
        heightPxNew: Int,
    ) {
        // Win32 emits WM_SIZE/SIZE_MINIMIZED as 0x0. Keep the last real
        // ComposeScene size so taskbar previews and restore do not collapse.
        if (widthPxNew <= 0 || heightPxNew <= 0) return
        if (widthPxNew == widthPx && heightPxNew == heightPx) return
        widthPx = widthPxNew
        heightPx = heightPxNew
        if (resizeLoopActive) resizeLoopResized = true
        nativeViewBlending.syncFrame()
        // The GL surface child + ComposeScene size are pushed in
        // onRedrawRequested (see the pendingResizeApply block there), so a
        // throttled or async paint always renders the freshest size and keeps
        // the surface resize + present atomic (no black edge).
        pendingResizeApply = true

        // Every size change renders + presents inline, in the dispatch that
        // carried it — NEVER skip or coalesce a frame here. DWM registers the
        // HWND resize at once and, until the next present, composites the
        // previous frame over the new client area. In the OS modal
        // resize/move loop (swap interval 0, see onResizeLoopChanged) a frame
        // left to the async redraw shows as the window trembling — the
        // Windows twin of the macOS live-resize tremble (#476); for a
        // programmatic resize it is one stale step of a `WindowState.size`
        // animation or of a maximize (#576). Rendering inline is atomic
        // instead: the geometry cannot advance while we paint (the modal loop
        // is parked on this very call; a programmatic SetWindowPos has
        // returned), so each presented frame matches the window bounds
        // exactly. The memory cost of the unpaced modal-loop render (the #347
        // native-image leak) is bounded by the per-flush 256 MiB cache budget
        // plus a periodic purge of the per-size GPU scratch accumulated by the
        // drag; the drag-end path in onResizeLoopChanged reclaims the rest.
        if (resizeLoopActive) {
            val now = System.nanoTime()
            if (now - lastResizePurgeNs >= GPU_RESIZE_PURGE_INTERVAL_NS) {
                lastResizePurgeNs = now
                purgeGpuResourceCache()
            }
        }
        // Outside the modal loop the resize is programmatic and the render
        // loop is running alongside — see [renderFrame] for why this frame
        // must neither park on VSync nor advance the frame clock.
        renderFrame(sameTurnResize = !resizeLoopActive)
    }

    /**
     * Frees the GPU resource cache synchronously: toggling the limit to 0 runs
     * Skia's `purgeAsNeeded` inline, releasing every unlocked resource, and
     * restoring the budget lets the next frame re-mint only what it needs.
     *
     * The purge issues `glDelete*`, so it MUST run with **this** host's ES
     * context current. Both callers sit on the resize path, where a sibling
     * host (a second `DecoratedWindow`, a `DecoratedDialog`) can have left its
     * own context bound after painting a frame of its own between two of our
     * WM_SIZEs — the modal size/move loop pumps the whole thread's messages,
     * so the sibling's WM_PAINT is dispatched in the middle of our drag.
     * Purging against that foreign context deletes ids in the *sibling's*
     * namespace (the two contexts are unshared, so both number their objects
     * from 1 and the ids collide wholesale): its live textures die while our
     * own are merely leaked. Skia keeps believing the sibling's glyph atlas is
     * resident, so that window goes on drawing geometry but loses every glyph
     * and icon — the parent window blanking behind a fast child resize (#514).
     *
     * Same foreign-context hazard the make-current in [detach] guards against.
     */
    private fun purgeGpuResourceCache() {
        val ctx = directContext ?: return
        if (attachmentHandle != 0L) NativeTaoGlBridge.nativeMakeCurrent(attachmentHandle)
        ctx.resourceCacheLimit = 0
        ctx.resourceCacheLimit = GPU_RESOURCE_CACHE_LIMIT_BYTES
    }

    /**
     * Enter/leave the OS modal resize/move loop (WM_ENTERSIZEMOVE /
     * WM_EXITSIZEMOVE). VSync is dropped for the whole loop, exactly like the
     * outbound-drag session ([launchWindowsOutboundDrag]): the per-WM_SIZE
     * present runs inline on this thread, and this thread is what the modal
     * size loop — holder of the mouse capture — is waiting on. A vsync-paced
     * present parks the WndProc until the next VBlank on every frame, so the
     * content visibly trails the border drag, worst on low-refresh displays
     * (#477, 60 Hz). Interval 0 also replaces the queued frame instead of
     * lining up behind it, keeping what the user sees current.
     *
     * The native-image RSS leak that once motivated keeping VSync on (an
     * unpaced loop minted a fresh BackendRenderTarget + Surface per size,
     * whose Skia GPU scratch and Compose layer backings only a GC reclaims)
     * is instead contained by the per-flush 256 MiB cache budget, a periodic
     * in-drag purge (see [onResized]), and the drag-end purge + GC nudge
     * below — bounding the accumulation, not blocking the modal loop, is
     * what that fix actually required. Every WM_SIZE is resized and painted
     * atomically, inline; skipping/coalescing frames instead lets the scene
     * geometry advance while the ANGLE child surface holds an older frame,
     * which DWM composites as trembling (the #476 macOS artifact, on Windows).
     */
    fun onResizeLoopChanged(active: Boolean) {
        if (attachmentHandle == 0L) return
        resizeLoopActive = active
        resizeLoopResized = false
        if (active) {
            // Keep VSync when the scene composites a TextureView or holds a
            // TaoGpuRenderContext consumer (#484). With interval 0 and no
            // other pacer, their `withFrameNanos`-driven producers re-enter
            // the render path at event-pump speed for the whole drag
            // (~1300 fps observed) — VSync is the only pacer available
            // inside the modal loop, so such a window trades the #477
            // border-drag responsiveness for a display-paced frame clock.
            // Windows without frame-paced GPU content keep the interval-0
            // regime and its resize behavior unchanged.
            val framePacedContent =
                directContext?.let {
                    hasWindowsTextureImports(it) ||
                        dev.nucleusframework.window.tao.TaoGpuRenderContextConsumers
                            .isActive(it)
                } == true
            if (!framePacedContent) {
                setVSyncEnabled(false)
            }
        } else {
            setVSyncEnabled(true)
            // Paint the settled size once more so the first steady-state frame
            // is already vsync-paced and current.
            pendingResizeApply = true
            onRedrawRequested()
            // Reclaim the per-size scratch (stencil/render-target attachments)
            // accumulated across the drag; the next frame re-mints only what
            // the final size needs. Without this the drag's peak footprint is
            // released only by a later GC.
            purgeGpuResourceCache()
            // The purge above only frees Skia's GPU cache. Every remeasure of
            // the drag also minted Compose layers/pictures whose native Skia
            // memory is released by the skiko Cleaner only after a GC — and a
            // static scene allocates nothing after the drag, so no GC ever
            // comes and the drag's peak footprint stays resident. Nudge one
            // collection here so the Cleaner can run; bounded to drag end.
            @Suppress("ExplicitGarbageCollectionCall")
            System.gc()
        }
    }

    fun onScaleFactorChanged(newScale: Float) {
        if (newScale == scale) return
        scale = newScale
        scaleState.value = newScale
        scene?.density = Density(scale)
        NativeTaoGlBridge.nativeResize(attachmentHandle, widthPx, heightPx, scale)
        // Re-publish title-bar height in physical pixels so the deco WndProc
        // keeps its hit-test caption zone in sync after a DPI change.
        NativeTaoWindowsDecoBridge.nativeSetTitleBarHeight(
            hwnd,
            (titleBarHeightDpState.value * scale).toInt(),
        )
        updateWindowInfoSize()
        window.requestRedraw()
    }

    /**
     * Reclaims the GPU resource cache when the window is minimized (#638) —
     * the at-rest moment: nothing is visible, and the re-mint is paid by the
     * restore frame, which redraws everything anyway. The resize purges above
     * only ever run on the drag path, so a cache an animation filled would
     * otherwise stay at its high-water mark for the life of the process.
     *
     * Rendering is inline on this thread, so making this host's context
     * current is all the context discipline needed. Skipped under a live
     * [dev.nucleusframework.window.tao.TaoGpuRenderContextConsumers] consumer
     * (#478), whose renderer must not lose its cache mid-frame.
     */
    fun onMinimizedChanged(minimized: Boolean) {
        architectureComponents.onMinimizedChanged(minimized)
        if (minimized) purgeGpuResourceCacheAtRest()
    }

    /** [onMinimizedChanged]'s purge, also [restReclaimer]'s. Always `true`: nothing to retry. */
    private fun purgeGpuResourceCacheAtRest(): Boolean {
        val ctx = directContext ?: return true
        if (dev.nucleusframework.window.tao.TaoGpuRenderContextConsumers
                .isActive(ctx)
        ) {
            return true
        }
        // Same foreign-context hazard as [purgeGpuResourceCache] (#514).
        if (attachmentHandle != 0L) NativeTaoGlBridge.nativeMakeCurrent(attachmentHandle)
        ctx.purgeAtRest()
        return true
    }

    fun onFocusChanged(focused: Boolean) {
        // Win32 focus moving to an embedded child (a `NativeView`, WebView2)
        // reaches Tao as the main HWND losing it, but the window is still the
        // one the user is working in. Telling the scene otherwise puts its
        // focus system to sleep: carets stop, `clearFocus` stops taking, and
        // anything reading `LocalWindowInfo.isWindowFocused` goes inactive
        // under the user's hands. `DecoratedWindow` keeps its chrome active
        // through the same question.
        windowInfo.isWindowFocused = focused || isFocusInsideWindowTree()
        architectureComponents.onFocusChanged(windowInfo.isWindowFocused)
    }

    /** Whether Win32 keyboard focus is on this window or on something it contains. */
    private fun isFocusInsideWindowTree(): Boolean {
        if (hwnd == 0L) return false
        if (!dev.nucleusframework.window.tao.ffi.NativeTaoWindowsNativeViewBridge.isLoaded) return false
        return dev.nucleusframework.window.tao.ffi.NativeTaoWindowsNativeViewBridge
            .nativeIsFocusInTree(hwnd)
    }

    private fun updateWindowInfoSize() {
        windowInfo.containerSize = IntSize(widthPx, heightPx)
        if (scale > 0f) {
            val dpW = (widthPx / scale)
            val dpH = (heightPx / scale)
            windowInfo.containerDpSize = DpSize(dpW.dp, dpH.dp)
        }
    }

    /**
     * One-shot present override, armed by [TaoWindow.showHook]: the redraw
     * following a show must swap even when the scene is clean, because DWM
     * does not reliably retain a pre-show present once ShowWindow composites
     * the window (see the matching re-request in event_loop.rs).
     */
    private var forcePresentOnce = true

    /**
     * Forces the next present, and one more [SHOW_CONFIRM_PRESENT_MILLIS]
     * later. A window shown while another one is being destroyed can have both
     * its pre-show and its post-show presents dropped by DWM, and with a clean
     * scene nothing else ever comes: a transparent window stayed blank (the
     * `transparent window still shows what is behind it` headful case, run
     * after another case). At most one extra frame per show: a re-arm (the
     * attach, then the show) replaces the pending confirmation.
     */
    private fun armShowPresents() {
        forcePresentOnce = true
        showConfirmJob?.cancel()
        showConfirmJob =
            gestureScope.launch {
                delay(SHOW_CONFIRM_PRESENT_MILLIS)
                forcePresentOnce = true
                window.requestRedraw()
            }
    }

    /** The pending confirmation present of [armShowPresents]. */
    private var showConfirmJob: Job? = null

    /**
     * The clear colour of the last presented frame. The resolved clear
     * (backdrop tint / transparency / themed background) is read outside the
     * composition, so a change never raises a scene invalidation — compare it
     * here so a tint or transparency flip still reaches the screen.
     */
    private var lastPresentedClearArgb: Int? = null

    /** Timestamp the frame clock last advanced to — see [renderFrame]. */
    private var lastFrameClockNanos = 0L

    /**
     * The frame clock's timestamp for this frame: frozen for a same-turn
     * resize frame, and in the OS modal size/move loop until its next advance
     * is due (see [renderFrame] and [heldInModalLoop]).
     */
    private fun frameClockNanos(sameTurnResize: Boolean): Long {
        val now = System.nanoTime()
        val frozen =
            lastFrameClockNanos != 0L &&
                (sameTurnResize || resizeLoopActive && now < modalLoopClockDueNanos())
        if (frozen) return lastFrameClockNanos
        lastFrameClockNanos = now
        return now
    }

    /**
     * When the frame clock may advance again inside the OS modal size/move
     * loop: three quarters of a display period after its last advance, so a
     * frame woken at the next composition always advances it, while frames at
     * the pump's or the mouse's rate are held to about the display's.
     */
    private fun modalLoopClockDueNanos(): Long = lastFrameClockNanos + presentPeriodNs * 3 / 4

    /** A wake-up for the end of a modal-loop hold is already pending ([heldInModalLoop]). */
    private val modalLoopWakePending = AtomicBoolean(false)

    /**
     * Inside the OS modal size/move loop, holds a frame that carries no size
     * until the frame clock may advance again, and asks for the next frame at
     * the next DWM composition (#484). Returns true when held.
     *
     * The loop presents at swap interval 0 (see [onResizeLoopChanged]), and an
     * interval-1 present does not block from inside it either, so nothing else
     * paces a frame the scene asks for itself: an animation's `withFrameNanos`
     * resumed, invalidated and asked for the next frame as fast as the modal
     * pump turned — over 2000 frames a second on a 90 Hz display, through a
     * move as much as a resize. A WM_SIZE frame is never held (it must paint
     * inline, #477); it advances the clock only when that is due
     * ([frameClockNanos]), so an animation moves on at the display's rate
     * whatever the mouse's.
     */
    private fun heldInModalLoop(): Boolean {
        if (!resizeLoopActive || pendingResizeApply || forcePresentOnce || lastFrameClockNanos == 0L) return false
        val due = modalLoopClockDueNanos()
        if (System.nanoTime() >= due) return false
        if (modalLoopWakePending.compareAndSet(false, true)) {
            WindowsCompositionWaker.wake(due) {
                modalLoopWakePending.set(false)
                window.requestRedraw()
            }
        }
        return true
    }

    /** The present decision of [renderFrame] — see the comment block above its call site. */
    private fun mustPresent(
        visualFrame: Boolean,
        resizeApplied: Boolean,
        clearArgb: Int,
    ): Boolean =
        visualFrame ||
            resizeApplied ||
            // A pure move loop presents clean frames no more than outside it:
            // dragging a window whose edge was clipped by the desktop makes
            // Windows send WM_PAINT for every strip it brings into view, and
            // presenting each of those clean frames held the drag to the swap
            // and the mirror copy (OffScreenPresentHeadfulCases).
            resizeLoopActive &&
            resizeLoopResized ||
            forcePresentOnce ||
            lastPresentedClearArgb != clearArgb

    /**
     * Swaps the host surface; [unpaced] presents at interval 0 for this one
     * swap (see [renderFrame]). A [damage] presents only that rectangle
     * (#755); `null` presents everything.
     */
    private fun present(
        unpaced: Boolean,
        damage: IntRect?,
    ): Boolean {
        if (unpaced) NativeTaoGlBridge.nativeSetVSyncEnabled(attachmentHandle, false)
        val result =
            try {
                if (damage != null) {
                    val rect = PartialRedraw.eglRects(damage.orAPixel(), heightPx)
                    NativeTaoGlBridge.nativePresentWithDamage(attachmentHandle, rect[0], rect[1], rect[2], rect[3])
                } else {
                    NativeTaoGlBridge.nativePresent(attachmentHandle)
                }
            } finally {
                if (unpaced) NativeTaoGlBridge.nativeSetVSyncEnabled(attachmentHandle, true)
            }
        if (!acceptEglResult(result)) return false
        pendingPresentDamage = IntRect.Zero
        notePresented(paced = vsyncEnabled && !unpaced)
        TaoPresentDiagnostics.record(window.handle, IntSize(widthPx, heightPx))
        if (mirrorEnabled) {
            TaoPresentDiagnostics.recordMirror(
                window.handle,
                NativeTaoGlBridge.nativeHasMirror(attachmentHandle),
            )
        }
        return true
    }

    private fun acceptEglResult(result: Int): Boolean {
        if (result == NativeTaoGlBridge.EGL_CONTEXT_LOST && !graphicsDeviceLost) {
            graphicsDeviceLost = true
            TaoMainDispatcher.dispatch(EmptyCoroutineContext) {
                if (graphicsDeviceLost && !recoveryPending && !TaoApplication.graphicsRecoveryFailed) recoverDisplay()
            }
        }
        return result == NativeTaoGlBridge.EGL_SUCCESS
    }

    /** Partial redraw (#755): one frame's buffer age and damage — on a preserved surface, what it repaints. */
    private class PartialFrame(
        /** See [partialRedrawBufferAge]. */
        val bufferAge: Int,
    ) {
        /** What changed since the previous frame; `null` = unknown, the frame repaints in full. */
        var frameDamage: IntRect? = null

        /** What [PartialRedraw.drawDebugTint] flashes: what changed, `null` for everything. */
        var tintDamage: IntRect? = null
    }

    /** The surface presents no sub-rectangle or keeps no previous frame: the tracker is not walked. */
    private var partialSurfaceUnsupported = false

    /** The next frame repaints in full whatever its damage: the buffer was drawn behind our back. */
    private var fullRepaintPending = false

    /**
     * What the buffer gained since the last present (#755) — the rectangle the
     * next one must copy; `null` for the whole buffer.
     */
    private var pendingPresentDamage: IntRect? = null

    /** [partialRedrawFrameKey] of the previous frame. */
    private var lastPartialFrameKey = 0L

    /** `nucleus.tao.partialRedraw.debug`: what [lastPartialFrameKey] was made of. */
    private var lastFrameKeyParts = ""

    /**
     * When the previous frame presented nothing (#755), the earliest time the
     * next may render — the pacing its VSync-paced swap would otherwise have
     * given. 0 = none.
     */
    private var idleFrameDeadlineNs = 0L

    /** A wake-up for the end of the idle hold is already scheduled. */
    private var idleWakeScheduled = false

    /** The display's frame period, as measured between back-to-back paced presents (read by [requestFrame] too). */
    @Volatile private var presentPeriodNs = DEFAULT_PRESENT_PERIOD_NS

    /** When the last present returned. */
    private var lastPresentDoneNs = 0L

    /** An idle frame went unpresented since the last present: the next interval is no period. */
    private var idleSincePresent = false

    /** Alternates the `nucleus.tao.partialRedraw.tint` colour. */
    private var partialDebugFrame = 0

    /** `nucleus.tao.partialRedraw.debug`: repaint statistics, logged every few seconds. */
    private val partialStats = PartialRedrawStats()

    /** Last reason logged by [logFullFrameReason]. */
    private var lastFullFrameReason: String? = ""

    /**
     * Age of the back buffer for a partial frame (#755): 1 — ANGLE's
     * preserved surface always holds the previous frame — or -1 when this
     * frame repaints in full: partial redraw off or unsupported, or a frame
     * at a new size (a resize apply, a same-turn resize, the modal size/move
     * loop).
     */
    private fun partialRedrawBufferAge(
        resizeApplied: Boolean,
        sameTurnResize: Boolean,
    ): Int {
        if (!PartialRedraw.enabled || partialSurfaceUnsupported) return -1
        if (resizeApplied || sameTurnResize || resizeLoopActive) return -1
        val age = NativeTaoGlBridge.nativeBufferAge(attachmentHandle)
        if (age < 0) partialSurfaceUnsupported = true
        return age
    }

    /**
     * Puts this host's context and window surface back if anything else is
     * current, mid-frame. Composition and draw run code that is not ours — a
     * `TextureView` producer creating its textures under its own context, an
     * interop library — and one that leaves another context, or none, current
     * sends the rest of the frame nowhere without Skia noticing: its texture
     * uploads are lost while its bookkeeping records them, so recycled textures
     * and glyph atlas pages keep their old pixels and the window shows wrong or
     * missing icons and glyphs until the cache is purged. Skia's GL state cache
     * is reset too, since its calls in between went elsewhere.
     */
    private fun ensureHostCurrent(ctx: DirectContext) {
        if (attachmentHandle == 0L || !NativeTaoGlBridge.nativeEnsureCurrent(attachmentHandle)) return
        ctx.resetGLAll()
    }

    /**
     * Clears, draws the scene into [surface] — only [PartialFrame.frameDamage]
     * of it when the frame can be partial (#755) — and fills in [partial].
     */
    @Suppress("LongParameterList")
    private fun drawFrame(
        ctx: DirectContext,
        bundle: TaoSceneBundle,
        surface: org.jetbrains.skia.Surface,
        partial: PartialFrame,
        clearArgb: Int,
        now: Long,
    ) {
        val canvas = surface.canvas
        var cleared = false
        // Verifying, the scene is recorded once and that recording is drawn
        // both here and into the full reference — the same frame, by
        // construction (see the Linux host).
        val verifyRecorder = if (PartialRedraw.verify) org.jetbrains.skia.PictureRecorder() else null
        val sceneCanvas =
            verifyRecorder?.beginRecording(Rect.makeWH(widthPx.toFloat(), heightPx.toFloat())) ?: canvas
        bundle.render(sceneCanvas, now) { _ ->
            ensureHostCurrent(ctx)
            resolvePartialFrame(bundle, partial, clearArgb)
            canvas.save()
            partial.frameDamage?.let { canvas.clipRect(it.toSkiaRect()) }
            // Clear to the resolved title-bar background (pushed by `TitleBar`
            // via [LocalRequestedClearColor]) so a Compose region without an
            // explicit background matches the chrome color — aligned with the
            // macOS / Linux Tao hosts and the AWT backends.
            // Backdrop mode: tint over the DWM material (0 = raw material).
            // Fully transparent without a backdrop: use the resolved clear
            // colour (alpha-0 by default, or a semi-transparent WindowBackground).
            // Opaque windows: themed clear as usual.
            canvas.clear(clearArgb)
            cleared = true
        }
        if (!cleared) {
            // The frame failed before drawing: present it cleared, as before.
            canvas.save()
            canvas.clear(clearArgb)
            partial.frameDamage = null
        }
        val verifyPicture = verifyRecorder?.finishRecordingAsPicture()
        verifyRecorder?.close()
        verifyPicture?.let { canvas.drawPicture(it) }
        if (PartialRedraw.debugTint && partial.tintDamage?.isEmpty != true) {
            PartialRedraw.drawDebugTint(canvas, partial.tintDamage, widthPx, heightPx, partialDebugFrame++)
        }
        canvas.restore()
        verifyPicture?.let {
            verifyPartialFrame(ctx, it, surface, partial.frameDamage, clearArgb)
            it.close()
        }
    }

    /**
     * [drawFrame]'s `beforeDraw`: asks the tracker for the frame's damage —
     * on every frame while the surface supports partial redraw, since the
     * tracker compares each frame with the one before — and keeps it only
     * when nothing outside the scene changed the frame's pixels.
     */
    private fun resolvePartialFrame(
        bundle: TaoSceneBundle,
        partial: PartialFrame,
        clearArgb: Int,
    ) {
        val damage =
            if (PartialRedraw.enabled && !partialSurfaceUnsupported) bundle.frameDamage(widthPx, heightPx) else null
        // Read once the scene has composed: the TitleBar sets the clear
        // colour and a dialog its scrim during composition.
        val frameKey = partialRedrawFrameKey(clearArgb)
        // A repaint covering most of the window costs more than a full one.
        partial.frameDamage =
            if (partial.bufferAge >= 0 && frameKey == lastPartialFrameKey && !fullRepaintPending) {
                damage?.takeUnless { it.coversMostOf(widthPx, heightPx) }
            } else {
                null
            }
        if (PartialRedraw.debug) {
            logFullFrameReason(bundle, partial.bufferAge, damage, frameKey, clearArgb)
            partialStats
                .frame(partial.frameDamage, widthPx * heightPx, bundle.damageSources, partial.bufferAge)
                ?.let { windowsHostLogger.info(it) }
        }
        partial.tintDamage = partial.frameDamage
        partial.frameDamage = PartialRedraw.debugRepaint(partial.frameDamage)
        lastPartialFrameKey = frameKey
        fullRepaintPending = false
    }

    /**
     * Everything outside the scene that shapes a frame's pixels (#755): size,
     * clear colour, the surface's transparency (it decides LCD text) and the
     * popup scrims painted over the content (uniform, so a partial frame
     * re-dims exactly what it repaints). A frame whose key differs from the
     * previous one repaints in full.
     */
    private fun partialRedrawFrameKey(clearArgb: Int): Long {
        var key = widthPx.toLong() shl 32 or (heightPx.toLong() and 0xFFFFFFFFL)
        key = key * 31 + clearArgb
        key = key * 31 + if (fullyTransparent || transparentBackgroundState.value) 1 else 0
        key = key * 31 + popupScrims.all().hashCode()
        return key
    }

    /**
     * A frame following one that presented nothing waits for the display's
     * rhythm (#755) — unless it carries a size, or must present.
     */
    private fun heldAfterIdleFrame(sameTurnResize: Boolean): Boolean =
        !sameTurnResize && !pendingResizeApply && !resizeLoopActive && !forcePresentOnce && heldByIdleFramePacing()

    /**
     * [renderFrame]'s present decision with partial redraw (#755): calls
     * [present] with the rectangle to present — `null` for everything — or
     * presents nothing when nothing changed on screen. A [forced] present
     * (first after show, resize, clear change) is whole: DWM may hold nothing
     * of the window to patch. Returns whether it presented.
     */
    private inline fun presentFrame(
        partial: PartialFrame,
        visualFrame: Boolean,
        forced: Boolean,
        present: (damage: IntRect?) -> Boolean,
    ): Boolean {
        // What the buffer gained since the last present, `null` for anything
        // unknown — a full frame, even one left unpresented, may have changed
        // every pixel.
        val unpresented = pendingPresentDamage?.let { pending -> partial.frameDamage?.let(pending::union) }
        pendingPresentDamage = unpresented
        if (!forced && unpresented?.isIdle() == true) {
            // Nothing changed on screen since the last present — an animation
            // clipped away, a recomposition that drew nothing new. Presenting
            // would only wake DWM for an identical picture; the next frame is
            // held to the display's rhythm instead.
            if (visualFrame) {
                idleFrameDeadlineNs = System.nanoTime() + presentPeriodNs
                idleSincePresent = true
            }
            return false
        }
        if (!forced && !visualFrame && unpresented == null) return false
        forcePresentOnce = false
        return present(if (forced) null else unpresented)
    }

    /**
     * The previous frame changed nothing on screen and presented nothing
     * (#755), so no VSync-paced swap paces this one: holds it to the display's
     * rhythm, re-arming the redraw for when it is due. Returns true when held.
     */
    private fun heldByIdleFramePacing(): Boolean {
        if (idleFrameDeadlineNs != 0L) {
            val wait = idleFrameDeadlineNs - System.nanoTime()
            if (wait > 0L) {
                // One wake-up per hold, cleared below once the deadline passed.
                if (!idleWakeScheduled) {
                    idleWakeScheduled = true
                    DelayScheduler.schedule({ window.requestRedraw() }, wait, TimeUnit.NANOSECONDS)
                }
                return true
            }
        }
        idleFrameDeadlineNs = 0L
        idleWakeScheduled = false
        return false
    }

    /**
     * After a present: back-to-back VSync-paced presents are one display
     * frame apart, which is what an idle frame waits (#755).
     */
    private fun notePresented(paced: Boolean) {
        val now = System.nanoTime()
        val interval = now - lastPresentDoneNs
        lastPresentDoneNs = now
        // An idle frame in between makes the interval several periods long:
        // averaging it would stretch every later idle hold.
        val consecutive = paced && !idleSincePresent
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
        clearArgb: Int,
    ) {
        val keyParts =
            "${widthPx}x$heightPx, clear #${Integer.toHexString(clearArgb)}, " +
                "transparent ${fullyTransparent || transparentBackgroundState.value}, scrims ${popupScrims.all()}"
        val keyChange = "size, clear colour, transparency or scrims changed ($lastFrameKeyParts -> $keyParts)"
        lastFrameKeyParts = keyParts
        val reason =
            when {
                !PartialRedraw.enabled -> "partial redraw disabled"
                partialSurfaceUnsupported -> "the surface presents no sub-rectangle (no EGL_NV_post_sub_buffer)"
                bufferAge < 0 -> "resizing"
                damage == null -> bundle.fullFrameReason
                frameKey != lastPartialFrameKey -> keyChange
                fullRepaintPending -> "the buffer was drawn outside the scene"
                damage.coversMostOf(widthPx, heightPx) -> "the damage covers most of the window"
                else -> null
            }
        if (reason != lastFullFrameReason) {
            lastFullFrameReason = reason
            windowsHostLogger.info("Partial redraw: ${reason?.let { "full frames — $it" } ?: "partial frames"}")
        }
    }

    /**
     * `-Dnucleus.tao.partialRedraw.verify=true`: draws the frame's recording
     * again, in full, into an offscreen surface and compares it with the
     * partial frame pixel for pixel. The window surface is ANGLE's offscreen
     * texture, which holds the previous frame plus [repaint]: any damage the
     * tracker missed shows up as a difference.
     */
    private fun verifyPartialFrame(
        ctx: DirectContext,
        scene: org.jetbrains.skia.Picture,
        surface: org.jetbrains.skia.Surface,
        repaint: IntRect?,
        clearArgb: Int,
    ) {
        val width = surface.width
        val height = surface.height
        val info =
            org.jetbrains.skia.ImageInfo
                .makeN32Premul(width, height)
        // Same surface props as the window's: LCD text renders differently.
        val reference =
            org.jetbrains.skia.Surface.makeRenderTarget(
                ctx,
                false,
                info,
                0,
                SurfaceOrigin.BOTTOM_LEFT,
                lcdSurfaceProps(fullyTransparent || transparentBackgroundState.value),
            ) ?: return
        try {
            reference.canvas.clear(clearArgb)
            reference.canvas.drawPicture(scene)
            val partialPixels =
                org.jetbrains.skia
                    .Bitmap()
                    .apply { allocPixels(info) }
            val fullPixels =
                org.jetbrains.skia
                    .Bitmap()
                    .apply { allocPixels(info) }
            if (surface.readPixels(partialPixels, 0, 0) && reference.readPixels(fullPixels, 0, 0)) {
                PartialRedrawVerifier.compare(partialPixels, fullPixels, repaint)
            }
            partialPixels.close()
            fullPixels.close()
        } finally {
            reference.close()
        }
    }

    /** A render-loop frame: WM_PAINT (`RedrawRequested`) or one of the in-loop pumps. */
    fun onRedrawRequested() = renderFrame(sameTurnResize = false)

    /**
     * Records, presents and paces one frame.
     *
     * [sameTurnResize] marks the frame [onResized] paints inside a
     * programmatic resize's own dispatch (#576, Windows half). Two things
     * set it apart from a render-loop frame:
     *
     * - **It presents at swap interval 0.** `setInnerSize` is a tao user
     *   event, so the animation step the loop frame ticked lands *after* that
     *   frame's VSync-paced swap returned — the refresh slot is taken. A
     *   paced present here would queue behind it and DWM would composite the
     *   new bounds with the previous frame for a whole refresh: the content
     *   trailing the window edge, one step in two (the other step finds the
     *   slot free). Interval 0 puts this frame on screen at the next refresh
     *   regardless — flip-model DXGI replaces a queued frame rather than
     *   lining up behind it — and does not park the event-loop thread.
     * - **It does not advance the frame clock.** With no VSync park left to
     *   pace it, ticking here would run the next animation step from this
     *   very frame: its `setInnerSize` user event is delivered before the
     *   pending WM_PAINT, whose `Resized` paints another same-turn frame,
     *   and so on — a chain of unpaced frames the render loop never gets a
     *   word in (#484 pacing). Re-using the last loop frame's timestamp keeps
     *   `withFrameNanos` animations exactly where that frame left them: the
     *   pending recompositions still run, the layout is at the new size, and
     *   time moves on in the paced loop frame that follows.
     *
     * The modal resize/move loop is not a same-turn resize: its WM_SIZE is
     * delivered synchronously, the interval is already 0 (or deliberately 1,
     * #484), and its inline frames are the only frames that run while the
     * user drags, so they must keep ticking — at the display's rate
     * ([frameClockNanos], [heldInModalLoop]).
     */
    private fun renderFrame(sameTurnResize: Boolean) {
        if (graphicsDeviceLost) return
        val ctx = directContext ?: return
        val bundle = sceneBundle ?: return
        val sc = bundle.scene

        if (widthPx <= 0 || heightPx <= 0) return

        // Minimized: skip before the frame-clock tick below. Unlike
        // Linux/Wayland there's no vsync back-pressure while minimized (ANGLE's
        // flip-model swapchain never reports occlusion), so without this the
        // loop would spin recording + presenting into a hidden surface whenever
        // an animation keeps invalidating. Parks animations; restored via
        // TaoWindow.requestRedraw on the MINIMIZED-off event. The scene's
        // coroutines keep running meanwhile, between frames (#754).
        if (window.isMinimized) return
        restReclaimer.onFrame()
        val frameStartNanos = System.nanoTime()

        if (heldAfterIdleFrame(sameTurnResize) || heldInModalLoop()) return

        // Push a pending size into the ComposeScene + GL surface before the
        // frame-clock drain, so the size-change-driven recomposition (and any
        // coroutine keyed on the new size) is scheduled and drained this frame.
        // `nativeResize` grows the render-surface child HWND; doing it here,
        // in the same paint that presents, keeps the surface resize and the
        // present atomic — no exposed-strip black edge (the reason the old
        // onResized painted synchronously). resetGLAll after nativeResize is
        // unnecessary: the ES context/surface stay bound on this thread.
        val resizeApplied = pendingResizeApply
        if (pendingResizeApply) {
            sc.size = IntSize(widthPx, heightPx)
            updateWindowInfoSize()
            NativeTaoGlBridge.nativeResize(attachmentHandle, widthPx, heightPx, scale)
            pendingResizeApply = false
        }

        val now = frameClockNanos(sameTurnResize)

        // ── Frame pump ────────────────────────────────────────────────────
        // Drain queued main-thread work (scroll dispatch, a11y, etc.) before
        // the frame. The scene's frame clock is ticked inside `bundle.render`
        // (via FrameRecomposer.performFrame), so `withFrameNanos`-driven
        // animation state is resumed and applied atomically with this frame's
        // recompose → layout → draw — no one-frame lag.
        flushingDispatcher.drain()

        syncMirror()

        // Make sure the ES context + host window surface are current on this
        // thread (defensive — they already were since `attach`, but overlay/
        // popup renderers re-bind their pbuffer surfaces between frames).
        if (!acceptEglResult(NativeTaoGlBridge.nativeMakeCurrent(attachmentHandle))) return
        // Consume the dirtied flag: a popupRenderers loop swapped the bound
        // EGL surface since our last tick. Tell Skia "external code touched
        // GL state" so it re-fetches via glGet* before issuing flush/submit
        // commands. resetGLAll is cheap (state-cache invalidation only);
        // calling it on every frame unconditionally is too heavy for some
        // drivers, so we gate on the flag.
        // Sibling-host mode: another TaoComposeSceneHostWindows is alive
        // (e.g., DecoratedDialog over a DecoratedWindow). Each host owns
        // its own EGLContext + DirectContext, and the dialog's
        // onRedrawRequested can run between our frames — swapping the
        // current EGL binding behind our back. Our DirectContext's
        // per-context GL state cache is then stale, and the next
        // flushAndSubmit faults inside the driver. Force resetGLAll on
        // every frame entry while >1 host coexists; revert to the
        // popup-only flag-gated path once it's just us.
        if (hostContextDirtied || attachedHostCount.get() > 1) {
            ctx.resetGLAll()
            hostContextDirtied = false
        }

        // Wrap the default framebuffer (id 0). Skia's GL backend uses
        // BOTTOM_LEFT origin with the GL convention; SurfaceOrigin handles the
        // flip so Compose draws right-side up.
        val rt =
            BackendRenderTarget.makeGL(
                width = widthPx,
                height = heightPx,
                sampleCnt = 0,
                stencilBits = 8,
                fbId = 0,
                fbFormat = FramebufferFormat.GR_GL_RGBA8,
            )
        // Mica/Acrylic backdrops arm transparentBackgroundState at runtime and
        // the clear becomes a translucent tint over the DWM material — the
        // surface must drop LCD SurfaceProps then too, not only for
        // creation-time transparent windows. Re-evaluated every frame since
        // the surface is recreated per frame.
        val surface =
            makeTaoGlSurface(ctx, rt, fullyTransparent || transparentBackgroundState.value) ?: run {
                rt.close()
                return
            }

        // Sampled before the render (and OR-ed with the post-render value
        // below): an invalidation raised by this frame's own recompose/layout
        // still counts as visual, while a recomposer-only tick — the global
        // snapshot wake caused by a state write in ANOTHER window — leaves the
        // flag untouched. See [TaoSceneBundle.visualDirty].
        val dirtyBeforeRender = bundle.visualDirty.getAndSet(false)
        val clearArgb = resolveClientClearArgb()
        val partial = PartialFrame(bufferAge = partialRedrawBufferAge(resizeApplied, sameTurnResize))
        try {
            drawFrame(ctx, bundle, surface, partial, clearArgb, now)

            // `flushAndSubmit` issues the glFlush that commits the frame to
            // the back buffer; the present happens below, after the overlay/
            // popup renderers (they only need the flush, not the present).
            ensureHostCurrent(ctx)
            surface.flushAndSubmit(syncCpu = false)
        } finally {
            surface.close()
            rt.close()
        }

        // Post-record drain — pure CPU work; the host surface stays bound and
        // its frame is already committed by the flushAndSubmit above.
        //
        // A continuation returning from a worker thread (the canonical
        // `TextureView` producer: dispatched by the pre-render drain, back a
        // millisecond later) would otherwise not be picked up by the NEXT
        // frame's pre-render drain either: `markFrameAvailable` on the worker
        // has already requested the redraw, so that frame's WM_PAINT can start
        // before the continuation is even queued, and it then runs only AFTER
        // `sendFrame`. Its next `withFrameNanos` misses the tick and waits a
        // full extra frame — the producer animates at half the refresh rate.
        //
        // Draining here rather than after the present matters for jitter, not
        // just throughput. Whatever the drain point, the continuation re-arms
        // after this frame's tick, so its gap to the next producer frame is
        // `one frame + round trip`: under half a frame it reads as a 1-frame
        // gap, over it as 2. Draining after the blocking present leaves a round
        // trip straddling that threshold, which alternates 1 and 2 frames — a
        // higher average rate than the old cadence but visibly juddery.
        // Recording is the expensive part of the frame, so draining right after
        // it keeps the round trip a couple of milliseconds, well inside the
        // threshold, and the cadence stays flat.
        //
        // Bounded by the queue snapshot, so a self-redispatching continuation
        // cannot spin this thread — what it re-queues runs on the next
        // off-frame drain (see SceneMainDispatcher).
        flushingDispatcher.drain()

        // Drain overlay/popup renderers. Cross-surface sync:
        //   1. Host already flushed above (flushAndSubmit issues glFlush
        //      internally when committing the surface).
        //   2. Each renderer below binds its own pbuffer surface (same
        //      EGLContext), calls resetGLAll on the shared DirectContext,
        //      paints, presents via its DComp swapchain.
        //   3. We flag the host DirectContext dirty so the next frame's entry
        //      runs resetGLAll — Skia's GL state cache no longer reflects truth
        //      after the external surface switches.
        if (popupRenderers.isNotEmpty()) {
            val snapshot = popupRenderers.values.toList()
            for (render in snapshot) render()
            hostContextDirtied = true
        }

        // Present inline — but only when the frame carries visual changes.
        // A clean frame (recomposer tick with no resulting layout/draw
        // invalidation) skips eglSwapBuffers entirely: the swapchain already
        // holds identical content, and the VSync-paced swap would park this
        // shared event-loop thread until the next VBlank. With several
        // visible windows, presenting those clean frames made every window
        // re-present at the animating window's rate, serially blocking a
        // VBlank each — the whole app then crawled (multi-window lag).
        // Presents that must happen regardless of scene dirtiness:
        //  - a size/scale apply (the parent HWND already changed geometry);
        //  - the OS modal resize loop (every WM_SIZE must swap, #476) — not a
        //    pure move loop, see [mustPresent];
        //  - the first swap after show() (DWM drops pre-show presents);
        //  - a resolved clear-colour change (read outside the composition,
        //    so it never raises a scene invalidation).
        // nativePresent defensively re-binds the host's window surface first
        // (a popup renderer may have left its pbuffer current) and
        // eglSwapBuffers paces on the display refresh — except for the
        // same-turn resize frame, presented at interval 0 (see above).
        val visualFrame = dirtyBeforeRender || bundle.visualDirty.get()
        val presented =
            presentFrame(partial, visualFrame, mustPresent(visualFrame = false, resizeApplied, clearArgb)) {
                lastPresentedClearArgb = clearArgb
                present(unpaced = sameTurnResize && vsyncEnabled, damage = it)
            }
        lastFrameStartNanos = frameStartNanos
        lastFrameClean = !presented

        // Backstop for a continuation that landed after the post-record drain
        // (a worker slower than the record). Costs it the jitter threshold
        // above, but still beats waiting for the next frame's pre-render drain.
        flushingDispatcher.drain()
    }

    fun onPointerMove(
        aFixed: Int,
        bFixed: Int,
    ) {
        if (nativePointerRedispatchInFlight) return
        val xPx = aFixed / 1024f
        val yPx = bFixed / 1024f
        lastPointerX = xPx
        lastPointerY = yPx
        currentKeyboardModifiers = taoKeyboardModifiers(window.modifierState)
        windowInfo.keyboardModifiers = currentKeyboardModifiers
        healStaleNativePresses()
        // Tao saw this move, so its own idea of the position is current again.
        pointerPositionSetByOverlay = false
        if (!pointerDeadband.shouldDispatchMove(xPx, yPx, scale)) return
        scene?.sendPointerEvent(
            eventType = PointerEventType.Move,
            position = Offset(pointerDeadband.x, pointerDeadband.y),
            type = PointerType.Mouse,
            keyboardModifiers = currentKeyboardModifiers,
        )
    }

    fun onPointerExited() {
        if (
            hwnd != 0L &&
            NativeTaoWindowsDecoBridge.isLoaded &&
            NativeTaoWindowsDecoBridge.nativeIsCursorOverWindowOrOwnedPopup(hwnd)
        ) {
            return
        }
        currentKeyboardModifiers = taoKeyboardModifiers(window.modifierState)
        windowInfo.keyboardModifiers = currentKeyboardModifiers
        scene?.sendPointerEvent(
            eventType = PointerEventType.Exit,
            position = Offset(pointerDeadband.x, pointerDeadband.y),
            type = PointerType.Mouse,
            keyboardModifiers = currentKeyboardModifiers,
        )
    }

    fun onPointerButton(
        buttonCode: Int,
        pressed: Boolean,
    ) {
        if (nativePointerRedispatchInFlight) return
        syncPointerPositionFromWin32()
        if (consumeOverlayEcho(mapButton(buttonCode), pressed)) return
        currentKeyboardModifiers = taoKeyboardModifiers(window.modifierState)
        windowInfo.keyboardModifiers = currentKeyboardModifiers
        // A click ends the pan gesture for Compose too (macOS host: same).
        if (pressed) touchpad.finishPan()
        sendButtonToScene(mapButton(buttonCode), pressed)
    }

    /**
     * The one button path of the scene, for the HWND's own messages and the
     * blending overlay's alike. Around the dispatch it keeps Compose's idea
     * of the buttons honest against the embeds (see [forwardedNativeButtons])
     * and gives the keyboard to whichever side the press went to.
     */
    private fun sendButtonToScene(
        button: PointerButton,
        pressed: Boolean,
    ) {
        if (pressed) {
            // A button an embed swallowed the release of must not still be
            // "down" when this press is hit-tested: Compose would see no
            // down transition and the click would be dead.
            for (stale in forwardedNativeButtons.toList()) releaseStaleNativePress(stale)
            nativePointerDispatchedThisEvent = false
            pressedButtons.add(button)
        } else {
            if (forwardedNativeButtons.remove(button)) releaseChildCapture()
            // A release whose press the scene never saw (it went to an
            // embed, a popup layer, or the frame) means nothing to it.
            if (!pressedButtons.remove(button)) return
        }
        scene?.sendPointerEvent(
            eventType = if (pressed) PointerEventType.Press else PointerEventType.Release,
            position = Offset(pointerDeadband.x, pointerDeadband.y),
            type = PointerType.Mouse,
            keyboardModifiers = currentKeyboardModifiers,
            button = button,
        )
        if (pressed && !nativePointerDispatchedThisEvent) claimKeyboardForCompose()
    }

    /**
     * Takes Win32 keyboard focus back from an embed after a press Compose
     * kept. Without it an embed clicked into earlier keeps the keyboard while
     * Compose shows a focused text field — the macOS host does the same with
     * `makeFirstResponder`.
     */
    private fun claimKeyboardForCompose() {
        if (attachedNativeViewCount == 0 || hwnd == 0L) return
        if (!dev.nucleusframework.window.tao.ffi.NativeTaoWindowsNativeViewBridge.isLoaded) return
        dev.nucleusframework.window.tao.ffi.NativeTaoWindowsNativeViewBridge
            .nativeClaimKeyboardForCompose(hwnd)
    }

    /**
     * Whether the scene's pointer position came from the blending overlay,
     * which Tao knows nothing about — see [syncPointerPositionFromWin32].
     */
    private var pointerPositionSetByOverlay: Boolean = false

    /**
     * Puts the scene's pointer back where Win32 says it is, moving it there
     * first when it has drifted.
     *
     * Tao reports a button press without a position, so the scene places it
     * where the last move left the pointer — and Tao drops a `WM_MOUSEMOVE`
     * whose coordinate equals the last one *it* saw. Every move over a
     * `NativeView` is delivered to the blending overlay instead, which never
     * reaches Tao, so its idea of the position goes stale: a pointer that
     * leaves the embed and comes back to a point Tao saw before gets no move
     * at all, and the click that follows is dispatched onto the embed the
     * user just left. It is dead, and so is every click after it.
     */
    private fun syncPointerPositionFromWin32() {
        if (!pointerPositionSetByOverlay) return
        pointerPositionSetByOverlay = false
        if (hwnd == 0L) return
        if (!dev.nucleusframework.window.tao.ffi.NativeTaoWindowsNativeViewBridge.isLoaded) return
        val packed =
            dev.nucleusframework.window.tao.ffi.NativeTaoWindowsNativeViewBridge
                .nativeCursorPosInClient(hwnd)
        if (packed == Long.MIN_VALUE) return
        val xPx = (packed shr 32).toInt().toFloat()
        val yPx = packed.toInt().toFloat()
        if (kotlin.math.abs(xPx - pointerDeadband.x) < 1f && kotlin.math.abs(yPx - pointerDeadband.y) < 1f) return
        lastPointerX = xPx
        lastPointerY = yPx
        pointerDeadband.shouldDispatchMove(xPx, yPx, scale)
        // The scene has to *travel* there: a press on a node the pointer was
        // never seen entering leaves hover and cursor state on the old one.
        scene?.sendPointerEvent(
            eventType = PointerEventType.Move,
            position = Offset(pointerDeadband.x, pointerDeadband.y),
            type = PointerType.Mouse,
            keyboardModifiers = currentKeyboardModifiers,
        )
    }

    /**
     * The last button event the blending overlay fed to the scene, kept until
     * the main HWND replays it — see [consumeOverlayEcho].
     */
    private var echoButton: PointerButton? = null
    private var echoPressed: Boolean = false
    private var echoXPx: Float = 0f
    private var echoYPx: Float = 0f
    private var echoAtNanos: Long = 0L

    private fun noteOverlayButton(
        button: PointerButton,
        pressed: Boolean,
        xPx: Float,
        yPx: Float,
    ) {
        echoButton = button
        echoPressed = pressed
        echoXPx = xPx
        echoYPx = yPx
        echoAtNanos = System.nanoTime()
    }

    /**
     * Whether this main-HWND button event is Windows replaying one the
     * blending overlay already gave the scene, and must be dropped.
     *
     * Pixels a `NativeView` owns are the overlay's: it is the window under
     * them and hit-tests them first. Forwarding the press it reports to the
     * embedded child moves Win32 focus, and the queue then replays the very
     * same message to the owner HWND. Dispatched a second time it leaves
     * Compose holding a press with no release, and every later click on the
     * window is dead. Matched on button, position and recency, and consumed
     * once, so a genuine second click — a double click on the embed, or a
     * programmatic dispatch straight into the window — still gets through.
     */
    private fun consumeOverlayEcho(
        button: PointerButton,
        pressed: Boolean,
    ): Boolean {
        val pending = echoButton ?: return false
        if (pending != button || echoPressed != pressed) return false
        if (System.nanoTime() - echoAtNanos > OVERLAY_ECHO_WINDOW_NANOS) return false
        if (kotlin.math.abs(lastPointerX - echoXPx) > OVERLAY_ECHO_SLACK_PX ||
            kotlin.math.abs(lastPointerY - echoYPx) > OVERLAY_ECHO_SLACK_PX
        ) {
            return false
        }
        echoButton = null
        return true
    }

    /**
     * Hands the mouse capture back when an embed took it on a forwarded
     * press. Without this the child HWND keeps every later mouse message and
     * the Compose window — its own HWND and the blending overlay alike —
     * never sees the pointer again.
     */
    private fun releaseChildCapture() {
        if (hwnd == 0L) return
        if (!dev.nucleusframework.window.tao.ffi.NativeTaoWindowsNativeViewBridge.isLoaded) return
        dev.nucleusframework.window.tao.ffi.NativeTaoWindowsNativeViewBridge
            .nativeReleaseChildCapture(hwnd)
    }

    /**
     * Releases every [forwardedNativeButtons] entry Win32 reports as up. Only
     * pays the query while there is one, so a window without embeds never
     * does.
     */
    private fun healStaleNativePresses() {
        if (forwardedNativeButtons.isEmpty()) return
        if (!dev.nucleusframework.window.tao.ffi.NativeTaoWindowsNativeViewBridge.isLoaded) return
        val mask =
            dev.nucleusframework.window.tao.ffi.NativeTaoWindowsNativeViewBridge
                .nativeQueryPointerButtons()
        for (button in forwardedNativeButtons.toList()) {
            val bit =
                when (button) {
                    PointerButton.Primary -> WIN32_LBUTTON_BIT
                    PointerButton.Secondary -> WIN32_RBUTTON_BIT
                    PointerButton.Tertiary -> WIN32_MBUTTON_BIT
                    else -> 0
                }
            if (mask and bit == 0) releaseStaleNativePress(button)
        }
    }

    /** The release the embed kept, synthesized where the scene last saw the pointer. */
    private fun releaseStaleNativePress(button: PointerButton) {
        forwardedNativeButtons.remove(button)
        releaseChildCapture()
        if (!pressedButtons.remove(button)) return
        scene?.sendPointerEvent(
            eventType = PointerEventType.Release,
            position = Offset(pointerDeadband.x, pointerDeadband.y),
            type = PointerType.Mouse,
            keyboardModifiers = currentKeyboardModifiers,
            button = button,
        )
    }

    fun onPointerScroll(event: TaoPointerScrollEvent) {
        if (nativePointerRedispatchInFlight) return
        // A wheel notch is another device taking over: close a trackpad pan
        // where it was, so its PanEnd reaches the node that got its moves.
        touchpad.finishPan()
        // Stock Compose Desktop wheel path: the event goes straight into the
        // scene and MouseWheelScrollingLogic animates it (smooth-scroll
        // tween) — the same pipeline as upstream Compose on Windows and
        // compose-desktop-native. No input-layer animation on top.
        sendScrollToScene(event)

        // WM_PAINT-starvation mitigation. The frame clock only ticks in
        // [onRedrawRequested], fired from WM_PAINT — the lowest-priority
        // Win32 message, synthesized only when the queue is otherwise empty.
        // A wheel flood keeps the queue occupied, starving WM_PAINT: the
        // smooth-scroll tween freezes mid-gesture then lurches (judder).
        // Pump a frame inline instead: we run on the GL thread (onResized
        // renders synchronously the same way) and ANGLE's DXGI Present
        // blocks once its swap-chain queue fills, so the pump self-paces at
        // the display refresh — the input flood coalesces per frame. After
        // the flood the regular WM_PAINT path resumes and animates the tail.
        onRedrawRequested()
    }

    private fun sendScrollToScene(event: TaoPointerScrollEvent) {
        currentKeyboardModifiers = taoKeyboardModifiers(window.modifierState)
        windowInfo.keyboardModifiers = currentKeyboardModifiers
        scene?.dispatchAwtShapedScroll(
            x = pointerDeadband.x,
            y = pointerDeadband.y,
            event = event,
            keyboardModifiers = currentKeyboardModifiers,
        )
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
        // Overlay/popup scenes get a chance to consume the event before
        // the main scene. Mirrors the macOS popupKeyHandlers chain.
        for (handler in popupKeyHandlers.values) {
            if (handler(composeEvent)) return true
        }
        if (sc.sendKeyEvent(composeEvent)) return true
        return keyHandler?.invoke(composeEvent) == true
    }

    /** Push the latest title-bar height (in dp) down to the deco WndProc so
     *  the caption hit-test zone matches the Compose layout. */
    fun syncTitleBarHeight() {
        if (hwnd == 0L) return
        val px = (titleBarHeightDpState.value * scale).toInt().coerceAtLeast(0)
        NativeTaoWindowsDecoBridge.nativeSetTitleBarHeight(hwnd, px)
    }

    /** Current scale factor (logical→physical multiplier). */
    fun density(): Float = scale

    /**
     * Publishes [windowsTextureHostState] for the scene's `TextureView`s.
     * Called from [attach], once `hwnd` and `directContext` are both set.
     */
    private fun publishWindowsTextureHost() {
        if (hwnd == 0L) return
        val ctx = directContext ?: return
        val outer = this
        windowsTextureHostState.value =
            object : TaoWindowsTextureHost {
                override val hostHwnd: Long get() = outer.hwnd
                override val directContext: DirectContext = ctx

                override fun requestRedraw() = outer.window.requestRedraw()

                override fun <T> withContextCurrent(block: () -> T): T? {
                    // Read live: 0 once the host detached, which keeps a late
                    // caller off a freed attachment (the Linux twin's rule).
                    val handle = outer.attachmentHandle
                    if (handle == 0L) return null
                    return preservingAngleBinding {
                        NativeTaoGlBridge.nativeMakeCurrent(handle)
                        block()
                    }
                }
            }
    }

    /**
     * #569: the client origin `nativeSetFrameInWindow` adds via
     * `ClientToScreen`, paired with every display's work area — so a popup
     * layer can clamp against the display it actually lands on instead of the
     * work-area-sized virtual screen Compose positions it in.
     *
     * Both halves are live reads rather than a cached snapshot: the layers
     * re-clamp on every owner move, so a window dragged to another monitor
     * re-resolves the display too.
     */
    private fun resolvePopupScreenGeometry(): PopupScreenGeometry? {
        if (!NativeTaoWindowsDecoBridge.isLoaded) return null
        val origin =
            NativeTaoWindowsDecoBridge
                .nativeClientToScreen(hwnd, 0, 0)
                ?.takeIf { it.size >= 2 }
                ?: return null
        // `reported`, not `all`: `all` invents a monitor when the platform
        // names none, and clamping a popup into an invented work area moves it
        // somewhere no display is. No geometry means no clamp.
        val areas = TaoMonitors.reported(window).map { it.workAreaPx }.ifEmpty { return null }
        return PopupScreenGeometry(
            parentContentOriginPx = IntOffset(origin[0], origin[1]),
            workAreasPx = areas,
        )
    }

    /** Native popup layers handed out by [nativePopupLayerFactory] and not yet closed — swept by [detach]. */
    @OptIn(androidx.compose.ui.InternalComposeUiApi::class)
    private val liveNativePopupLayers = linkedSetOf<TaoPopupSceneLayerWindows>()

    /**
     * Builds this window's native popup layers ([TaoPopupSceneLayerWindows]).
     * The factory behind [nativePopupLayers], and the one `NativePopupLayers { }`
     * hands to a subtree that wants native surfaces while the window's own
     * popups stay in-scene. `null` until the HWND and its Skia context exist.
     */

    fun nativePopupLayerFactory(): TaoPopupLayerFactory? {
        val popupHost = popupHost() ?: return null
        return { density, layoutDirection, focusable, consumeOutside ->
            TaoPopupSceneLayerWindows(
                host = popupHost,
                initialDensity = density,
                initialLayoutDirection = layoutDirection,
                initialFocusable = focusable,
                initialConsumePointerInputOutside = consumeOutside,
            ).also { liveNativePopupLayers += it }
        }
    }

    fun popupHost(): TaoPopupHostWindows? {
        if (hwnd == 0L) return null
        if (directContext == null) return null
        val outer = this
        return object : TaoPopupHostWindows {
            override val parentHwnd: Long get() = outer.hwnd
            override val scale: Float get() = outer.scale
            override val isOwnerWindowTransparent: Boolean get() = outer.fullyTransparent
            override val parentWindowSize: IntSize get() = IntSize(outer.widthPx, outer.heightPx)
            override val parentWindowInfo: androidx.compose.ui.platform.WindowInfo get() = outer.windowInfo
            override val workAreaSize: IntSize get() {
                if (!NativeTaoWindowsDecoBridge.isLoaded) return parentWindowSize
                val area =
                    NativeTaoWindowsDecoBridge.nativeOwnerMonitorWorkArea(outer.hwnd)
                        ?: NativeTaoWindowsDecoBridge.nativeGetPrimaryMonitorWorkArea()
                        ?: return parentWindowSize
                if (area.size < 4) return parentWindowSize
                val w = area[2].toInt().coerceAtLeast(1)
                val h = area[3].toInt().coerceAtLeast(1)
                return IntSize(w, h)
            }

            override val popupScreenGeometry: PopupScreenGeometry?
                get() = outer.resolvePopupScreenGeometry()
            override val sceneCoroutineContext: kotlin.coroutines.CoroutineContext
                get() = outer.coroutineContext + outer.flushingDispatcher
            override val hostDirectContext: DirectContext get() = checkNotNull(outer.directContext)

            override val exceptionHandler: WindowExceptionHandler?
                get() = outer.exceptionHandler

            override val popupScrims: PopupScrimRegistry get() = outer.popupScrims

            override fun requestRedraw() = outer.window.requestRedraw()

            override fun registerRenderer(
                token: Any,
                render: () -> Unit,
            ) {
                outer.popupRenderers[token] = render
                // The renderer binds its own pbuffer surface between host
                // frames, leaving Skia's GL state cache stale — flag the
                // host context dirty so the next frame resets it.
                outer.hostContextDirtied = true
            }

            override fun unregisterRenderer(token: Any) {
                outer.popupRenderers.remove(token)
                outer.hostContextDirtied = true
            }

            @OptIn(androidx.compose.ui.InternalComposeUiApi::class)
            override fun onLayerClosed(layer: androidx.compose.ui.scene.ComposeSceneLayer) {
                if (layer is TaoPopupSceneLayerWindows) outer.liveNativePopupLayers.remove(layer)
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

            override fun registerOwnerFocusLostListener(
                token: Any,
                onLost: () -> Unit,
            ) {
                outer.ownerFocusLostListeners[token] = onLost
            }

            override fun unregisterOwnerFocusLostListener(token: Any) {
                outer.ownerFocusLostListeners.remove(token)
            }

            override fun registerOwnerFocusGainedListener(
                token: Any,
                onGained: () -> Unit,
            ) {
                outer.ownerFocusGainedListeners[token] = onGained
            }

            override fun unregisterOwnerFocusGainedListener(token: Any) {
                outer.ownerFocusGainedListeners.remove(token)
            }

            override fun notifyPopupClosing() {
                if (outer.popupClosingListeners.isEmpty()) return
                for (cb in outer.popupClosingListeners.values.toList()) cb()
            }

            override fun registerPopupClosingListener(
                token: Any,
                onClosing: () -> Unit,
            ) {
                outer.popupClosingListeners[token] = onClosing
            }

            override fun unregisterPopupClosingListener(token: Any) {
                outer.popupClosingListeners.remove(token)
            }
        }
    }

    /** Fired by the [TaoWindow.onMoved] hook installed in [attach]. */
    private fun onOwnerMoved() {
        if (ownerMoveListeners.isEmpty()) return
        for (cb in ownerMoveListeners.values.toList()) cb()
    }

    /**
     * One host instance per scene. The composition local built from it keys
     * `NativeView`'s attach effect: a fresh object on every recomposition of
     * the window root would detach and re-attach every embed each time.
     */
    private var nativeViewHostInstance: dev.nucleusframework.window.tao.TaoNativeViewHost? = null

    fun nativeViewHost(): dev.nucleusframework.window.tao.TaoNativeViewHost? =
        nativeViewHostInstance ?: createNativeViewHost()?.also { nativeViewHostInstance = it }

    private fun createNativeViewHost(): dev.nucleusframework.window.tao.TaoNativeViewHost? {
        if (hwnd == 0L) return null
        if (!dev.nucleusframework.window.tao.ffi.NativeTaoWindowsNativeViewBridge.isLoaded) return null
        val parent = hwnd
        val outer = this
        return object : dev.nucleusframework.window.tao.TaoNativeViewHost {
            override fun attach(
                childHandle: Long,
                regionToken: Any,
            ) {
                dev.nucleusframework.window.tao.ffi.NativeTaoWindowsNativeViewBridge
                    .nativeAttach(parent, childHandle)
                outer.nativeViewBlending.retain()
                outer.attachedNativeViewCount++
            }

            override fun detach(
                childHandle: Long,
                regionToken: Any,
            ) {
                outer.nativeViewBlending.removeRect(regionToken)
                dev.nucleusframework.window.tao.ffi.NativeTaoWindowsNativeViewBridge
                    .nativeDetach(childHandle)
                outer.nativeViewBlending.release()
                outer.attachedNativeViewCount = (outer.attachedNativeViewCount - 1).coerceAtLeast(0)
            }

            override fun setFrame(
                handle: Long,
                xPx: Int,
                yPx: Int,
                widthPx: Int,
                heightPx: Int,
                regionToken: Any,
            ) {
                dev.nucleusframework.window.tao.ffi.NativeTaoWindowsNativeViewBridge
                    .nativeSetFrame(parent, handle, xPx, yPx, widthPx, heightPx)
                outer.nativeViewBlending.setRect(regionToken, xPx, yPx, widthPx, heightPx)
            }

            override fun setCornerRadius(
                handle: Long,
                radiusPx: Float,
            ) {
                dev.nucleusframework.window.tao.ffi.NativeTaoWindowsNativeViewBridge
                    .nativeSetCornerRadius(parent, handle, radiusPx)
            }

            override fun dispatchPointerToNative(
                handle: Long,
                type: Int,
                xPx: Float,
                yPx: Float,
                button: Int,
                pressed: Boolean,
            ) {
                if (parent == 0L) return
                if (type == NATIVE_POINTER_PRESS) {
                    // The child SetCaptures on this press and keeps the
                    // release; Compose hears of it through the heal.
                    outer.forwardedNativeButtons +=
                        when (button) {
                            NATIVE_SECONDARY_BUTTON -> PointerButton.Secondary
                            NATIVE_MIDDLE_BUTTON -> PointerButton.Tertiary
                            else -> PointerButton.Primary
                        }
                    // The embed takes the keyboard with this press (the bridge
                    // SetFocuses it before forwarding): a Compose text field
                    // must not keep showing a caret beside the embed's.
                    //
                    // Deferred, because this runs inside the Press dispatch —
                    // but on the main dispatcher, not the frame queue: the
                    // press may be the one that opens the embed's own context
                    // menu, whose modal loop stops the window painting, and a
                    // focus clear waiting for a frame would never run while
                    // the menu the user is looking at is up.
                    dev.nucleusframework.window.tao.dispatch.TaoMainDispatcher
                        .dispatch(kotlin.coroutines.EmptyCoroutineContext) {
                            outer.capturedFocusManager?.clearFocus(force = true)
                        }
                }
                outer.nativePointerRedispatchInFlight = true
                try {
                    dev.nucleusframework.window.tao.ffi.NativeTaoWindowsNativeViewBridge
                        .nativeDispatchPointer(parent, handle, type, xPx, yPx, button, pressed)
                } finally {
                    outer.nativePointerRedispatchInFlight = false
                    outer.window.resetRedrawLatch()
                }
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
                if (parent == 0L) return
                outer.nativePointerRedispatchInFlight = true
                try {
                    dev.nucleusframework.window.tao.ffi.NativeTaoWindowsNativeViewBridge
                        .nativeDispatchScroll(parent, handle, xPx, yPx, dx, dy)
                } finally {
                    outer.nativePointerRedispatchInFlight = false
                    // Handing an event to a child HWND runs its handler on this
                    // thread, and anything it pumps swallows the redraw this
                    // window had pending — the coalescing latch then suppresses
                    // every later request and the window silently stops
                    // painting. See TaoWindow.resetRedrawLatch.
                    outer.window.resetRedrawLatch()
                }
            }
        }
    }

    private inner class BlendingHost : WindowsNativeViewBlendingOverlay.Host {
        override val hwnd: Long get() = this@TaoComposeSceneHostWindows.hwnd
        override val widthPx: Int get() = this@TaoComposeSceneHostWindows.widthPx
        override val heightPx: Int get() = this@TaoComposeSceneHostWindows.heightPx
        override val popupRenderers: MutableMap<Any, () -> Unit>
            get() = this@TaoComposeSceneHostWindows.popupRenderers
        override var hostContextDirtied: Boolean
            get() = this@TaoComposeSceneHostWindows.hostContextDirtied
            set(value) {
                this@TaoComposeSceneHostWindows.hostContextDirtied = value
            }

        override fun requestRedraw() {
            window.requestRedraw()
        }

        override fun registerOwnerMoveListener(
            token: Any,
            onMoved: () -> Unit,
        ) {
            this@TaoComposeSceneHostWindows.ownerMoveListeners[token] = onMoved
        }

        override fun unregisterOwnerMoveListener(token: Any) {
            this@TaoComposeSceneHostWindows.ownerMoveListeners.remove(token)
        }

        override fun renderBlendingFrame(
            overlayHandle: Long,
            clipRectsPx: FloatArray,
        ) {
            val bundle = sceneBundle
            val ctx = directContext
            if (bundle == null || ctx == null) return
            if (this@TaoComposeSceneHostWindows.widthPx <= 0 ||
                this@TaoComposeSceneHostWindows.heightPx <= 0
            ) {
                return
            }
            if (!NativeTaoWindowsOverlayBridge.nativeMakeCurrent(overlayHandle)) return
            ctx.resetGLAll()
            renderGlFrame(
                widthPx = this@TaoComposeSceneHostWindows.widthPx,
                heightPx = this@TaoComposeSceneHostWindows.heightPx,
                directContext = ctx,
                clearColorArgb = 0,
                // The blending overlay is unconditionally a per-pixel-alpha
                // DComp swapchain (DXGI_ALPHA_MODE_PREMULTIPLIED) regardless of
                // the window's own transparency — no LCD SurfaceProps.
                windowTransparent = true,
                present = { NativeTaoWindowsOverlayBridge.nativeSwapBuffers(overlayHandle) },
            ) { canvas, nanoTime ->
                // Clip to the union of NativeView rects — SetWindowRgn
                // already hides everything outside them, so the second
                // scene pass only rasterizes the pixels the overlay shows.
                // Aliased clip to match the region's hard integer edges.
                if (clipRectsPx.size == 4) {
                    canvas.clipRect(
                        Rect.makeXYWH(
                            clipRectsPx[0],
                            clipRectsPx[1],
                            clipRectsPx[2],
                            clipRectsPx[3],
                        ),
                    )
                } else {
                    val builder = PathBuilder()
                    var i = 0
                    while (i < clipRectsPx.size) {
                        builder.addRect(
                            Rect.makeXYWH(
                                clipRectsPx[i],
                                clipRectsPx[i + 1],
                                clipRectsPx[i + 2],
                                clipRectsPx[i + 3],
                            ),
                        )
                        i += 4
                    }
                    builder.detach().use { clip -> canvas.clipPath(clip) }
                }
                bundle.render(canvas, nanoTime)
            }
        }

        override fun onBlendingPointer(
            type: Int,
            x: Float,
            y: Float,
            button: Int,
            modifiers: Int,
        ) {
            lastPointerX = x
            lastPointerY = y
            pointerPositionSetByOverlay = true
            currentKeyboardModifiers = taoKeyboardModifiers(modifiers)
            windowInfo.keyboardModifiers = currentKeyboardModifiers
            val pointerButton =
                when (button) {
                    1 -> PointerButton.Primary
                    2 -> PointerButton.Secondary
                    3 -> PointerButton.Tertiary
                    else -> null
                }
            val eventType =
                when (type) {
                    1 -> PointerEventType.Press
                    2 -> PointerEventType.Release
                    else -> PointerEventType.Move
                }
            if (eventType != PointerEventType.Move) {
                noteOverlayButton(pointerButton ?: PointerButton.Primary, eventType == PointerEventType.Press, x, y)
                // The overlay reports in owner-client px, like the HWND.
                pointerDeadband.shouldDispatchMove(x, y, scale)
                sendButtonToScene(pointerButton ?: PointerButton.Primary, eventType == PointerEventType.Press)
                return
            }
            healStaleNativePresses()
            // Same sub-pixel deadband as the main stream (#615) — the
            // overlay WndProc shares the scene's single mouse pointer.
            if (!pointerDeadband.shouldDispatchMove(x, y, scale)) return
            scene?.sendPointerEvent(
                eventType = eventType,
                position = Offset(pointerDeadband.x, pointerDeadband.y),
                type = PointerType.Mouse,
                keyboardModifiers = currentKeyboardModifiers,
            )
        }

        override fun onBlendingScroll(
            x: Float,
            y: Float,
            dx: Float,
            dy: Float,
        ) {
            lastPointerX = x
            lastPointerY = y
            // Track the position through the deadband so the scroll lands
            // where the scene last saw the pointer (#615).
            pointerDeadband.shouldDispatchMove(x, y, scale)
            // Overlay WndProc reports raw Win32 units; map like TaoWindow
            // then go through the same AWT-shaped dispatch as the window.
            scene?.dispatchAwtShapedScroll(
                x = pointerDeadband.x,
                y = pointerDeadband.y,
                event = win32WheelToAwtScrollEvent(dx, dy),
                keyboardModifiers = currentKeyboardModifiers,
            )
        }
    }

    // Hop the debounced semantics walk onto the render thread (it touches
    // Compose state); it runs between frames. See AbstractTaoComposeSceneHost.
    override fun dispatchA11yWalk(block: () -> Unit) {
        flushingDispatcher.enqueue(Runnable { block() })
    }

    /** Whether this window asked for the frame mirror (opaque) — see [syncMirror]. */
    private var mirrorWanted = false

    /** Whether the frame mirror is on for this window, as the native side answered — see [syncMirror]. */
    private var mirrorEnabled = false

    /**
     * Allows mirroring frames into DirectComposition for an opaque window, so
     * DWM gets them whole even where the window lies off-screen
     * (`NativeTaoGlBridge.nativeSetMirrorEnabled`). Off for per-pixel alpha
     * (a transparent window, an armed backdrop): the mirror would lay a
     * translucent frame over the same frame below it.
     */
    private fun syncMirror() {
        val wanted = frameMirrorEnabled && !fullyTransparent && !transparentBackgroundState.value
        if (wanted == mirrorWanted) return
        mirrorWanted = wanted
        // What the driver allows, not what was asked for.
        mirrorEnabled = NativeTaoGlBridge.nativeSetMirrorEnabled(attachmentHandle, wanted)
    }

    /**
     * Clear colour for the next present: backdrop tint while a system material
     * is armed, otherwise the resolved clear (alpha-0 for fully transparent
     * windows, themed otherwise).
     */
    private fun resolveClientClearArgb(): Int =
        if (transparentBackgroundState.value) {
            backdropTintArgbState.value
        } else {
            clearColorArgbState.value
        }

    /**
     * Reverts an active backdrop and presents one last opaque themed frame,
     * synchronously. Called from [TaoWindow.onPrepareClose] / [TaoWindow.requestClose]
     * on the **confirmed destroy** path only — not from cancelable
     * [TaoWindow.onCloseRequested] (caption X, Alt+F4), where a permanent
     * teardown would leave a still-composed [dev.nucleusframework.window.WindowsBackdrop]
     * dead after the user cancels.
     *
     * While a backdrop is active the render loop clears to the tint layer over
     * the DWM material (often alpha 0 for Mica — the raw material shows through).
     * Once [nativePrepareClose] reverts the DWM backdrop that transparent clear
     * stops compositing over a material and reads as black during the fade-out —
     * a dark flash, worst on light themes. Flipping
     * [transparentBackgroundState] off for this one frame makes the clear fall
     * back to [clearColorArgbState] (the opaque themed background), so the
     * fade-out snapshots an opaque window.
     *
     * Idempotent; a later detach() finds nothing to do.
     */
    fun prepareClose() {
        if (hwnd == 0L || !transparentBackgroundState.value) return
        NativeTaoWindowsDecoBridge.nativePrepareClose(hwnd)
        // Render the close frame with the opaque themed clear, not the
        // backdrop tint: the backdrop was just reverted above, so a transparent
        // clear would composite as black during the fade-out.
        transparentBackgroundState.value = false
        // Never let a teardown render take the close down with it.
        @Suppress("TooGenericExceptionCaught")
        try {
            onRedrawRequested()
        } catch (t: RuntimeException) {
            // Swallow: the window is being destroyed anyway.
            val ignored = t
        }
    }

    fun detach() {
        // Paused and stopped while the content is still composed, so its
        // lifecycle observers see the window go; see [TaoArchitectureComponents.onDetaching].
        architectureComponents.onDetaching()
        // Layers whose dismiss animation was still running: Compose closes a
        // native popup layer only when its own disappearance finishes, so an
        // owner destroyed mid-animation left the layer's popup window mapped
        // for good — an invisible rectangle eating every click under it.
        for (layer in liveNativePopupLayers.toList()) layer.close()
        liveNativePopupLayers.clear()
        window.showHook = null
        NativeTaoWindowsDecoBridge.setOwnerShowHook(hwnd, null)
        NativeTaoWindowsDecoBridge.setDisplayOnHook(hwnd, null)
        window.inboundDragAndDropNode = null
        window.imePreedit = null
        window.imeCommit = null
        imeSession.onInputSession(null)
        nativeViewBlending.destroyOverlay()
        shutdownA11yScheduler()
        textToolbar.hide()
        // Stop the pinch idle timer and the pan's end timer; the scene is going
        // away so no ScaleEnd / PanEnd is needed.
        touchpad.cancel()
        gestureScope.cancel()
        restReclaimer.close()
        // Make THIS host's ES context current before tearing down Skia
        // resources. A sibling host (e.g. the main window opened while this
        // one — the onboarding window — closes) may have left its own
        // EGLContext current on the shared event-loop thread after its last
        // frame. Destroying our scene + DirectContext against a foreign
        // context makes Skia issue glDelete* on the wrong context and faults
        // inside the driver (0xC0000005). Same defensive make-current as
        // onRedrawRequested.
        if (attachmentHandle != 0L) {
            NativeTaoGlBridge.nativeMakeCurrent(attachmentHandle)
        }
        sceneBundle?.close()
        window.clearContentMeasurer()
        sceneBundle = null
        // After the composition is gone, so no onDispose meets a cleared view model.
        architectureComponents.onDetached()
        detachRenderer()
        if (hwnd != 0L) {
            if (dev.nucleusframework.window.tao.ffi.NativeTaoWindowsDndBridge.isLoaded) {
                dev.nucleusframework.window.tao.ffi.NativeTaoWindowsDndBridge
                    .nativeRevoke(hwnd)
            }
            NativeTaoWindowsDecoBridge.nativeUninstallDecoration(hwnd)
            hwnd = 0L
        }
    }

    private fun canRebuildRenderer(): Boolean {
        val context = directContext ?: return false
        return attachmentHandle != 0L &&
            popupRenderers.size == liveNativePopupLayers.size &&
            !nativeViewBlending.isInUse &&
            !hasWindowsTextureImports(context)
    }

    private fun rebuildRenderer(surfaceHwnd: Long) {
        mirrorWanted = false
        mirrorEnabled = false
        attachRenderer(surfaceHwnd)
        NativeTaoGlBridge.nativeResize(attachmentHandle, widthPx, heightPx, scale)
        publishWindowsTextureHost()
        fullRepaintPending = true
        forcePresentOnce = true
    }

    private fun detachRenderer() {
        rendererHosts.remove(this)
        if (directContext != null) {
            // Belt for TextureView imports a leaked composition may still hold:
            // scene.close() above released the leases of every live one. They
            // must go before the context they were adopted into.
            directContext?.let(::releaseWindowsTextureImports)
            windowsTextureHostState.value = null
            directContext?.close()
            directContext = null
            attachedHostCount.decrementAndGet()
        }
        if (attachmentHandle != 0L) {
            NativeTaoGlBridge.nativeDetach(attachmentHandle)
            attachmentHandle = 0L
        }
    }

    internal companion object {
        // Only touched on the Tao event-loop thread, between render passes.
        private val rendererHosts = linkedSetOf<TaoComposeSceneHostWindows>()

        private var recoveryPending = false

        private fun recoverDisplay() {
            val hosts = rendererHosts.toList()
            val recreated =
                runCatching { resetRenderers(hosts) }
                    .onFailure {
                        windowsHostLogger.log(java.util.logging.Level.WARNING, "Failed to rebuild EGL renderers", it)
                    }.getOrDefault(false)
            if (!recreated) {
                TaoApplication.reportGraphicsDeviceLost(recovered = false)
                return
            }

            recoveryPending = true
            finishDisplayRecovery(hosts, System.nanoTime() + TimeUnit.SECONDS.toNanos(10))
        }

        private fun finishDisplayRecovery(
            hosts: List<TaoComposeSceneHostWindows>,
            deadlineNanos: Long,
        ) {
            val liveHosts = hosts.filter { it in rendererHosts }
            if (liveHosts.isEmpty()) {
                recoveryPending = false
                return
            }

            // DWM may still be restoring composition after EGL is available again.
            val alphaFailure =
                liveHosts
                    .asSequence()
                    .filter { it.fullyTransparent }
                    .map { NativeTaoWindowsDecoBridge.nativeRestoreTransparency(it.hwnd) }
                    .firstOrNull { it < 0 }
            if (alphaFailure != null && System.nanoTime() < deadlineNanos) {
                DelayScheduler.schedule({
                    TaoMainDispatcher.dispatch(EmptyCoroutineContext) {
                        finishDisplayRecovery(hosts, deadlineNanos)
                    }
                }, 200, TimeUnit.MILLISECONDS)
                return
            }

            recoveryPending = false
            if (alphaFailure != null) {
                windowsHostLogger.warning("Failed to restore DWM transparency: 0x" + alphaFailure.toUInt().toString(16))
                TaoApplication.reportGraphicsDeviceLost(recovered = false)
                return
            }
            for (host in liveHosts) {
                host.graphicsDeviceLost = false
                host.window.requestRedraw()
            }
            TaoApplication.reportGraphicsDeviceLost(recovered = true)
        }

        private fun resetRenderers(hosts: List<TaoComposeSceneHostWindows>): Boolean {
            if (hosts.isEmpty() || hosts.any { !it.canRebuildRenderer() }) return false

            val handles = hosts.map { it.attachmentHandle }.toLongArray()
            val surfaces = handles.map(NativeTaoGlBridge::nativeRenderSurfaceHandle)
            for (host in hosts) {
                host.graphicsDeviceLost = true
                host.liveNativePopupLayers.toList().forEach { it.releasePanelForGraphicsRecovery() }
                host.directContext?.abandon()
            }
            var retired = false
            try {
                for (host in hosts) host.attachmentHandle = 0L
                for (host in hosts) host.detachRenderer()
                retired = NativeTaoGlBridge.nativeResetDisplay(handles)
                if (!retired) return false
            } finally {
                if (!retired) {
                    for ((index, host) in hosts.withIndex()) {
                        host.attachmentHandle = handles[index]
                    }
                }
            }

            for ((index, host) in hosts.withIndex()) {
                host.rebuildRenderer(surfaces[index])
            }
            return true
        }

        /** Delay of the confirmation present after a show — see [attach]. */
        private const val SHOW_CONFIRM_PRESENT_MILLIS = 100L

        /**
         * `-Dnucleus.tao.windowsFrameMirror=false` never mirrors frames into
         * DirectComposition, for a driver that shows the mirror black over a
         * fine window. Moves are then answered with a repaint, as on a GPU
         * without mirror support. Read once.
         */
        private val frameMirrorEnabled: Boolean =
            System.getProperty("nucleus.tao.windowsFrameMirror", "true").toBoolean()

        /**
         * Floor between two frames painted from inside `DoDragDrop`'s modal
         * loop — see [OutboundDragPump]. ~8 ms leaves headroom above 120 Hz
         * while still collapsing the burst of mouse-move callbacks Windows
         * fires between two VBlanks.
         */
        private const val MIN_DRAG_FRAME_INTERVAL_NANOS: Long = 8_000_000L

        /** Frame period assumed until two back-to-back presents measured one (#755). */
        private const val DEFAULT_PRESENT_PERIOD_NS = 16_666_667L

        /**
         * Shortest interval taken for one display frame (a 480 Hz panel is ~2.1 ms).
         * The longest is 1.5x the current period: two refreshes (a slow frame,
         * 30 fps content on a 60 Hz panel) would drift it otherwise.
         */
        private const val MIN_PRESENT_PERIOD_NS = 2_000_000L

        /** Weight of the running average of the present period. */
        private const val PERIOD_SMOOTHING = 8L

        // Wire scales — must match Rust `CURSOR_FIXED_SCALE` and
        // `TOUCH_FORCE_FIXED_SCALE` in `events.rs`.
        private const val TOUCH_POSITION_SCALE: Float = 1024f
        private const val TOUCH_FORCE_SCALE: Float = 10_000f

        /**
         * Trackpad pinch (Ctrl+wheel → magnify) wire scale — matches Rust
         * `TRACKPAD_VALUE_FIXED_SCALE` in `events.rs`.
         */
        private const val TRACKPAD_VALUE_SCALE: Float = 10_000f

        /**
         * Live attached-host count across the JVM. When > 1, every host
         * shares the process with at least one sibling that owns its own
         * EGLContext and DirectContext (e.g., main window + DecoratedDialog).
         * Skia's per-DirectContext GL state cache can drift any time the
         * other host's onRedrawRequested swaps the EGL binding behind our
         * back, so we resetGLAll on every frame entry in that regime.
         * The flag-gated path stays for the single-host case to keep the
         * single-window hot path cheap.
         *
         * internal: standalone popup hosts (TaoStandalonePopupHost) share
         * the process EGL context too and register themselves here so window
         * hosts re-sync their Skia GL state cache.
         */
        internal val attachedHostCount =
            java
                .util
                .concurrent
                .atomic
                .AtomicInteger(0)
    }
}

@OptIn(InternalComposeUiApi::class)
private class WindowsTaoPlatformContext(
    private val windowHandle: Long,
    private val topInsetPx: () -> Int,
    /** Live px-per-dp factor of the owning scene — see [TaoPlatformContextBase.sceneScale]. */
    private val scaleProvider: () -> Float,
    override val windowInfo: androidx.compose.ui.platform.WindowInfo,
    override val architectureComponentsOwner: androidx.compose.ui.platform.PlatformArchitectureComponentsOwner,
    override val semanticsOwnerListener: androidx.compose.ui.platform.PlatformContext.SemanticsOwnerListener? = null,
    override val dragAndDropManager: androidx.compose.ui.platform.PlatformDragAndDropManager,
    override val textToolbar: androidx.compose.ui.platform.TextToolbar,
    /** Publishes the active text-input session to the host's [TaoImeSession] (#558). */
    private val onInputSession: (androidx.compose.ui.platform.PlatformTextInputMethodRequest?) -> Unit = {},
    // #559: forwarded to Compose so `CanvasLayersComposeScene` picks the
    // alpha-aware dialog-scrim blend mode (`BlendMode.SrcAtop`) on windows
    // created with `transparent = true` — same as Compose Desktop's
    // `DesktopPlatformContext` forwarding `windowContext.isWindowTransparent`.
    override val isWindowTransparent: Boolean = false,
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
     * Keeps IMM32 anchored to the caret for as long as a field owns the input
     * (#558).
     *
     * The macOS twin also has to activate the view's `NSTextInputContext`
     * first; Windows needs no such step, because the HWND already owns an
     * input context. So this only mirrors the caret rect, through the same
     * `nativeSetImeRect` contract.
     */
    @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
    override suspend fun startInputMethod(
        request: androidx.compose.ui.platform.PlatformTextInputMethodRequest,
    ): Nothing {
        onInputSession(request)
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
                awaitCancellation()
            }
        } finally {
            onInputSession(null)
        }
    }

    override fun setPointerIcon(pointerIcon: androidx.compose.ui.input.pointer.PointerIcon) {
        NativeTaoBridge.setCursorIcon(
            windowHandle,
            mapPointerIcon(pointerIcon),
        )
    }

    private fun mapPointerIcon(icon: androidx.compose.ui.input.pointer.PointerIcon): Int = icon.toTaoCursorIconCode()
}

/** `NativeView` pointer type / button codes (see `TaoNativeViewHost.dispatchPointerToNative`). */
private const val NATIVE_POINTER_PRESS = 1
private const val NATIVE_SECONDARY_BUTTON = 2
private const val NATIVE_MIDDLE_BUTTON = 3

/** Bits of `NativeTaoWindowsNativeViewBridge.nativeQueryPointerButtons`. */
private const val WIN32_LBUTTON_BIT = 1
private const val WIN32_RBUTTON_BIT = 2
private const val WIN32_MBUTTON_BIT = 4

/** How long after an overlay button event its main-HWND replay may arrive. */
private const val OVERLAY_ECHO_WINDOW_NANOS = 500_000_000L

/** How far the replayed position may sit from the overlay's, in px. */
private const val OVERLAY_ECHO_SLACK_PX = 2f

private val windowsHostLogger: java.util.logging.Logger =
    java.util.logging.Logger
        .getLogger(TaoComposeSceneHostWindows::class.java.name)
