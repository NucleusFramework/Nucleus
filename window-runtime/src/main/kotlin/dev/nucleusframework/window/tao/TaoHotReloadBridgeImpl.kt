package dev.nucleusframework.window.tao

import dev.nucleusframework.window.tao.dispatch.TaoMainDispatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.consumeAsFlow
import kotlinx.coroutines.launch
import org.jetbrains.compose.devtools.api.WindowsState
import org.jetbrains.compose.reload.ExperimentalHotReloadApi
import org.jetbrains.compose.reload.agent.orchestration
import org.jetbrains.compose.reload.agent.sendAsync
import org.jetbrains.compose.reload.core.WindowId
import org.jetbrains.compose.reload.orchestration.OrchestrationMessage
import org.jetbrains.compose.reload.orchestration.OrchestrationMessage.ScreenshotRequest
import org.jetbrains.compose.reload.orchestration.OrchestrationMessage.ScreenshotResult
import org.jetbrains.compose.reload.orchestration.OrchestrationMessage.SemanticTreeRequest
import org.jetbrains.compose.reload.orchestration.OrchestrationMessage.SemanticTreeResult
import org.jetbrains.compose.reload.orchestration.OrchestrationMessage.UIAction
import org.jetbrains.compose.reload.orchestration.OrchestrationMessage.UIActionRequest
import org.jetbrains.compose.reload.orchestration.OrchestrationMessage.UIActionResult
import org.jetbrains.compose.reload.orchestration.OrchestrationMessage.WindowResizeRequest
import org.jetbrains.compose.reload.orchestration.OrchestrationMessage.WindowResizeResult
import org.jetbrains.compose.reload.orchestration.asFlow
import org.jetbrains.skia.EncodedImageFormat
import java.util.logging.Level
import kotlin.math.roundToInt

/**
 * Concrete [TaoHotReloadBridge], loaded reflectively by [TaoHotReloadIntegration]
 * only when Compose Hot Reload is active (`compose.reload.isActive == "true"`),
 * which is also when the hot-reload artifacts land on the runtime classpath.
 *
 * Mirrors `org.jetbrains.compose.reload.jvm.startWindowManager` (the AWT-based
 * tracker in `hot-reload-runtime-jvm`), but driven by Tao window callbacks
 * instead of `java.awt.Window` listeners — the Tao backend has no AWT windows
 * for the agent's auto-instrumentation to attach to.
 *
 * Coordinates are converted from Tao's **physical** pixels to the **logical**
 * pixels the dev-tools sidecar expects (matching AWT's `window.x/width`, which
 * `startWindowManager` sends verbatim). Fractional HiDPI scales may drift a
 * few pixels; integer scales are exact.
 *
 * Version-skew safety: this class compiles against the catalog's hot-reload
 * version, but the runtime classes come from whatever agent the user's Compose
 * plugin launched — and the orchestration API is not binary-stable across
 * releases (e.g. `WindowsState.WindowState` gained a `title` parameter in
 * 1.2.0 and dropped the old constructor). Every entry point is guarded: the
 * first [LinkageError] (or any other failure) permanently disables tracking
 * for that window, so the sidecar merely stops following it — the app itself
 * must never be taken down by dev tooling.
 */
internal class TaoHotReloadBridgeImpl : TaoHotReloadBridge {
    override fun trackWindow(
        window: TaoWindow,
        title: String?,
        alwaysOnTop: Boolean,
        content: () -> TaoWindowContent?,
    ) {
        // [title] is the one the window opened with (TaoWindow has no getter):
        // the MCP's `list_windows` shows it, so an agent can tell windows apart.
        val windowId = WindowId.create()
        // Conflated channel: coalesce bursts of move/resize events (GTK fires
        // one per pixel of a drag) into a single WindowsState update, exactly
        // like the AWT tracker's `Channel.CONFLATED` + `conflate()`.
        val windowState = Channel<WindowsState.WindowState?>(Channel.CONFLATED)

        // One-shot kill switch: flipped on the first failure inside a Tao
        // callback (see class KDoc). Closing the channel also ends the pump.
        var broken = false

        fun guarded(block: () -> Unit) {
            if (broken) return
            try {
                block()
            } catch (
                @Suppress("TooGenericExceptionCaught") t: Throwable, // kill switch: any failure disables the bridge
            ) {
                broken = true
                windowState.close()
                hotReloadLogger.log(java.util.logging.Level.FINE, "Tao hot-reload bridge disabled after failure", t)
            }
        }

        // Pump channel → orchestration WindowsState. Runs on the orchestration
        // task's dispatcher (off the Tao main thread). `null` removes the
        // window (minimize/hide/destroy) — matches AWT's `broadcastGone`.
        orchestration.subtask {
            windowState.consumeAsFlow().conflate().collect { state ->
                orchestration.update(WindowsState) { current ->
                    val windows =
                        if (state == null) {
                            current.windows - windowId
                        } else {
                            current.windows + (windowId to state)
                        }
                    WindowsState(windows)
                }
            }
        }

        fun toLogical(physical: Int): Int = (physical / window.scaleFactor).roundToInt()

        /**
         * Reads the live outer rect and pushes a conflated state update. A hidden or minimized window still
         * reports moves and resizes; publishing them would put a sidecar on screen for a window nobody sees.
         */
        fun broadcastActiveState() {
            if (!window.shownRequested || window.isMinimized) return
            val bounds = window.outerBoundsPx() ?: return
            // [x, y, width, height] physical px → logical.
            val x = toLogical(bounds[BOUNDS_X].toInt())
            val y = toLogical(bounds[BOUNDS_Y].toInt())
            val w = toLogical(bounds[BOUNDS_WIDTH].toInt())
            val h = toLogical(bounds[BOUNDS_HEIGHT].toInt())
            if (w <= 0 || h <= 0) return
            windowState.trySendBlocking(
                WindowsState.WindowState(
                    x = x,
                    y = y,
                    width = w,
                    height = h,
                    isAlwaysOnTop = alwaysOnTop,
                    title = title,
                ),
            )
            OrchestrationMessage
                .ApplicationWindowPositioned(
                    windowId,
                    x,
                    y,
                    w,
                    h,
                    isAlwaysOnTop = alwaysOnTop,
                ).sendAsync()
        }

        fun broadcastGone() {
            windowState.trySendBlocking(null)
            OrchestrationMessage.ApplicationWindowGone(windowId).sendAsync()
        }

        // Initial state: outerBoundsPx is null until the window is mapped, so
        // the first meaningful broadcast happens via onResized (fires right
        // after onWindowReady with the mapped size). Still try once in case
        // geometry is already available.
        guarded { broadcastActiveState() }

        window.onMoved { _, _ -> guarded { broadcastActiveState() } }
        window.onResized { _, _ -> guarded { broadcastActiveState() } }
        window.onFocusChanged { focused ->
            if (focused) {
                guarded {
                    // Sidecar brings itself toFront() on this.
                    OrchestrationMessage.ApplicationWindowGainedFocus(windowId).sendAsync()
                    broadcastActiveState()
                }
            }
        }
        window.onMinimizedChanged { minimized ->
            guarded { if (minimized) broadcastGone() else broadcastActiveState() }
        }
        val scope = CoroutineScope(SupervisorJob() + TaoMainDispatcher)
        window.onDestroyed { scope.cancel() }
        window.onVisibilityChanged {
            scope.launch { guarded { if (window.shownRequested) broadcastActiveState() else broadcastGone() } }
        }
        window.onDestroyed { guarded { broadcastGone() } }

        answerWindowRequests(scope, window, windowId, content)
    }

    /**
     * Answers the agent's requests aimed at [windowId] (or at every window) — what
     * `DevelopmentEntryPoint` does for an AWT window, which a Tao window never goes
     * through (#972). Collected on the Tao main thread, where the scene and its
     * semantics live; stopped when the window is destroyed. Each request kind is
     * collected on its own, so one the running agent does not know (an older
     * hot-reload version) disables only that kind.
     */
    @OptIn(ExperimentalHotReloadApi::class)
    private fun answerWindowRequests(
        scope: CoroutineScope,
        window: TaoWindow,
        windowId: WindowId,
        content: () -> TaoWindowContent?,
    ) {
        fun ours(target: WindowId?) = target == null || target == windowId

        fun answer(
            kind: String,
            respond: suspend () -> Unit,
        ) {
            scope.launch {
                try {
                    respond()
                } catch (e: CancellationException) {
                    throw e
                } catch (
                    @Suppress("TooGenericExceptionCaught") t: Throwable, // dev tooling must never take the app down
                ) {
                    hotReloadLogger.log(Level.FINE, "Tao hot-reload $kind requests disabled after failure", t)
                }
            }
        }

        answer("screenshot") {
            orchestration.asFlow().collect { request ->
                if (request is ScreenshotRequest && ours(request.windowId)) {
                    screenshot(request, windowId, content()).sendAsync()
                }
            }
        }
        answer("semantic tree") {
            orchestration.asFlow().collect { request ->
                if (request is SemanticTreeRequest && ours(request.windowId)) {
                    val roots = semanticsRoots(content()?.semanticsOwners.orEmpty())
                    SemanticTreeResult(request.messageId, semanticForestJson(roots), windowId).sendAsync()
                }
            }
        }
        answer("UI action") {
            orchestration.asFlow().collect { request ->
                if (request is UIActionRequest && ours(request.windowId)) {
                    uiAction(request, windowId, content()).sendAsync()
                }
            }
        }
        answer("resize") {
            orchestration.asFlow().collect { request ->
                if (request is WindowResizeRequest && request.windowId == windowId) {
                    resize(request, window).sendAsync()
                }
            }
        }
    }
}

@OptIn(ExperimentalHotReloadApi::class)
private fun screenshot(
    request: ScreenshotRequest,
    windowId: WindowId,
    content: TaoWindowContent?,
): ScreenshotResult {
    fun failure(message: String) =
        ScreenshotResult(request.messageId, isSuccess = false, errorMessage = message, windowId = windowId)

    val image = content?.capture() ?: return failure("Window content not available yet")
    val png =
        image.use { it.encodeToData(EncodedImageFormat.PNG)?.use { data -> data.bytes } }
            ?: return failure("PNG encoding failed")
    return ScreenshotResult(request.messageId, format = "png", data = png, windowId = windowId)
}

@OptIn(ExperimentalHotReloadApi::class)
private fun uiAction(
    request: UIActionRequest,
    windowId: WindowId,
    content: TaoWindowContent?,
): UIActionResult {
    val action =
        when (val action = request.action) {
            UIAction.Click -> TaoUiAction.Click
            UIAction.LongClick -> TaoUiAction.LongClick
            is UIAction.SetText -> TaoUiAction.SetText(action.text)
            is UIAction.ScrollBy -> TaoUiAction.ScrollBy(action.deltaX, action.deltaY)
            is UIAction.ScrollToIndex -> TaoUiAction.ScrollToIndex(action.index)
        }
    val error =
        try {
            performUiAction(semanticsRoots(content?.semanticsOwners.orEmpty()), request.nodeId, action)
        } catch (
            // The app's own handler threw: reported to the caller, as Hot Reload does.
            @Suppress("TooGenericExceptionCaught") e: Exception,
        ) {
            "UI action failed: ${e.message}"
        }
    return UIActionResult(request.messageId, isSuccess = error == null, errorMessage = error, windowId = windowId)
}

/** Sets the content size in logical pixels: what AWT's `Window.setSize` amounts to for a Nucleus-drawn frame. */
@OptIn(ExperimentalHotReloadApi::class)
private fun resize(
    request: WindowResizeRequest,
    window: TaoWindow,
): WindowResizeResult {
    if (request.width <= 0 || request.height <= 0) {
        return WindowResizeResult(
            request.messageId,
            isSuccess = false,
            errorMessage = "Invalid window size ${request.width}x${request.height}: width and height must be positive",
        )
    }
    window.setInnerSize(request.width.toDouble(), request.height.toDouble())
    return WindowResizeResult(request.messageId)
}

private val hotReloadLogger: java.util.logging.Logger =
    java.util.logging.Logger
        .getLogger("dev.nucleusframework.window.tao.hotReload")

// Indices into the [x, y, width, height] array returned by TaoWindow.outerBoundsPx().
private const val BOUNDS_X = 0
private const val BOUNDS_Y = 1
private const val BOUNDS_WIDTH = 2
private const val BOUNDS_HEIGHT = 3
