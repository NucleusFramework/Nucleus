// #636: the window/dialog openers below are `@ComposableOpenTarget(-1)` with a
// `@UiComposable` content lambda — callable from any applier, always composing
// UI — so a non-UI composable called in the caller's scope cannot reclassify
// the window content. ktlint's `annotation` and `function-type-modifier-spacing`
// rules contradict each other on the resulting two-annotation parameter type.
@file:Suppress("MagicNumber", "ktlint:standard:annotation")

package dev.nucleusframework.window.tao

import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ComposableOpenTarget
import androidx.compose.runtime.CompositionLocalContext
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.UiComposable
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.isSpecified
import androidx.compose.ui.window.DialogState
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.WindowState
import androidx.compose.ui.window.rememberDialogState
import androidx.compose.ui.window.rememberWindowState
import dev.nucleusframework.core.runtime.Platform
import dev.nucleusframework.window.DecoratedDialogState
import dev.nucleusframework.window.LocalModalDialogCount
import dev.nucleusframework.window.tao.ffi.NativeTaoBridge
import dev.nucleusframework.window.tao.ffi.NativeTaoMacOsDecoBridge
import dev.nucleusframework.window.tao.ffi.NativeTaoWindowsDecoBridge
import kotlinx.coroutines.delay

/**
 * Tao-backed equivalent of the legacy AWT backend's `DecoratedDialog`.
 *
 * Same parameter set and rendering pipeline as the AWT-based backends:
 * non-resizable by default, close-only chrome via [DialogTitleBar].
 *
 * On every platform the dialog establishes a native owner relationship
 * with the enclosing [DecoratedWindow] — `SetWindowLongPtrW(GWLP_HWNDPARENT)`
 * on Win32, `[NSWindow addChildWindow:ordered:]` on AppKit, and
 * `gtk_window_set_transient_for` on Linux/GTK. The dialog sits above its
 * owner in z-order, follows it across minimisation / Spaces / workspace
 * switches, stays out of the taskbar, and disappears with it.
 *
 * The dialog is modal over its parent while it is visible (#832), like
 * Compose Desktop's `DialogWindow`. On Windows the parent is disabled
 * natively (`EnableWindow`, as `DialogBox` does): it takes no click, key or
 * title-bar drag, and a click on it beeps and flashes the dialog. Elsewhere
 * the parent's content is covered by an input blocker. For a secondary window
 * that leaves its owner usable, use a [SatelliteWindow]. The parent is
 * captured from [LocalTaoWindow] at the call site, so a `DecoratedDialog`
 * declared outside any [DecoratedWindow] degrades cleanly to a regular
 * top-level.
 */
@Suppress("LongParameterList", "FunctionNaming", "LongMethod")
@Composable
@ComposableOpenTarget(-1)
public fun ApplicationScope.DecoratedDialog(
    onCloseRequest: () -> Unit,
    state: DialogState = rememberDialogState(),
    visible: Boolean = true,
    title: String = "",
    icon: Painter? = null,
    resizable: Boolean = false,
    enabled: Boolean = true,
    focusable: Boolean = true,
    onPreviewKeyEvent: (KeyEvent) -> Boolean = { false },
    onKeyEvent: (KeyEvent) -> Boolean = { false },
    // Parent composition locals bridged into the dialog's own ComposeScene from
    // the first composition. Forwarded to the underlying [DecoratedWindow] so the
    // dialog content sees the parent window's theme/user locals without
    // hijacking popup routing. See [LocalTaoCompositionLocalContextBridge].
    compositionLocalContext: CompositionLocalContext? = null,
    /**
     * Let the platform draw the title bar and frame (#841); see
     * [DecoratedWindow]. [dev.nucleusframework.window.DialogTitleBar] then
     * shows no close button and reserves no room for it.
     */
    systemDecorations: Boolean = false,
    content: @Composable @UiComposable TaoDecoratedDialogScope.() -> Unit,
) {
    // Captured in the parent's composition: `LocalTaoWindow.current` here is
    // the enclosing DecoratedWindow's TaoWindow, not the dialog's own window
    // (which doesn't exist yet).
    val parent = LocalTaoWindow.current

    val latestContent by rememberUpdatedState(content)
    val latestOnClose by rememberUpdatedState(onCloseRequest)

    // Resolve the initial position synchronously at composition time so
    // [DecoratedWindow]'s position effect (which runs before the visible
    // effect) sees an Absolute position and applies it before show(). Doing
    // the centring later via a LaunchedEffect inside the dialog's content
    // composition produced a visible glitch — the window briefly appeared
    // at Tao's default origin before being moved to the centre. `remember`
    // keys on `parent` only: subsequent recompositions don't re-centre, in
    // line with how Compose Desktop's DialogWindow only honours its
    // initial position.
    //
    // macOS is handled differently — see [applyDialogOwnerRelationship].
    // AppKit's `addChildWindow:` makes the child visible at its current
    // frame, which races with the Compose-side `setOuterPosition`; the
    // native bridge centres atomically right before `addChildWindow:` to
    // avoid the flash, so we don't pre-compute a position here.
    val autoCenterRequested = state.position !is WindowPosition.Absolute
    val sizeSpecified = state.size.width.isSpecified && state.size.height.isSpecified
    val initialPosition = remember(parent) { initialDialogPosition(state, parent, sizeSpecified) }

    // DialogState only carries size + position; reuse the WindowState plumbing
    // of DecoratedWindow underneath and forward changes both ways.
    val windowState =
        rememberWindowState(
            size = state.size,
            position = initialPosition,
        )

    // Set once the native owner relationship is in place. On macOS that step
    // centres the dialog natively, at whatever size its frame has at that
    // moment; the wrap-content recentre below waits for it so it always has
    // the last word — run first, it was undone by a native centring of the
    // creation-size frame (top edge left at the parent's top, #546).
    val ownerApplied = remember { mutableStateOf(false) }

    // The dialog's own window, published by its content once it exists.
    val dialogWindow = remember { mutableStateOf<TaoWindow?>(null) }

    DecoratedWindow(
        onCloseRequest = {
            // Just delegate: the user callback typically toggles the `showDialog`
            // state, which removes this DecoratedDialog from composition and
            // triggers our DisposableEffect.onDispose. That's where the modal
            // teardown (parent re-enable + focus handoff) actually runs — both
            // the X click path and a pure state-toggle path share that single
            // cleanup, so there's no asymmetry.
            latestOnClose()
        },
        state = windowState,
        title = title,
        icon = icon,
        minimumSize = null,
        visible = visible,
        resizable = resizable,
        // The dialog chrome is close-only ([DialogTitleBar]); keep the native
        // macOS traffic-lights in step (#504).
        minimizable = false,
        maximizable = false,
        enabled = enabled,
        focusable = focusable,
        alwaysOnTop = false,
        isDialog = true,
        onPreviewKeyEvent = onPreviewKeyEvent,
        onKeyEvent = onKeyEvent,
        compositionLocalContext = compositionLocalContext,
        systemDecorations = systemDecorations,
        content = {
            val windowScope = this
            val dialogScope =
                remember(windowScope) {
                    object : TaoDecoratedDialogScope, ColumnScope by windowScope {
                        override val window: TaoWindow = windowScope.window
                        override val state: DecoratedDialogState
                            get() = DecoratedDialogState.of(active = windowScope.state.isActive)
                    }
                }

            // Native owner relationship. Runs inside the dialog's composition,
            // so `windowScope.window` is the dialog's TaoWindow and its HWND
            // is already resolvable via [TaoWindow.nativeHandle].
            // macOS: `addChildWindow:` orders the child front, so a
            // wrap-content dialog waits until it may be shown at its measured
            // size (#532) — it centres natively at that size, too. Elsewhere
            // the owner goes on at once: GTK places a transient at map time.
            val sizePolicy = windowScope.window.resolvedSizePolicy()
            val ownerReady = Platform.Current != Platform.MacOS || sizePolicy.showReady.value
            DisposableEffect(windowScope.window, parent, ownerReady) {
                if (ownerReady) {
                    applyWindowOwnerRelationship(
                        child = windowScope.window,
                        owner = parent,
                        autoCenter = autoCenterRequested,
                    )
                    ownerApplied.value = true
                    dialogWindow.value = windowScope.window
                }
                onDispose { /* native handle destruction restores focus to owner */ }
            }

            with(dialogScope) { latestContent() }
        },
    )

    // Modality (#832). The parent's in-scene input blocker counts the modal
    // dialogs over it; one composed outside any window lands on
    // GlobalModalDialogCount and blocks every window.
    val parentModalCount = LocalModalDialogCount.current
    DisposableEffect(parentModalCount, visible) {
        if (!visible) return@DisposableEffect onDispose { }
        parentModalCount.value++
        onDispose { parentModalCount.value-- }
    }
    // Native modality. Declared after DecoratedWindow on purpose: Compose
    // disposes effects in reverse order, so the owner is enabled again before
    // the dialog window is hidden or closed, and the platform hands the owner
    // the activation back.
    DisposableEffect(parent, dialogWindow.value, visible) {
        val owner = parent
        if (owner == null || dialogWindow.value == null || !visible) return@DisposableEffect onDispose { }
        val dialog = dialogWindow.value
        TaoWindowModality.block(owner)
        onDispose { TaoWindowModality.unblock(owner, dialog) }
    }

    // Bidirectional bridge between DialogState and the WindowState plumbed
    // into the underlying DecoratedWindow.
    LaunchedEffect(windowState.size) {
        if (state.size != windowState.size) state.size = windowState.size
    }
    val centring = remember { DialogCentring(windowState, state) }
    CenterOnParentEffects(parent, windowState, centring, autoCenterRequested, ownerApplied.value)
    LaunchedEffect(windowState.position) {
        val p = windowState.position
        if (p is WindowPosition.Absolute) centring.reportMove(p)
    }
    LaunchedEffect(state.size) {
        if (state.size != windowState.size) windowState.size = state.size
    }
    LaunchedEffect(state.position) {
        centring.applyAppRequest()
    }
}

/**
 * The position handed to the underlying window at creation: the explicit
 * [WindowPosition.Absolute], else the parent's centre (Windows / Linux —
 * macOS centres natively, see [applyWindowOwnerRelationship]).
 *
 * Wrap-content dialogs (#532) don't know their height yet — a centre computed
 * against `Dp.Unspecified` is wrong. With a parent, [DialogCentring] centres
 * once the measured size lands, so the window gets `PlatformDefault` rather
 * than an alignment it would resolve against the *screen* (#546). Without one
 * the screen is the reference, as AWT's `setLocationRelativeTo(null)`: the
 * window's own wrap-content path resolves the alignment at the real size.
 */
private fun initialDialogPosition(
    state: DialogState,
    parent: TaoWindow?,
    sizeSpecified: Boolean,
): WindowPosition {
    val explicit = state.position
    if (explicit is WindowPosition.Absolute) return explicit
    if (!sizeSpecified) {
        return when {
            parent != null -> WindowPosition.PlatformDefault
            explicit is WindowPosition.Aligned -> explicit
            else -> WindowPosition.Aligned(Alignment.Center)
        }
    }
    val centered =
        when (Platform.Current) {
            Platform.Windows -> centerOnParentWindows(parent, state.size.width.value, state.size.height.value)
            Platform.Linux -> centerOnParentFromBounds(parent, state.size.width.value, state.size.height.value)
            else -> null
        } ?: return explicit
    state.position = centered
    return centered
}

/**
 * Centres a wrap-content dialog on [parent] once its measured size lands
 * (#546) — one-shot, since [windowState]'s size also follows every user
 * resize.
 *
 * X11 places windows on its own time: a dialog opened along with its parent
 * reads an empty frame for it, or the one it was mapped with before the window
 * manager moved it, and stayed at the corner of the screen for good. There, any
 * auto-centred dialog follows its parent for as long as it may still be placed.
 */
@Composable
private fun CenterOnParentEffects(
    parent: TaoWindow?,
    windowState: WindowState,
    centring: DialogCentring,
    autoCenterRequested: Boolean,
    ownerApplied: Boolean,
) {
    val autoCenter = remember { autoCenterRequested }
    val pending =
        remember {
            mutableStateOf(autoCenter && !(windowState.size.width.isSpecified && windowState.size.height.isSpecified))
        }
    LaunchedEffect(windowState.size, ownerApplied) {
        if (pending.value && ownerApplied) {
            pending.value = !centring.centreOn(parent)
        }
    }
    LaunchedEffect(pending.value, ownerApplied) {
        if (Platform.Current != Platform.Linux || !autoCenter || pending.value || !ownerApplied) return@LaunchedEffect
        if (parent == null || !parent.canPlaceOnScreen) return@LaunchedEffect
        var parentFrame: List<Long>? = null
        repeat(PARENT_PLACEMENT_POLLS) {
            if (centring.superseded) return@LaunchedEffect
            val frame = parent.outerBoundsPx()?.toList()?.takeIf { parent.hasRealFrame() }
            if (frame != null && frame != parentFrame) {
                centring.centreOn(parent)
                parentFrame = frame
            }
            delay(PARENT_PLACEMENT_POLL_MS)
        }
    }
}

/** ~1.5 s, the time `awaitMappedOnX11` allows a window to be mapped. */
private const val PARENT_PLACEMENT_POLLS = 60
private const val PARENT_PLACEMENT_POLL_MS = 25L

/**
 * Every write this file makes to the position of a dialog's [state], so that one
 * the app makes stands out: [state] also receives the moves the platform
 * reports, through [windowState].
 */
private class DialogCentring(
    private val windowState: WindowState,
    private val state: DialogState,
) {
    private var published: WindowPosition = state.position

    /** Whether the app has positioned the dialog itself: it is not centred any more. */
    var superseded = false
        private set

    private fun appRequest(): WindowPosition.Absolute? =
        (state.position as? WindowPosition.Absolute)?.takeIf { it != published && it != windowState.position }

    /** Publishes a move of the window, unless the app has asked for a position since. */
    fun reportMove(position: WindowPosition.Absolute) {
        if (appRequest() == null) publish(position)
    }

    /** Hands the window a position the app wrote to [state]. */
    fun applyAppRequest() {
        val position = appRequest() ?: return
        superseded = true
        published = position
        windowState.position = position
    }

    /**
     * Centres the dialog on [parent] once [windowState] carries its measured
     * size (#546). `true` once done, or once the app has positioned the dialog
     * instead — the caller retries until then.
     */
    fun centreOn(parent: TaoWindow?): Boolean {
        applyAppRequest()
        if (superseded) return true
        val size = windowState.size
        if (!size.width.isSpecified || !size.height.isSpecified) return false
        val centered = centerOnParent(parent, size.width.value, size.height.value)
        if (centered != null) {
            windowState.position = centered
            publish(centered)
        }
        return true
    }

    private fun publish(position: WindowPosition) {
        published = position
        if (state.position != position) state.position = position
    }
}

/**
 * [WindowPosition.Absolute] centring a [dialogWidthDp] × [dialogHeightDp]
 * window on [parent], or `null` without a realised parent.
 */
private fun centerOnParent(
    parent: TaoWindow?,
    dialogWidthDp: Float,
    dialogHeightDp: Float,
): WindowPosition.Absolute? =
    when (Platform.Current) {
        Platform.Windows -> centerOnParentWindows(parent, dialogWidthDp, dialogHeightDp)
        Platform.Linux, Platform.MacOS -> centerOnParentFromBounds(parent, dialogWidthDp, dialogHeightDp)
        else -> null
    }

/**
 * Wires the native owner relationship between [child] and [owner].
 *
 * Shared by [DecoratedDialog] and [SatelliteWindow]: both want the same
 * secondary-window semantics — the child sits above its owner in z-order,
 * follows it across minimisation / Spaces / workspace switches, stays out of
 * the taskbar, and disappears with it — while the owner stays interactive.
 *
 * Modality is not part of it: a dialog layers it on top through
 * [TaoWindowModality] (#832), a satellite leaves its owner usable.
 *
 * On macOS `addChildWindow:ordered:` gives us the right behaviour (owner
 * stays usable, child stays above) but it also makes the child visible at
 * its current frame — we therefore pass [autoCenter] through so the native
 * side can pre-position the child on the owner's centre atomically right
 * before `addChildWindow:` makes it appear, avoiding a one-frame flash at
 * Tao's default origin. Satellites resolve their own anchored position
 * instead and pass `false`.
 *
 * Re-invoking with a different [owner] reparents the child (AppKit tears the
 * previous `addChildWindow:` down itself, Win32 and GTK overwrite the owner),
 * without moving it.
 *
 * No-op when the relevant bridge or the owner is unavailable.
 */
internal fun applyWindowOwnerRelationship(
    child: TaoWindow,
    owner: TaoWindow?,
    autoCenter: Boolean,
    /**
     * Whether the platform may take [child] down together with [owner] — the
     * JDialog behaviour a dialog wants. A satellite passes `false`: it outlives
     * the window it is anchored to, since the workspace hands it to another
     * one when that window closes.
     */
    destroyWithOwner: Boolean = true,
) {
    if (owner == null) return

    when (Platform.Current) {
        Platform.Windows -> {
            if (!NativeTaoWindowsDecoBridge.isLoaded) return
            val childHwnd = child.nativeHandle
            val ownerHwnd = owner.nativeHandle
            if (childHwnd == 0L || ownerHwnd == 0L) return
            NativeTaoWindowsDecoBridge.nativeSetOwner(childHwnd, ownerHwnd)
        }
        Platform.MacOS -> {
            if (!NativeTaoMacOsDecoBridge.isLoaded) return
            val childView = child.nativeHandle
            val ownerView = owner.nativeHandle
            if (childView == 0L || ownerView == 0L) return
            NativeTaoMacOsDecoBridge.nativeSetOwner(childView, ownerView, autoCenter)
        }
        Platform.Linux -> {
            // GTK route: `gtk_window_set_transient_for` covers z-order /
            // minimisation / focus return; `skip_taskbar_hint` and
            // `destroy_with_parent` round out the JDialog semantics. The
            // actual positioning is already done synchronously on the JVM side
            // (see [centerOnParentFromBounds]) before the child window is shown,
            // so we don't need a native pre-position step like macOS.
            NativeTaoBridge.nativeLinuxSetDialogOwner(child.handle, owner.handle, destroyWithOwner)
        }
        else -> Unit
    }
}

/**
 * Severs the native owner link of [child] — the inverse of
 * [applyWindowOwnerRelationship] — leaving it a plain top-level window.
 *
 * Used by [SatelliteWindow] right before its owner is destroyed: Win32
 * destroys owned windows together with their owner and GTK does the same for
 * `destroy_with_parent` transients, which would take down a satellite the app
 * is reparenting in that very frame. AppKit only orphans child windows, so
 * there this merely keeps the three platforms on one code path.
 */
internal fun clearWindowOwnerRelationship(child: TaoWindow) {
    when (Platform.Current) {
        Platform.Windows -> {
            if (!NativeTaoWindowsDecoBridge.isLoaded) return
            val childHwnd = child.nativeHandle
            if (childHwnd == 0L) return
            NativeTaoWindowsDecoBridge.nativeSetOwner(childHwnd, 0L)
        }
        Platform.MacOS -> {
            if (!NativeTaoMacOsDecoBridge.isLoaded) return
            val childView = child.nativeHandle
            if (childView == 0L) return
            NativeTaoMacOsDecoBridge.nativeSetOwner(childView, 0L, false)
        }
        Platform.Linux -> NativeTaoBridge.nativeLinuxSetDialogOwner(child.handle, 0L, false)
        else -> Unit
    }
}

/**
 * Windows-only: resolves the parent's outer rect and returns a
 * [WindowPosition.Absolute] that centres a window of [dialogWidthDp] ×
 * [dialogHeightDp] on it. Returns `null` when the bridge is unavailable so
 * the caller can keep whatever default position the platform picks.
 *
 * macOS goes through [applyDialogOwnerRelationship]'s native centring path
 * instead, because `addChildWindow:` makes the child visible synchronously
 * — pre-computing the position on the JVM side leaves a window of time in
 * which AppKit can paint at the wrong origin. Its post-measure re-centre
 * (#546) is [centerOnParentFromBounds].
 */
private fun centerOnParentWindows(
    parent: TaoWindow?,
    dialogWidthDp: Float,
    dialogHeightDp: Float,
): WindowPosition.Absolute? {
    if (parent == null) return null
    if (!NativeTaoWindowsDecoBridge.isLoaded) return null
    val hwnd = parent.nativeHandle
    if (hwnd == 0L) return null
    val parentRectPhys = NativeTaoWindowsDecoBridge.nativeGetWindowRect(hwnd) ?: return null

    val parentScaleMilli = NativeTaoBridge.nativeScaleFactor(parent.handle).coerceAtLeast(1)
    val parentScale = parentScaleMilli / 1000.0

    // Target physical center in virtual screen coordinates:
    val dialogWidthPhys = dialogWidthDp * parentScale
    val dialogHeightPhys = dialogHeightDp * parentScale
    val targetCenterXPhys = parentRectPhys[0] + (parentRectPhys[2] - dialogWidthPhys) / 2.0
    val targetCenterYPhys = parentRectPhys[1] + (parentRectPhys[3] - dialogHeightPhys) / 2.0

    // Tao creates newly constructed windows at the primary monitor's initial scale.
    // When Tao applies LogicalPosition(x, y), it multiplies by that initial scale.
    // Converting target physical coordinates by the initial scale guarantees that
    // Tao's multiplication reproduces the exact physical pixel location on the target monitor.
    val initScaleMilli = NativeTaoWindowsDecoBridge.nativeGetPrimaryMonitorScaleMilli().coerceAtLeast(1)
    val initScale = initScaleMilli / 1000.0

    val cx = (targetCenterXPhys / initScale).toFloat()
    val cy = (targetCenterYPhys / initScale).toFloat()
    return WindowPosition.Absolute(cx.dp, cy.dp)
}

/**
 * Linux and macOS counterpart of [centerOnParentWindows]. Pulls the parent's
 * outer rect via [TaoWindow.outerBoundsPx] and converts physical → logical
 * pixels using the parent's own scale factor. Returns `null` when the parent
 * isn't realised yet, in which case Tao keeps its default origin.
 *
 * Centring on the JVM side (rather than via `gtk_window_set_position(
 * CENTER_ON_PARENT)`) keeps the contract symmetric with Windows and
 * macOS — `DecoratedDialog` plumbs the resolved [WindowPosition.Absolute]
 * through the standard `WindowState` pipeline so the LE position effect fires
 * with the centred coords *before* the window is shown.
 */
private fun centerOnParentFromBounds(
    parent: TaoWindow?,
    dialogWidthDp: Float,
    dialogHeightDp: Float,
): WindowPosition.Absolute? {
    if (parent == null || !parent.hasRealFrame()) return null
    val parentRectPhys = parent.outerBoundsPx() ?: return null

    val scaleMilli = NativeTaoBridge.nativeScaleFactor(parent.handle).coerceAtLeast(1)
    val scale = scaleMilli / 1000.0

    val parentXDp = parentRectPhys[0] / scale
    val parentYDp = parentRectPhys[1] / scale
    val parentWDp = parentRectPhys[2] / scale
    val parentHDp = parentRectPhys[3] / scale

    val cx = (parentXDp + (parentWDp - dialogWidthDp) / 2.0).toFloat()
    val cy = (parentYDp + (parentHDp - dialogHeightDp) / 2.0).toFloat()
    return WindowPosition.Absolute(cx.dp, cy.dp)
}
