package dev.nucleusframework.window.tao.popup

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.platform.PlatformDragAndDropManager
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.scene.ComposeScene
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import dev.nucleusframework.graalvm.annotations.NativeImageAccess
import dev.nucleusframework.window.tao.GlobalLayoutDirection
import dev.nucleusframework.window.tao.GraphicsRecoveryHost
import dev.nucleusframework.window.tao.LinuxGraphicsRecovery
import dev.nucleusframework.window.tao.TaoCursorIcon
import dev.nucleusframework.window.tao.TaoDnDDiagnostics
import dev.nucleusframework.window.tao.TaoDragCursor
import dev.nucleusframework.window.tao.dispatch.TaoMainDispatcher
import dev.nucleusframework.window.tao.dnd.TaoDragAndDropManager
import dev.nucleusframework.window.tao.dnd.TaoSceneDnD
import dev.nucleusframework.window.tao.event.dispatchAwtShapedScroll
import dev.nucleusframework.window.tao.event.dispatchNativeKeyEvent
import dev.nucleusframework.window.tao.event.linuxWheelToAwtScrollEvent
import dev.nucleusframework.window.tao.ffi.NativeTaoEglBridge
import dev.nucleusframework.window.tao.ffi.PopupNativeBridgeLinux
import dev.nucleusframework.window.tao.ffi.TaoNativeWireFormat
import dev.nucleusframework.window.tao.releaseGlTextureImports
import dev.nucleusframework.window.tao.scene.LocalTaoGlTextureHost
import dev.nucleusframework.window.tao.scene.TaoGlTextureHost
import dev.nucleusframework.window.tao.scene.TaoPlatformContextBase
import dev.nucleusframework.window.tao.scene.TaoSceneBundle
import dev.nucleusframework.window.tao.scene.canvasLayersSceneBundle
import dev.nucleusframework.window.tao.scene.preservingEglBinding
import dev.nucleusframework.window.tao.scene.renderGlFrame
import dev.nucleusframework.window.tao.scene.withEglContextCurrent
import org.jetbrains.skia.DirectContext
import org.jetbrains.skia.GLAssembledInterface
import org.jetbrains.skia.makeGLWithInterface
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.math.roundToInt

/**
 * Standalone transparent popup surface (Linux): a top-level, ownerless,
 * override-redirect ARGB32 X11 window driving its own Compose scene — the
 * Linux counterpart of [TaoStandalonePopupHost] (Windows) and
 * [TaoStandalonePopupHostMac]. Works on X11 sessions and, through XWayland,
 * on Wayland sessions too (even while the app itself is a native Wayland
 * client — the panel is an independent X client on its own connection).
 *
 * Differences from the Windows host:
 *  - No headless bootstrap and no shared process context: the Linux EGL
 *    convention is one private context per attachment
 *    (`NativeTaoEglBridge.nativeAttachX11`), so there are no sibling
 *    surfaces to `resetGLAll` against.
 *  - `eglSwapInterval(0)`: presents must never block the Tao main thread
 *    on the compositor's vsync; frame pacing is our own 60 fps pacer,
 *    same as the Windows DComp path.
 *
 * Threading: construction and every public method must run on the Tao main
 * thread (the composable wrapper guarantees this) — it owns both the X
 * command connection and the panel's EGL context. Input callbacks arrive
 * on the panel's X event thread and hop to the main thread before touching
 * the scene.
 */
@OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class)
internal class TaoStandalonePopupHostLinux :
    StandalonePopupHost,
    GraphicsRecoveryHost {
    override val isValid: Boolean

    private var panel: Long = 0
    private val dragCursor = TaoDragCursor { code -> PopupNativeBridgeLinux.nativeSetPanelCursor(panel, code) }
    private var attachment: Long = 0
    private var directContext: DirectContext? = null
    private var sceneBundle: TaoSceneBundle? = null
    private val scene: ComposeScene? get() = sceneBundle?.scene
    private var disposed = false

    /** Between a graphics device loss and the rebuild of this panel's context (#1045). */
    private var graphicsDeviceLost = false

    /**
     * `Xft.dpi`-derived: the panel lives in the X11 coordinate space, which
     * under XWayland is logical — GDK's Wayland monitor scale would mis-size
     * it. Captured once; live DPI changes are NOT tracked.
     */
    override val scale: Float

    private var widthPx: Int = 1
    private var heightPx: Int = 1

    override var onPreviewKeyEvent: ((KeyEvent) -> Boolean)? = null
    override var onKeyEvent: ((KeyEvent) -> Boolean)? = null

    private val flushingDispatcher = FlushingDispatcher()
    private val windowInfo = StandalonePopupWindowInfo()

    private val framePump = StandaloneFramePump { renderNow() }
    private var nextFrameNs = 0L
    private var visible = false

    /**
     * Handle for `TextureView`s composed inside this panel. Published as **state**,
     * like the window scene and popup layers: the composition reads it, so
     * dropping it in [dispose] takes effect instead of leaving a live composition
     * importing onto a context that is about to be destroyed.
     *
     * Declared **before** [init], which publishes into it: Kotlin runs property
     * initializers and `init` blocks in declaration order, so a state declared
     * below would still be null when the panel comes up.
     */
    private val glTextureHostState: MutableState<TaoGlTextureHost?> = mutableStateOf(null)

    init {
        var valid = false
        var panelScale = 1f
        // The bring-up below leaves the panel's EGL context current, and it runs
        // wherever the panel was composed — `TaoStandalonePopup` builds the host
        // from `remember {}`, so for a panel added to a live window that is inside
        // the window scene's render pass. Put back whatever binding we displace,
        // or the remainder of that frame draws into this 1x1 panel context; see
        // [preservingEglBinding].
        preservingEglBinding {
            if (!PopupNativeBridgeLinux.isLoaded || !NativeTaoEglBridge.isLoaded) {
                logger.warning("Standalone popup unavailable: native bridges not loaded")
            } else if (!PopupNativeBridgeLinux.nativeIsAvailable()) {
                logger.warning("Standalone popup unavailable: no X server (DISPLAY unset, no XWayland?)")
            } else {
                panelScale = PopupNativeBridgeLinux.nativeScale()
                panel =
                    PopupNativeBridgeLinux.nativeCreatePanel(
                        xPx = HIDDEN_X_PX,
                        yPx = HIDDEN_Y_PX,
                        widthPx = 1,
                        heightPx = 1,
                    )
                valid = attachGpu(panelScale)
            }
        }
        scale = panelScale
        isValid = valid
        if (valid) LinuxGraphicsRecovery.register(this)
    }

    /**
     * EGL attach + Skia context + scene, once the X11 panel exists. Returns
     * whether the panel came up; releases everything it allocated when it did
     * not. Runs inside [preservingEglBinding] — the attach leaves this panel's
     * context current on the calling thread.
     */
    private fun attachGpu(panelScale: Float): Boolean {
        if (panel == 0L) {
            logger.warning("Standalone popup unavailable: panel creation failed (no ARGB visual?)")
            return false
        }
        attachment =
            NativeTaoEglBridge.nativeAttachX11(
                displayPtr = PopupNativeBridgeLinux.nativeDisplayPtr(),
                xid = PopupNativeBridgeLinux.nativeWindowXid(panel),
                widthPx = 1,
                heightPx = 1,
            )
        if (attachment == 0L) {
            logger.warning("Standalone popup unavailable: EGL attach failed")
            PopupNativeBridgeLinux.nativeRelease(panel)
            panel = 0
            return false
        }
        // attachX11 left the context current with swap interval 1;
        // never block the Tao main thread on the compositor's vsync.
        NativeTaoEglBridge.nativeSetSwapInterval(attachment, 0)
        directContext =
            runCatching {
                val intf =
                    GLAssembledInterface.createFromNativePointers(
                        0L,
                        NativeTaoEglBridge.nativeGetProcAddrFunctionPointer(),
                    )
                DirectContext.makeGLWithInterface(intf)
            }.getOrNull()
        if (directContext == null) {
            logger.warning("Standalone popup unavailable: Skia DirectContext creation failed")
            NativeTaoEglBridge.nativeDetach(attachment)
            attachment = 0
            PopupNativeBridgeLinux.nativeRelease(panel)
            panel = 0
            return false
        }
        val dndManager =
            TaoDragAndDropManager(
                getRootNode = { scene!!.rootDragAndDropNode },
            )
        sceneBundle =
            canvasLayersSceneBundle(
                coroutineContext = flushingDispatcher,
                density = Density(panelScale),
                layoutDirection = GlobalLayoutDirection,
                size = IntSize(1, 1),
                platformContext = StandalonePopupPlatformContext(dndManager),
                requestFrame = { scheduleRender() },
            )
        PopupNativeBridgeLinux.nativeSetEventCallback(panel, PanelEventCallback())
        publishGlTextureHost()
        registerInboundDnD()
        logger.fine { "Standalone popup panel ready (panel=$panel, scale=$panelScale)" }
        return true
    }

    override fun setContent(content: @Composable () -> Unit) {
        // Initial composition dispatches coroutines (LaunchedEffects) into the
        // scene dispatcher; rendering inline from those would race the apply
        // pass still on the stack. Same guard as the input entry points below.
        framePump.nonReentrant { scene?.setContent(content = content) }
        scheduleRender()
    }

    /**
     * This panel owns its EGL and Skia contexts, so `TextureView`s inside it
     * import onto those rather than a window scene's.
     */
    @Composable
    override fun ProvidePanelLocals(content: @Composable () -> Unit) {
        CompositionLocalProvider(LocalTaoGlTextureHost provides glTextureHostState.value) {
            content()
        }
    }

    private fun publishGlTextureHost() {
        val ctx = directContext ?: return
        if (attachment == 0L) return
        glTextureHostState.value =
            object : TaoGlTextureHost {
                override val directContext: DirectContext = ctx

                // Read live: 0 once the panel disposed, so a late disposal can't
                // bind (nor dereference) a freed attachment.
                override fun <T> withContextCurrent(block: () -> T): T? = withEglContextCurrent(attachment, block)
            }
    }

    /** Logical (dp) screen position and size of the panel. */
    override fun setFrame(
        xDp: Float,
        yDp: Float,
        widthDp: Float,
        heightDp: Float,
    ) {
        if (!isValid) return
        val x = (xDp * scale).roundToInt()
        val y = (yDp * scale).roundToInt()
        val w = (widthDp * scale).roundToInt().coerceAtLeast(1)
        val h = (heightDp * scale).roundToInt().coerceAtLeast(1)
        PopupNativeBridgeLinux.nativeSetFrameOnScreen(
            panel = panel,
            xPx = x,
            yPx = y,
            widthPx = w,
            heightPx = h,
        )
        if (w != widthPx || h != heightPx) {
            widthPx = w
            heightPx = h
            // X11 EGL surfaces follow the window; this refreshes the cached size.
            NativeTaoEglBridge.nativeResize(attachment, w, h, scale)
            scene?.size = IntSize(w, h)
            windowInfo.containerSizeState = IntSize(w, h)
        }
        scheduleRender()
    }

    override fun setVisible(visible: Boolean) {
        if (!isValid || visible == this.visible) return
        this.visible = visible
        if (visible) {
            PopupNativeBridgeLinux.nativeSetPanelVisible(panel, true)
            scheduleRender()
        } else {
            dragCursor.cancel()
            // Restore the arrow before unmapping so a text-field I-beam
            // doesn't linger over whatever ends up under the pointer.
            PopupNativeBridgeLinux.nativeSetPanelCursor(panel, TaoCursorIcon.DEFAULT)
            PopupNativeBridgeLinux.nativeSetPanelVisible(panel, false)
        }
    }

    override fun setFocusable(focusable: Boolean) {
        if (!isValid) return
        PopupNativeBridgeLinux.nativeSetFocusable(panel, focusable)
    }

    override fun setOutsideClickListener(listener: (() -> Unit)?) {
        if (!isValid) return
        if (listener != null) {
            PopupNativeBridgeLinux.nativeInstallOutsideClickMonitor(panel, PanelOutsideClickListener(listener))
        } else {
            PopupNativeBridgeLinux.nativeUninstallOutsideClickMonitor(panel)
        }
    }

    /**
     * Named inner class so GraalVM JNI reachability metadata can register
     * the implementor (same pattern as the Windows/macOS hosts).
     */
    private class PanelOutsideClickListener(
        private val listener: () -> Unit,
    ) : PopupNativeBridgeLinux.OutsideClickListener {
        @NativeImageAccess(jni = true)
        override fun onOutsideClick(
            type: Int,
            button: Int,
        ) {
            // Arrives on the panel's X event thread.
            TaoMainDispatcher.dispatch(EmptyCoroutineContext) { listener() }
        }
    }

    override fun dispose() {
        if (!isValid || disposed) return
        disposed = true
        framePump.disposed = true
        LinuxGraphicsRecovery.unregister(this)
        revokeInboundDnD()
        PopupNativeBridgeLinux.nativeUninstallOutsideClickMonitor(panel)
        PopupNativeBridgeLinux.nativeSetEventCallback(panel, null)
        // Teardown binds this panel's context for the Skia frees below and then
        // destroys it, and it arrives from `DisposableEffect.onDispose` — i.e.
        // from the caller's composition, inside the window scene's render pass.
        // Restoring the binding we displace is what keeps the remainder of that
        // frame (glyph-atlas uploads, flushAndSubmit) from running with a
        // destroyed context: it would fail silently and leave the window unable
        // to raster new text until something rebuilt its surface.
        preservingEglBinding {
            // Drop the TextureView handle before the context it points at dies.
            glTextureHostState.value = null
            sceneBundle?.close()
            sceneBundle = null
            NativeTaoEglBridge.nativeMakeCurrent(attachment)
            // Belt for imports a leaked composition may still hold; scene.close()
            // above released the leases of every live one.
            directContext?.let(::releaseGlTextureImports)
            directContext?.close()
            directContext = null
            NativeTaoEglBridge.nativeDetach(attachment)
            attachment = 0
        }
        PopupNativeBridgeLinux.nativeRelease(panel)
        panel = 0
    }

    // ── Rendering ─────────────────────────────────────────────────────────

    private fun scheduleRender() {
        framePump.schedule()
    }

    private fun renderNow() {
        if (disposed || graphicsDeviceLost) return
        val ctx = directContext ?: return
        val bundle = sceneBundle ?: return
        if (widthPx <= 0 || heightPx <= 0) return

        // Keep the scene's coroutine work (recomposer steps, effects) moving
        // even while hidden — only the GPU part is skipped below.
        flushingDispatcher.drain()
        if (!visible) return

        // Pace self-invalidating content (animations): swap interval is 0,
        // so an unthrottled invalidate->render loop would spin the Tao
        // thread at 100%. Pacing runs on an ABSOLUTE deadline (nextFrameNs)
        // so scheduling latency doesn't accumulate as drift, and the frame
        // clock is fed evenly spaced timestamps.
        val now = System.nanoTime()
        if (now < nextFrameNs) {
            pacer.schedule(
                { scheduleRender() },
                nextFrameNs - now,
                TimeUnit.NANOSECONDS,
            )
            return
        }
        // Resynchronize after an idle gap; otherwise stay on the fixed grid.
        val frameNs = if (now - nextFrameNs > FRAME_INTERVAL_NS) now else nextFrameNs
        nextFrameNs = frameNs + FRAME_INTERVAL_NS

        // Drain queued main-thread work before the frame. The scene's frame
        // clock is ticked inside `bundle.render` (FrameRecomposer.performFrame)
        // with the paced `frameNs` timestamp, so withFrameNanos-driven
        // animations are fed evenly spaced times for smooth motion.
        flushingDispatcher.drain()

        // Context-neutral, like the bring-up: whatever bound the thread's context
        // before this render task gets it back.
        preservingEglBinding<Unit> {
            NativeTaoEglBridge.nativeMakeCurrent(attachment)
            if (reportedLoss()) return@preservingEglBinding
            // The attachment owns a private EGL context that only this host's
            // Skia DirectContext ever touches — no resetGLAll needed (unlike the
            // Windows shared-process-context path).
            renderGlFrame(
                widthPx = widthPx,
                heightPx = heightPx,
                directContext = ctx,
                clearColorArgb = 0x00000000,
                // Per-pixel-alpha popup surface (no-op on Linux today, but the
                // alpha mode must be stated — see renderGlFrame).
                windowTransparent = true,
                present = { NativeTaoEglBridge.nativePresent(attachment) },
            ) { canvas, _ ->
                bundle.render(canvas, frameNs)
            }
            reportedLoss()
        }
    }

    // ── Graphics device loss (#1045) ──────────────────────────────────────

    /** Checks the panel's (current) context for a loss; on one, hands the panel to the recovery. */
    private fun reportedLoss(): Boolean {
        val status = NativeTaoEglBridge.nativeContextLossStatus(attachment)
        if (status == 0) return false
        if (!graphicsDeviceLost) {
            graphicsDeviceLost = true
            LinuxGraphicsRecovery.deviceLost(this, status)
        }
        return true
    }

    override fun canRecoverGraphics(): Boolean = isValid && !disposed

    override fun stopGraphics() {
        graphicsDeviceLost = true
    }

    /**
     * Drops the lost EGL and Skia contexts and keeps the X11 panel and the
     * scene; the rebuild attaches a fresh context to the same panel window.
     */
    override fun releaseGraphics(): () -> Unit {
        if (attachment != 0L) {
            glTextureHostState.value = null
            preservingEglBinding {
                NativeTaoEglBridge.nativeMakeCurrent(attachment)
                directContext?.abandon()
                directContext?.let(::releaseGlTextureImports)
                directContext?.close()
                directContext = null
                NativeTaoEglBridge.nativeDetach(attachment)
                attachment = 0
            }
        }
        return { preservingEglBinding { reattachEgl() } }
    }

    private fun reattachEgl() {
        if (disposed || panel == 0L || attachment != 0L) return
        val handle =
            NativeTaoEglBridge.nativeAttachX11(
                displayPtr = PopupNativeBridgeLinux.nativeDisplayPtr(),
                xid = PopupNativeBridgeLinux.nativeWindowXid(panel),
                widthPx = widthPx.coerceAtLeast(1),
                heightPx = heightPx.coerceAtLeast(1),
            )
        check(handle != 0L) { "standalone panel EGL context not recreated" }
        NativeTaoEglBridge.nativeSetSwapInterval(handle, 0)
        val ctx =
            runCatching {
                val intf =
                    GLAssembledInterface.createFromNativePointers(
                        0L,
                        NativeTaoEglBridge.nativeGetProcAddrFunctionPointer(),
                    )
                DirectContext.makeGLWithInterface(intf)
            }.getOrNull()
        if (ctx == null) {
            NativeTaoEglBridge.nativeDetach(handle)
            error("standalone panel Skia context not recreated")
        }
        attachment = handle
        directContext = ctx
        NativeTaoEglBridge.nativeResize(handle, widthPx.coerceAtLeast(1), heightPx.coerceAtLeast(1), scale)
        publishGlTextureHost()
    }

    override fun resumeGraphics() {
        graphicsDeviceLost = false
        scheduleRender()
    }

    // ── Input ─────────────────────────────────────────────────────────────

    /**
     * Arrives on the panel's X event thread; every scene interaction hops
     * to the Tao main thread (the scene is not thread-safe). Once there, the
     * scene dispatch runs inside `framePump.nonReentrant`: a drag gesture can
     * force a measure pass synchronously (scrollbar drag →
     * `LazyListState.onScroll` → `forceRemeasure`), and a coroutine dispatched
     * from within it must post the next frame instead of rendering inline.
     */
    private inner class PanelEventCallback : PopupNativeBridgeLinux.EventCallback {
        @NativeImageAccess(jni = true)
        override fun onPointerEvent(
            type: Int,
            x: Float,
            y: Float,
            button: Int,
            modifiers: Int,
        ) {
            TaoMainDispatcher.dispatch(EmptyCoroutineContext) {
                val sc = scene ?: return@dispatch
                if (disposed) return@dispatch
                val pointerButton =
                    when (button) {
                        TaoNativeWireFormat.BUTTON_PRIMARY -> PointerButton.Primary
                        TaoNativeWireFormat.BUTTON_SECONDARY -> PointerButton.Secondary
                        else -> null
                    }
                val eventType =
                    when (type) {
                        TaoNativeWireFormat.PTR_DOWN -> PointerEventType.Press
                        TaoNativeWireFormat.PTR_UP -> PointerEventType.Release
                        else -> PointerEventType.Move
                    }
                if (pointerButton == PointerButton.Primary && eventType != PointerEventType.Move) {
                    dragCursor.onPrimaryButton(eventType == PointerEventType.Press)
                }
                framePump.nonReentrant {
                    sc.sendPointerEvent(
                        eventType = eventType,
                        position = Offset(x, y),
                        type = PointerType.Mouse,
                        button = pointerButton,
                    )
                }
            }
        }

        @NativeImageAccess(jni = true)
        override fun onScroll(
            x: Float,
            y: Float,
            dx: Float,
            dy: Float,
        ) {
            TaoMainDispatcher.dispatch(EmptyCoroutineContext) {
                if (disposed) return@dispatch
                framePump.nonReentrant {
                    scene?.dispatchAwtShapedScroll(x, y, linuxWheelToAwtScrollEvent(dx, dy))
                }
            }
        }

        @NativeImageAccess(jni = true)
        override fun onKeyEvent(
            type: Int,
            vkCode: Int,
            codePoint: Int,
            modifiers: Int,
            isRepeat: Boolean,
        ) {
            TaoMainDispatcher.dispatch(EmptyCoroutineContext) {
                if (disposed) return@dispatch
                framePump.nonReentrant {
                    scene?.dispatchNativeKeyEvent(
                        type = type,
                        vkCode = vkCode,
                        codePoint = codePoint,
                        modifiers = modifiers,
                        isRepeat = isRepeat,
                        onPreviewKeyEvent = onPreviewKeyEvent,
                        onKeyEvent = onKeyEvent,
                    )
                }
            }
        }
    }

    // ── Inbound drag-and-drop ─────────────────────────────────────────────
    //
    // The panel is a raw X11 window, not a GtkWindow, so NativeTaoLinuxDndBridge
    // cannot hang gtk_drag_dest_set on it. Register an XDND helper on the
    // panel XID instead — same TaoSceneDnD dispatch as the Windows/macOS
    // standalone hosts (#605).

    @OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class)
    private fun registerInboundDnD() {
        if (!PopupNativeBridgeLinux.isLoaded) {
            TaoDnDDiagnostics.log("linux standalone popup DnD lib not loaded — inbound disabled")
            return
        }
        if (panel == 0L) {
            TaoDnDDiagnostics.log("linux standalone popup has no panel — inbound disabled")
            return
        }
        PopupNativeBridgeLinux.nativeSetDnDCallback(panel, InboundDnDCallback())
        TaoDnDDiagnostics.log("linux standalone popup XDND callback installed")
    }

    private fun revokeInboundDnD() {
        if (!PopupNativeBridgeLinux.isLoaded || panel == 0L) return
        PopupNativeBridgeLinux.nativeSetDnDCallback(panel, null)
    }

    /**
     * Named (non-anonymous) callback class so GraalVM JNI reachability metadata
     * can register it explicitly — same constraint as the DecoratedWindow host.
     *
     * JNI arrives on the panel's X event thread. Hop async onto Tao main
     * like pointer events — the dispatcher queue keeps enter/over/drop in
     * order. [XdndStatus] uses an optimistic COPY when the source offers
     * files, a URI or text: a tray popup is a drop zone, and blocking the event thread
     * for Compose would deadlock dispose.
     */
    @OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class)
    private inner class InboundDnDCallback : PopupNativeBridgeLinux.DnDCallback {
        private fun node() = scene?.rootDragAndDropNode

        private fun onMain(block: () -> Unit) {
            TaoMainDispatcher.dispatch(EmptyCoroutineContext) {
                if (!disposed) block()
            }
        }

        @NativeImageAccess(jni = true)
        override fun onDragEnter(
            handle: Long,
            x: Int,
            y: Int,
            modState: Int,
            hasData: Boolean,
        ): Int {
            TaoDnDDiagnostics.log("linux standalone popup onDragEnter x=$x y=$y hasData=$hasData")
            if (!hasData) return PopupNativeBridgeLinux.DROP_EFFECT_NONE
            onMain { TaoSceneDnD.onDragEnter(node(), x, y) }
            return PopupNativeBridgeLinux.DROP_EFFECT_COPY
        }

        @NativeImageAccess(jni = true)
        override fun onDragOver(
            handle: Long,
            x: Int,
            y: Int,
            modState: Int,
            hasData: Boolean,
        ): Int {
            onMain { TaoSceneDnD.onDragOver(node(), x, y) }
            return PopupNativeBridgeLinux.DROP_EFFECT_COPY
        }

        @NativeImageAccess(jni = true)
        override fun onDragLeave(handle: Long) {
            TaoDnDDiagnostics.log("linux standalone popup onDragLeave")
            onMain { TaoSceneDnD.onDragLeave(node()) }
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
        ): Int {
            TaoDnDDiagnostics.log(
                "linux standalone popup onDrop x=$x y=$y files=${files?.size ?: 0} " +
                    "text=${text != null} uris=${uris?.size ?: 0}",
            )
            val data = TaoSceneDnD.inboundPayload(files = files, text = text, uris = uris)
            onMain { TaoSceneDnD.onDrop(node(), x, y, data) }
            return PopupNativeBridgeLinux.DROP_EFFECT_COPY
        }
    }

    // ── Platform plumbing ─────────────────────────────────────────────────

    private inner class StandalonePopupPlatformContext(
        override val dragAndDropManager: PlatformDragAndDropManager,
    ) : TaoPlatformContextBase() {
        override val sceneScale: Float get() = this@TaoStandalonePopupHostLinux.scale

        override val windowInfo: WindowInfo get() = this@TaoStandalonePopupHostLinux.windowInfo

        // Standalone popup surfaces are always per-pixel transparent, so
        // dialog scrims must use the alpha-aware blend (#559).
        override val isWindowTransparent: Boolean get() = true

        override fun setPointerIcon(pointerIcon: PointerIcon) {
            if (!isValid || disposed) return
            dragCursor.setIcon(pointerIcon)
        }
    }

    private inner class FlushingDispatcher : kotlinx.coroutines.CoroutineDispatcher() {
        private val queue = ConcurrentLinkedQueue<Runnable>()

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            queue.add(block)
            scheduleRender()
        }

        fun drain() {
            var remaining = queue.size
            while (remaining-- > 0) {
                val runnable = queue.poll() ?: break
                runnable.run()
            }
        }
    }

    private class StandalonePopupWindowInfo : WindowInfo {
        var containerSizeState: IntSize = IntSize(1, 1)
        override val isWindowFocused: Boolean get() = true
        override val containerSize: IntSize get() = containerSizeState
    }

    private companion object {
        val logger: java.util.logging.Logger =
            java.util.logging.Logger
                .getLogger(TaoStandalonePopupHostLinux::class.java.name)

        const val HIDDEN_X_PX: Int = -32_000
        const val HIDDEN_Y_PX: Int = -32_000
        const val FRAME_INTERVAL_NS: Long = 1_000_000_000L / 60

        val pacer =
            Executors.newSingleThreadScheduledExecutor { r ->
                Thread(r, "TaoStandalonePopupPacer").apply { isDaemon = true }
            }
    }
}
