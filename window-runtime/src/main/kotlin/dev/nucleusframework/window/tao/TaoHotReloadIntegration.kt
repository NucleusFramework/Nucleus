package dev.nucleusframework.window.tao

import androidx.compose.runtime.Composable
import androidx.compose.ui.semantics.SemanticsOwner
import dev.nucleusframework.window.tao.a11y.TaoSemanticsObserver
import dev.nucleusframework.window.tao.scene.AbstractTaoComposeSceneHost
import org.jetbrains.skia.Image
import java.util.concurrent.ConcurrentHashMap

/**
 * Bridges the Tao windowing backend to JetBrains Compose Hot Reload.
 *
 * Compose Hot Reload's runtime assumes an AWT windowing model: a window manager
 * (`org.jetbrains.compose.reload.jvm.startWindowManager`) installs
 * `ComponentListener`s on each `java.awt.Window` to publish its geometry into
 * the orchestration `WindowsState` — which the separate dev-tools process uses
 * to position its sidecar window next to the app's. The Tao backend owns its
 * own windows (Tao/GTK/Win32/AppKit via JNI) and has no `java.awt.Window`, so
 * nobody publishes geometry and the sidecar never appears.
 *
 * [trackWindow] fixes that by feeding Tao window callbacks into the same
 * `WindowsState` orchestration state, so the dev-tools sidecar follows the Tao
 * window exactly like it follows an AWT `ComposeWindow`.
 *
 * The same AWT assumption leaves the agent's window requests unanswered
 * (#972): screenshots, the semantic tree, UI actions and resizes are handled by
 * `DevelopmentEntryPoint(window: java.awt.Window)` only, so the MCP's
 * `take_screenshot` / `get_semantic_tree` / `click` / `resize_window` timed out
 * on a Tao window. The bridge answers them for every tracked window, from the
 * [TaoWindowContent] its platform path registers with [attachContent].
 *
 * This object stays on the hot path (called from [openDecoratedWindow]) so it
 * must never reference any hot-reload class directly: those live in artifacts
 * (`hot-reload-agent`, `-core`, `-orchestration`, `-devtools-api`) that are
 * only on the runtime classpath under the hot-reload agent. When hot reload is
 * inactive (`compose.reload.isActive != "true"`, the property the agent sets),
 * [bridge] is `null` and every method is a no-op / pass-through. When active,
 * the agent has already placed those artifacts on the classpath, so we load
 * [TaoHotReloadBridgeImpl] reflectively. Mirrors [LifecycleMainDispatcherPriming].
 */
internal object TaoHotReloadIntegration {
    private val active: Boolean = System.getProperty("compose.reload.isActive") == "true"

    private val bridge: TaoHotReloadBridge? =
        if (active) {
            runCatching {
                Class
                    .forName("dev.nucleusframework.window.tao.TaoHotReloadBridgeImpl")
                    .getDeclaredConstructor()
                    .newInstance() as TaoHotReloadBridge
            }.getOrNull()
        } else {
            null
        }

    /** True when running under the Compose Hot Reload agent and the bridge loaded. */
    val isActive: Boolean get() = bridge != null

    /**
     * Hook for wrapping scene content in a hot-reload entry point. Currently a
     * pass-through: see the class KDoc for why we don't wrap in
     * `DevelopmentEntryPoint` here. Kept as an indirection at the
     * [openDecoratedWindow] call site so a wrapper can be introduced later
     * without touching every platform path.
     */
    @Composable
    fun wrapContent(content: @Composable () -> Unit): Unit = content()

    /**
     * Publishes [window]'s geometry into the hot-reload orchestration
     * `WindowsState` so the dev-tools sidecar can follow it. No-op when hot
     * reload is inactive. [title] / [alwaysOnTop] are captured from the
     * `openDecoratedWindow` call site (TaoWindow exposes no getters for them).
     *
     * Failure-proof: the runtime hot-reload classes come from the agent and can
     * be a different (binary-incompatible) version than the one the bridge was
     * compiled against — a broken bridge must degrade to "no sidecar tracking",
     * never crash the app. See [TaoHotReloadBridgeImpl].
     */
    fun trackWindow(
        window: TaoWindow,
        title: String?,
        alwaysOnTop: Boolean,
    ) {
        val bridge = bridge ?: return
        runCatching { bridge.trackWindow(window, title, alwaysOnTop) { contents[window] } }
        window.onDestroyed { contents.remove(window) }
    }

    /** Each tracked window's content, registered by its platform path once its host exists. Empty when inactive. */
    private val contents = ConcurrentHashMap<TaoWindow, TaoWindowContent>()

    /**
     * Registers what the agent's window requests read from [window]: its [host]'s scene and the semantics roots
     * [semantics] follows. No-op when hot reload is inactive.
     */
    fun attachContent(
        window: TaoWindow,
        host: AbstractTaoComposeSceneHost,
        semantics: TaoSemanticsObserver,
    ) {
        if (bridge == null) return
        contents[window] = TaoWindowContent(host, semantics)
    }
}

/** What the hot-reload bridge reads from one Tao window. Main thread only. */
internal class TaoWindowContent(
    private val host: AbstractTaoComposeSceneHost,
    private val semantics: TaoSemanticsObserver,
) {
    /** The window's semantics roots: its content, then its open dialogs and popups. */
    val semanticsOwners: List<SemanticsOwner> get() = semantics.semanticsOwners

    /** The window's content in window pixels, `null` while it has none. */
    fun capture(): Image? = host.captureContent()
}

/**
 * Hot-reload bridge surface. Implemented by [TaoHotReloadBridgeImpl], loaded
 * reflectively only when hot reload is active (and thus the hot-reload
 * artifacts are on the classpath). Kept free of hot-reload type references so
 * it can be loaded unconditionally.
 */
internal interface TaoHotReloadBridge {
    /** [content] is read on each request: `null` until the window's platform path registers it. */
    fun trackWindow(
        window: TaoWindow,
        title: String?,
        alwaysOnTop: Boolean,
        content: () -> TaoWindowContent?,
    )
}
