package dev.nucleusframework.window.tao.scene

import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.DefaultArchitectureComponentsOwner
import androidx.compose.ui.platform.PlatformArchitectureComponentsOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.enableSavedStateHandles
import androidx.navigationevent.NavigationEventInput

/**
 * One window's [PlatformArchitectureComponentsOwner]: the `ViewModelStoreOwner`,
 * `LifecycleOwner`, `SavedStateRegistryOwner` and back-navigation dispatcher
 * that `LocalViewModelStoreOwner`, `LocalLifecycleOwner` and
 * `LocalSavedStateRegistryOwner` resolve to inside its scene.
 *
 * A scene whose `PlatformContext` does not override
 * `architectureComponentsOwner` gets Compose's single process-wide owner,
 * forever `RESUMED`. Every window then shares one `ViewModelStore`, so
 * `viewModel { }` returns another window's instance, and a view model is never
 * cleared when its window closes. Compose Desktop avoids that by giving each
 * `ComposeContainer` its own owner; this is the Tao counterpart, with the same
 * lifecycle rules (`ComposeContainer.updateLifecycleState`):
 *
 * - `CREATED` before [onAttached] and while minimized,
 * - `RESUMED` while focused, `STARTED` otherwise,
 * - `CREATED` again from [onDetaching], so `ON_PAUSE` and `ON_STOP` reach
 *   observers while the content is still composed,
 * - `DESTROYED` after [onDetached], which clears the view models; the host
 *   calls it once the scene is closed, as `ComposeContainer.dispose` does.
 *
 * Wayland gives a client no way to learn that its window was minimized by the
 * compositor (xdg-shell has no minimized state), so there a window minimized
 * from outside stays `STARTED` or `RESUMED`; only the focus change is seen.
 *
 * Popup layers and standalone popups need nothing of their own: they replay
 * their owner window's composition locals, so they share its owner, as the
 * popup layers of a `ComposeContainer` do.
 *
 * Threading: every method must run on the Tao main thread, which the
 * lifecycle main-thread check recognises (see `LifecycleMainDispatcherPriming`).
 * Tests pass `enforceMainThread = false` instead of priming that check.
 */
@OptIn(InternalComposeUiApi::class)
internal class TaoArchitectureComponents(
    enforceMainThread: Boolean = true,
) {
    val owner: DefaultArchitectureComponentsOwner =
        DefaultArchitectureComponentsOwner(enforceMainThread = enforceMainThread)
            .apply { enableSavedStateHandles() }

    private val backInput = BackKeyInput()

    init {
        owner.navigationEventDispatcher.addInput(backInput)
    }

    private var isAttached = false
    private var isDetaching = false
    private var isDetached = false
    private var isMinimized = false
    private var isFocused = false

    /** The window is on screen and its scene is live. */
    fun onAttached(
        focused: Boolean,
        minimized: Boolean,
    ) {
        isAttached = true
        isFocused = focused
        isMinimized = minimized
        updateLifecycleState()
    }

    /**
     * The window is about to go: drops to `CREATED` while its content is still
     * composed, so lifecycle observers stop before the scene is torn down.
     */
    fun onDetaching() {
        isDetaching = true
        updateLifecycleState()
    }

    /** The window and its scene are gone: moves to `DESTROYED`, which clears its view models. Terminal. */
    fun onDetached() {
        isDetached = true
        updateLifecycleState()
    }

    fun onFocusChanged(focused: Boolean) {
        isFocused = focused
        updateLifecycleState()
    }

    fun onMinimizedChanged(minimized: Boolean) {
        isMinimized = minimized
        updateLifecycleState()
    }

    /**
     * Last stop of a key event nothing in the window consumed: an Escape press
     * completes a back navigation, which runs `BackHandler`, pops a `NavDisplay`
     * and is also how Compose dismisses a focusable `Popup` or a `Dialog`.
     * Returns whether [event] was one, handled or not, as Compose Desktop does
     * (`ComposeSceneMediator.onKeyEvent`).
     */
    fun onUnhandledKeyEvent(event: KeyEvent): Boolean {
        if (isDetaching || isDetached) return false
        if (event.type != KeyEventType.KeyDown || event.key != Key.Escape) return false
        backInput.back()
        return true
    }

    private fun updateLifecycleState() {
        // DESTROYED is terminal: a late focus or minimize event must not try to
        // move a destroyed lifecycle, which LifecycleRegistry rejects.
        if (owner.lifecycle.currentState == Lifecycle.State.DESTROYED) return
        // LifecycleRegistry refuses INITIALIZED -> DESTROYED, the path of a
        // window destroyed before it was ever attached.
        if (isDetached && owner.lifecycle.currentState == Lifecycle.State.INITIALIZED) {
            owner.setLifecycleState(Lifecycle.State.CREATED)
        }
        owner.setLifecycleState(
            when {
                isDetached -> Lifecycle.State.DESTROYED
                isDetaching || !isAttached || isMinimized -> Lifecycle.State.CREATED
                isFocused -> Lifecycle.State.RESUMED
                else -> Lifecycle.State.STARTED
            },
        )
    }
}

/** The keyboard's back navigation. Compose's own `BackNavigationEventInput` is internal. */
private class BackKeyInput : NavigationEventInput() {
    fun back() = dispatchOnBackCompleted()
}
