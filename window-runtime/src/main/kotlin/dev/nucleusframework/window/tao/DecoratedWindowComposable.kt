// #636: the window/dialog openers below are `@ComposableOpenTarget(-1)` with a
// `@UiComposable` content lambda — callable from any applier, always composing
// UI — so a non-UI composable called in the caller's scope cannot reclassify
// the window content. ktlint's `annotation` and `function-type-modifier-spacing`
// rules contradict each other on the resulting two-annotation parameter type.
@file:Suppress("MagicNumber", "TooManyFunctions", "ktlint:standard:annotation")

package dev.nucleusframework.window.tao

import androidx.compose.runtime.Composable
import androidx.compose.runtime.ComposableOpenTarget
import androidx.compose.runtime.CompositionLocalContext
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.UiComposable
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.isSpecified
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.WindowState
import androidx.compose.ui.window.rememberWindowState
import dev.nucleusframework.core.runtime.Platform
import dev.nucleusframework.window.styling.LocalDecoratedWindowStyle
import dev.nucleusframework.window.tao.ffi.NativeTaoBridge
import dev.nucleusframework.window.tao.ffi.NativeTaoMacOsDecoBridge
import dev.nucleusframework.window.tao.ffi.NativeTaoWindowsDecoBridge
import dev.nucleusframework.window.tao.ffi.toRgbaIcon
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Composable variant of [openDecoratedWindow]. API mirrors
 * the legacy AWT backend's `DecoratedWindow`.
 *
 * Reactive parameters (`title`, `alwaysOnTop`, `visible`, `focusable`,
 * `minimumSize`, `icon`, every field of [state]) push to the underlying
 * [TaoWindow] via `LaunchedEffect`. Callback parameters (`onCloseRequest`,
 * `onPreviewKeyEvent`, `onKeyEvent`) are reactive without recreating the
 * window.
 *
 * State sync is bidirectional: when the user drags or resizes the window
 * natively, [state] is updated. The `applied` snapshot guards against
 * feedback loops so we don't write back values we ourselves originated.
 *
 * Known limitations:
 *  - `enabled` only applies at construction (no live disabling yet).
 *  - User `content` lambda captures latest via `rememberUpdatedState`; state
 *    declared in the parent application scope and read inside `content`
 *    propagates via snapshot but does not share a CompositionContext.
 */
@Suppress("LongParameterList", "FunctionNaming", "LongMethod", "CyclomaticComplexMethod")
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
@ComposableOpenTarget(-1)
public fun ApplicationScope.DecoratedWindow(
    onCloseRequest: () -> Unit,
    state: WindowState = rememberWindowState(),
    title: String = "",
    icon: Painter? = null,
    minimumSize: DpSize? = null,
    visible: Boolean = true,
    resizable: Boolean = true,
    minimizable: Boolean = true,
    maximizable: Boolean = true,
    enabled: Boolean = true,
    focusable: Boolean = true,
    alwaysOnTop: Boolean = false,
    isDialog: Boolean = false,
    /**
     * Fully borderless window — for overlays/ghosts (drag previews, HUDs).
     *
     * - macOS: drops native traffic lights / title-bar chrome.
     * - Windows / Linux: skips the Compose CSD outline
     *   ([rememberUndecoratedWindowBorder]). Default `false` keeps the usual
     *   custom-chrome frame.
     *
     * Pair with [transparent] for a vanilla-Compose-like see-through overlay.
     */
    undecorated: Boolean = false,
    /**
     * Full-window per-pixel transparency (#416). Creation-time only.
     *
     * When `true`, the Tao top-level is built with `with_transparent` so
     * alpha-0 pixels composite the desktop (macOS `NSWindow.opaque = false`,
     * Windows DWM blur-behind empty region, Linux ARGB visual). Fully opaque
     * style / TitleBar / [WindowBackground] colours are coerced to alpha-0 for
     * the **clear** only — widgets still paint themselves — so empty client
     * regions show the desktop. Semi-transparent colours still tint.
     *
     * Prefer custom chrome over stock [TitleBar] when you want a mostly
     * see-through window; TitleBar paints its own bar but no longer fills the
     * empty client via the clear path.
     *
     * For a fully borderless ghost (no CSD outline), also pass [undecorated].
     */
    transparent: Boolean = false,
    /**
     * Linux only: popup overlay of another window (wl_subsurface on Wayland —
     * client-positionable; parent-relative coordinates). Ignored elsewhere.
     */
    popupFor: TaoWindow? = null,
    onPreviewKeyEvent: (KeyEvent) -> Boolean = { false },
    onKeyEvent: (KeyEvent) -> Boolean = { false },
    /**
     * Materialise Compose Popup layers as native transparent windows
     * (NSPanel / WS_POPUP HWND / Tao popup window on Linux — override-
     * redirect on X11, `wl_subsurface` on Wayland) instead of drawing them
     * inline in this window's render target.
     */
    nativePopupLayers: Boolean = false,
    macOSStyle: MacOSStyle = MacOSStyle.Classic,
    /**
     * Hide this window from the OS taskbar/Dock while keeping it visible and
     * focusable.
     *
     * - macOS: switches the shared `NSApplication` to accessory activation
     *   policy (no Dock icon, no menu bar). App-wide — the last window to apply
     *   it wins.
     * - Windows: drops this window's taskbar button and Alt+Tab entry
     *   (`WS_EX_TOOLWINDOW`). Per-window.
     * - Linux: drops this window's taskbar and pager entries (GTK
     *   skip-taskbar/skip-pager hints, `_NET_WM_STATE_SKIP_TASKBAR`).
     *   Per-window; effective on X11 and XWayland, no-op on native Wayland,
     *   which has no client-side taskbar opt-out.
     *
     * Applied at window creation.
     */
    hiddenFromDock: Boolean = false,
    // Parent composition locals bridged into this window's own ComposeScene from
    // the first composition (see [openDecoratedWindow]). Defaults to null for
    // top-level windows; [DecoratedDialog] forwards its parent's locals here.
    compositionLocalContext: CompositionLocalContext? = null,
    /**
     * Click-through window: every pointer event falls through to whatever
     * sits below (`WS_EX_TRANSPARENT | WS_EX_LAYERED` on Windows,
     * `NSWindow.ignoresMouseEvents` on macOS, an empty GDK input region on
     * Linux). Reactive — can be toggled at runtime. Pair with
     * `focusable = false` for passive overlays (watermarks, HUDs) that must
     * never intercept input.
     */
    clickThrough: Boolean = false,
    /**
     * Show the window on every desktop rather than only the one it was created
     * on (macOS Spaces, Linux workspaces, Windows virtual desktops). Reactive.
     *
     * macOS `NSWindowCollectionBehaviorCanJoinAllSpaces` / Linux
     * `gtk_window_stick()` (X11 and XWayland only — native Wayland has no
     * workspace protocol and logs a warning); no-op on Windows, where a
     * [hiddenFromDock] window is already visible on all desktops
     * (`WS_EX_TOOLWINDOW` windows are not
     * tracked by the Virtual Desktop Manager). Without it a macOS overlay
     * disappears as soon as the user switches Space.
     *
     * See [TaoWindow.setVisibleOnAllWorkspaces] for the full-screen Space
     * caveat.
     */
    visibleOnAllWorkspaces: Boolean = false,
    /**
     * Linux only: give this window an X11 surface even when the app runs on a
     * native Wayland session, by re-homing it on a second `GdkDisplay` opened
     * on `DISPLAY` (XWayland). Creation-time only.
     *
     * Wayland deliberately has no protocol for client-side stacking
     * ([alwaysOnTop]), programmatic positioning ([state]`.position`) or
     * workspace stickiness ([visibleOnAllWorkspaces]), so an overlay that needs
     * them can take an X11 surface for itself while the rest of the app keeps
     * its Wayland surfaces — no `NUCLEUS_TAO_LINUX_RENDERER=x11` for the whole
     * process. Logs a warning when no X server is reachable and the window
     * stays on Wayland.
     */
    forceX11: Boolean = false,
    /**
     * Pin the window below every other window instead of above them — Windows
     * `HWND_BOTTOM`, macOS `NSWindowLevel.BelowNormal`, Linux
     * `gtk_window_set_keep_below` (X11/XWayland only; same Wayland caveat as
     * [alwaysOnTop]). Reactive.
     *
     * For wallpaper-level overlays — a desktop widget, a watermark that must
     * never cover the window in front of it. Mutually exclusive with
     * [alwaysOnTop]; see [TaoWindow.setAlwaysOnBottom] for what below-stacking
     * does *not* give you (it is not `_NET_WM_WINDOW_TYPE_DESKTOP`).
     */
    alwaysOnBottom: Boolean = false,
    /**
     * Let the platform draw the title bar and frame (#841): the standard
     * AppKit title bar on macOS, the Win32 caption and frame on Windows, the
     * window manager's decorations on Linux X11 and KWin, and GTK's own title
     * bar on GNOME (Wayland). Creation-time only; ignored with [undecorated].
     *
     * The window then gets none of the Nucleus chrome: [TitleBar],
     * [dev.nucleusframework.window.DialogTitleBar] and
     * [dev.nucleusframework.window.WindowScaffold] show no window controls and
     * reserve no room for them, and a bar left with no content takes no room
     * at all (see [TaoWindow.hasSystemDecorations]). `nucleus-application`
     * exposes this as its `Window` / `DialogWindow`.
     */
    systemDecorations: Boolean = false,
    content: @Composable @UiComposable TaoDecoratedWindowScope.() -> Unit,
) {
    val latestOnClose by rememberUpdatedState(onCloseRequest)
    val latestPreview by rememberUpdatedState(onPreviewKeyEvent)
    val latestKey by rememberUpdatedState(onKeyEvent)
    val latestContent by rememberUpdatedState(content)
    val latestState by rememberUpdatedState(state)
    val latestWindowBackgroundArgb =
        rememberUpdatedState(
            LocalDecoratedWindowStyle.current.colors.background
                .toArgb(),
        )

    // Read here, in the parent composition, exactly like Compose Desktop's
    // `SwingWindow`: the resulting handler is stored as a plain field on the
    // scene host, so it still applies when the window's own composition is the
    // thing that failed.
    val windowExceptionHandlerFactory = LocalWindowExceptionHandlerFactory.current

    state.inflateToMinimumSize(minimumSize)
    // The size the window restores to: a window created maximized is still
    // built at its floating size, which is the frame macOS returns it to.
    val creationSize = state.applyMacOsInitialMaximizedSize()

    // Compose Desktop wrap-content: an unspecified axis is measured from
    // content and applied via setInnerSize (#532). Creating the native
    // surface at NaN/0 makes Metal/EGL drop the drawable.
    val wrapWidth = !state.size.width.isSpecified
    val wrapHeight = !state.size.height.isSpecified
    val measuredContent = remember { mutableStateOf<IntSize?>(null) }

    // The wrap-content size once resolved and applied — set exactly once. What
    // follows it (fill the scene, centre the window) is keyed on this, not on
    // [measuredContent]: see the effect that settles it.
    val wrapResolved = remember { mutableStateOf<DpSize?>(null) }

    // A wrap-content window is held hidden until it has its measured size and
    // position (`showReady`): shown at the creation fallback, it flashed a
    // 600dp-tall blank frame first, and on Wayland the compositor kept that
    // size as the window's own and handed it back on a later configure (#532).
    val sizePolicy =
        remember {
            WindowSizePolicy(
                wrapWidth = wrapWidth,
                wrapHeight = wrapHeight,
                requestedSize = state.size,
                onContentMeasured = { size ->
                    if (measuredContent.value != size) measuredContent.value = size
                },
            )
        }

    // Mirrors Compose Desktop's `appliedState` pattern: tracks the last value
    // we wrote to the window so the native→state listeners can ignore echoes.
    val applied =
        remember {
            object {
                var size: DpSize? = null
                var position: WindowPosition? = null
                var placement: WindowPlacement? = null
                var isMinimized: Boolean? = null
                var wrapSettled: Boolean = !wrapWidth && !wrapHeight

                /** The `Aligned` request a wrap-content window resolves once its real size is known (#546). */
                val initialAligned: WindowPosition.Aligned? = state.position as? WindowPosition.Aligned

                /** The last position asked for through the state that the position effect has seen. */
                var requestedPosition: WindowPosition = state.position

                /** Physical px of the last programmatic [TaoWindow.setInnerSize]; null = user/OS resize. */
                var pendingProgrammaticPx: IntSize? = null
            }
        }

    val window =
        remember {
            applied.size = state.size
            applied.placement = state.placement
            applied.isMinimized = state.isMinimized
            // applied.position deliberately stays null so the LaunchedEffect below
            // applies the initial state.position (Absolute, Aligned, …) on first
            // composition. Pre-stamping it would short-circuit Aligned positions
            // because the LaunchedEffect bails when `pos == applied.position`.

            val w =
                openDecoratedWindow(
                    onCloseRequest = { latestOnClose() },
                    title = title,
                    icon = icon,
                    width = creationSize.width.toWindowCreationDp(DEFAULT_WINDOW_WIDTH_DP),
                    height = creationSize.height.toWindowCreationDp(DEFAULT_WINDOW_HEIGHT_DP),
                    minimumSize = minimumSize,
                    visible = false,
                    resizable = resizable,
                    enabled = enabled,
                    focusable = focusable,
                    // The real initial value, not a hardcoded false (#631): the
                    // reactive LaunchedEffect below only runs once the event
                    // loop resumes, so an overlay created with the flag set
                    // would otherwise show non-topmost first — and on Windows
                    // the late async flag flip can lose the race against the
                    // creation-time style rewrites (acrylic, skip-taskbar).
                    alwaysOnTop = alwaysOnTop,
                    // Apply Maximized at builder time. Fullscreen still needs
                    // a post-creation toggle because tao's `WindowBuilder` does
                    // not expose `with_fullscreen` in the same way (it takes a
                    // monitor handle which we don't have yet).
                    maximized = state.placement == WindowPlacement.Maximized,
                    isDialog = isDialog,
                    undecorated = undecorated,
                    transparent = transparent,
                    popupFor = popupFor,
                    onPreviewKeyEvent = { latestPreview(it) },
                    onKeyEvent = { latestKey(it) },
                    nativePopupLayers = nativePopupLayers,
                    macOSStyle = macOSStyle,
                    hiddenFromDock = hiddenFromDock,
                    initialCompositionLocalContext = compositionLocalContext,
                    forceX11 = forceX11,
                    exceptionHandlerFactory = windowExceptionHandlerFactory,
                    systemDecorations = systemDecorations,
                    content = {
                        val backgroundArgb = latestWindowBackgroundArgb.value
                        val clearColorLayers = LocalWindowClearColorLayers.current
                        SideEffect {
                            // The hoisted style writes its own layer, never the
                            // resolved state: `WindowBackground` / `TitleBar`
                            // (the content layer) always outrank it, whatever
                            // the recomposition order. Fully-transparent windows
                            // coerce opaque style to alpha-0 inside
                            // [WindowClearColorLayers] (#416).
                            clearColorLayers?.setStyle(backgroundArgb)
                        }
                        latestContent.invoke(this)
                    },
                )

            w.installSizePolicy(sizePolicy)

            // Initial placement / minimised flag are applied imperatively here
            // (Maximized is handled at builder time, above).
            // Position is handled by the LaunchedEffect on `state.position` to
            // cover both Absolute and Aligned variants uniformly.
            when (state.placement) {
                WindowPlacement.Maximized -> Unit
                WindowPlacement.Fullscreen -> w.setFullscreen(true)
                WindowPlacement.Floating -> Unit
            }
            if (state.isMinimized) {
                w.setMinimized(true)
            }

            // Native → state sync (resize / move). Read scale per-event since the
            // user can move the window between displays of differing densities.
            w.onResized { wPx, hPx ->
                // Windows reports a 0x0 client area while minimized. Do not
                // persist that transient value into the public WindowState.
                if (wPx <= 0 || hPx <= 0) return@onResized
                val scale = (NativeTaoBridge.nativeScaleFactor(w.handle).coerceAtLeast(1)) / 1000f
                val newSize = DpSize((wPx / scale).dp, (hPx / scale).dp)
                val pending = applied.pendingProgrammaticPx
                val programmaticEcho =
                    pending != null &&
                        abs(wPx - pending.width) <= PROGRAMMATIC_SIZE_ECHO_PX &&
                        abs(hPx - pending.height) <= PROGRAMMATIC_SIZE_ECHO_PX
                // In-flight programmatic resize: a stale WM_SIZE from the
                // previous request must not write WindowState.size backwards
                // and fight animateDpAsState (#576).
                if (pending == null || programmaticEcho) {
                    if (programmaticEcho) {
                        applied.pendingProgrammaticPx = null
                    }
                    if (newSize != applied.size) {
                        applied.size = newSize
                        // Keep Unspecified in WindowState until wrap-content
                        // measurement writes the real size; otherwise the first
                        // native configure (creation fallback) would freeze the
                        // requested wrap axis at 600dp.
                        // Programmatic echoes must not overwrite the size the
                        // animation/composition just wrote — dp↔px rounding
                        // would otherwise ping-pong setInnerSize.
                        if (applied.wrapSettled && !programmaticEcho) {
                            latestState.size = newSize
                        }
                    }
                }
                // Tao doesn't emit a dedicated "placement changed" event, but
                // every fullscreen / maximize / restore transition resizes the
                // window. Re-query both flags here to keep `state.placement` in
                // sync when the user exits fullscreen via Esc / green button or
                // hits the system maximize gesture.
                val placementNow =
                    when {
                        w.isFullscreen -> WindowPlacement.Fullscreen
                        w.isMaximized -> WindowPlacement.Maximized
                        else -> WindowPlacement.Floating
                    }
                if (placementNow != applied.placement) {
                    if (placementNow != WindowPlacement.Floating) {
                        applied.pendingProgrammaticPx = null
                    }
                    applied.placement = placementNow
                    latestState.placement = placementNow
                }
            }
            w.onMoved { xPx, yPx ->
                val scale = (NativeTaoBridge.nativeScaleFactor(w.handle).coerceAtLeast(1)) / 1000f
                val newPos = WindowPosition((xPx / scale).dp, (yPx / scale).dp)
                if (newPos != applied.position) {
                    // A position written to the state since, which the position
                    // effect has yet to see, outlives this report of an older
                    // one: overwritten here, it was never applied at all.
                    val current = latestState.position
                    val unseenRequest = current != applied.position && current != applied.requestedPosition
                    applied.position = newPos
                    if (!unseenRequest) latestState.position = newPos
                }
            }
            // OS-driven minimize/restore. Set `applied` before `state` so the
            // state→window LaunchedEffect treats this as an echo and skips
            // re-issuing setMinimized().
            w.onMinimizedChanged { minimized ->
                if (minimized != applied.isMinimized) {
                    applied.isMinimized = minimized
                    latestState.isMinimized = minimized
                }
            }
            w
        }

    DisposableEffect(window) {
        onDispose {
            window.clearSizePolicy()
            window.requestClose()
        }
    }

    // ── State → window sync ──
    // `resizable` is consumed at builder time above; re-apply runtime changes
    // so driving the parameter matches the AWT backends' behaviour (#260).
    LaunchedEffect(window, resizable) {
        if (window.isResizable != resizable) {
            window.setResizable(resizable)
        }
    }
    // `minimizable` is post-creation only (no builder flag): same re-apply
    // shape as `resizable` above (#504).
    LaunchedEffect(window, minimizable) {
        if (window.isMinimizable != minimizable) {
            window.setMinimizable(minimizable)
        }
    }
    // `maximizable` likewise: the caption button / zoom button / Win+Up go
    // with it on Windows and macOS, the Compose chrome everywhere.
    LaunchedEffect(window, maximizable) {
        if (window.isMaximizable != maximizable) {
            window.setMaximizable(maximizable)
        }
    }
    LaunchedEffect(window, measuredContent.value) {
        if (applied.wrapSettled) return@LaunchedEffect
        val measured = measuredContent.value ?: return@LaunchedEffect
        val scale = (NativeTaoBridge.nativeScaleFactor(window.handle).coerceAtLeast(1)) / 1000f
        val resolved =
            resolveWrapContentSize(
                wrapWidth = wrapWidth,
                wrapHeight = wrapHeight,
                requested = latestState.size,
                minimumSize = minimumSize,
                measured = measured,
                scale = scale,
            ) ?: return@LaunchedEffect
        applied.pendingProgrammaticPx =
            IntSize(
                (resolved.width.value * scale).roundToInt(),
                (resolved.height.value * scale).roundToInt(),
            )
        window.setInnerSize(
            resolved.width.value.toDouble(),
            resolved.height.value.toDouble(),
        )
        applied.size = resolved
        latestState.size = resolved
        applied.wrapSettled = true
        wrapResolved.value = resolved
    }
    // Not part of the effect above: that one restarts on every new measurement,
    // and the scene re-measures while the resize lands. A restart caught during
    // the wait below was cancelled before it got to `settled`, and the next run
    // returned early on `wrapSettled` — the scene kept wrapping for good and the
    // TitleBar stayed the width of its buttons (#546, intermittent on Windows).
    LaunchedEffect(window, wrapResolved.value) {
        val resolved = wrapResolved.value ?: return@LaunchedEffect
        // Let the resize land: the scene below fills the new size, and on
        // macOS the Aligned centring reads the live NSWindow frame.
        repeat(ALIGNED_POSITION_RETRIES) { if (applied.pendingProgrammaticPx != null) delay(ALIGNED_POSITION_RETRY_MS) }
        // The scene now fills the window it was measured for (#546: the
        // TitleBar's fillMaxWidth collapsed under the wrap modifiers).
        sizePolicy.settled.value = true
        // #546: the position effect skipped `Aligned` while the size was the
        // creation fallback; resolve it now, before the window is shown.
        applied.initialAligned?.let { alignWithRetries(window, it, resolved) }
        sizePolicy.showReady.value = true
    }
    // X11: place an aligned window again once it is mapped, for the reason the
    // `Absolute` path below re-applies its own move: one issued before the map
    // can be lost to the window manager's placement. An effect of its own: the
    // `Moved` that reports that placement restarts the position effect, which
    // also drops the re-apply of an `Absolute` the app asked for meanwhile.
    LaunchedEffect(window, sizePolicy.showReady.value) {
        if (Platform.Current != Platform.Linux || !window.canPlaceOnScreen) return@LaunchedEffect
        if (applied.initialAligned == null || !sizePolicy.showReady.value) return@LaunchedEffect
        awaitMappedOnX11(window)
        val requested = applied.requestedPosition
        // Neither that request nor a `Moved`: a newer one, which the position effect has yet to apply.
        val superseded = latestState.position != requested && latestState.position != applied.position
        if (superseded || latestState.placement != WindowPlacement.Floating) return@LaunchedEffect
        when (requested) {
            is WindowPosition.Aligned ->
                applyAlignedPosition(window, requested, effectiveAlignedSize(latestState.size, minimumSize))
            is WindowPosition.Absolute -> {
                val (xDp, yDp) = absolutePositionForPopup(window, requested)
                window.setOuterPosition(xDp, yDp)
            }
            else -> Unit
        }
    }
    // A safety net for a scene that never lays out its content at all: show it
    // at the fallback rather than never.
    LaunchedEffect(window) {
        if (sizePolicy.showReady.value) return@LaunchedEffect
        delay(WRAP_CONTENT_SHOW_TIMEOUT_MS)
        sizePolicy.showReady.value = true
    }
    LaunchedEffect(window, state.size, state.placement) {
        // Maximized / Fullscreen windows derive their size from the
        // OS-managed placement, not from `state.size`. Skip the
        // `setInnerSize` call so we don't shrink the window back to the
        // requested logical size while Win32/Wayland think it should
        // fill the monitor.
        if (state.placement != WindowPlacement.Floating) return@LaunchedEffect
        if (!state.size.width.isSpecified || !state.size.height.isSpecified) return@LaunchedEffect
        if (state.size != applied.size) {
            val scale = (NativeTaoBridge.nativeScaleFactor(window.handle).coerceAtLeast(1)) / 1000f
            applied.pendingProgrammaticPx =
                IntSize(
                    (state.size.width.value * scale).roundToInt(),
                    (state.size.height.value * scale).roundToInt(),
                )
            window.setInnerSize(
                state.size.width.value
                    .toDouble(),
                state.size.height.value
                    .toDouble(),
            )
            applied.size = state.size
        }
    }
    LaunchedEffect(window, state.position, state.placement) {
        // Same reasoning as size: an Aligned(Center) request would move
        // the maximized window away from the work area's origin (Win32
        // happily moves a WS_MAXIMIZE window) — visible as a maximized
        // window offset diagonally from the screen corner.
        val pos = state.position
        // Not a `Moved`, which stamps `applied` first. Noted whatever the placement.
        if (pos != applied.position) applied.requestedPosition = pos
        if (state.placement != WindowPlacement.Floating) return@LaunchedEffect
        if (pos == applied.position) return@LaunchedEffect
        when (pos) {
            is WindowPosition.Absolute -> {
                // Drag ghosts (and similar Absolute-driven popup overlays) build
                // their position as parentOuter + content-relative pointer. On
                // native Wayland setOuterPosition expects content-area coords
                // (it adds the CSD content origin itself) — strip the parent
                // outer origin so the ghost tracks the cursor instead of
                // landing up/left by the decoration inset + outer offset.
                val (xDp, yDp) = absolutePositionForPopup(window, pos)
                // Asked for before the window is shown, so the platform can map
                // it where it belongs: GTK and Win32 both carry a move issued
                // ahead of the map into the initial placement. Without this the
                // window is mapped wherever the WM felt like and only then
                // moved — a satellite visibly flashes at the screen's default
                // spot before snapping beside its parent.
                window.setOuterPosition(xDp, yDp)
                // X11: the WM applies its own placement at map time regardless,
                // and a move issued before the map has been seen to race it
                // (under Xvfb/openbox the window intermittently stayed at GTK's
                // unallocated 1×1). Re-apply once the frame is real — that both
                // overrides the WM and repairs an early move that was lost.
                if (Platform.Current == Platform.Linux) {
                    awaitMappedOnX11(window)
                    window.setOuterPosition(xDp, yDp)
                    // A `Moved` that landed during the wait reported where the
                    // window was *before* this re-apply, and its echo already
                    // sits in `state.position` (the listener writes both it and
                    // `applied`). Overwriting `applied` below without it would
                    // have the restart this triggers replay that echo as a new
                    // request — moving the window back to wherever the WM had
                    // put it, the exact placement this re-apply overrides. Put
                    // the request back instead. An app write that landed
                    // meanwhile differs from `applied` and is left to the
                    // restart.
                    if (state.position != pos && state.position == applied.position) state.position = pos
                }
                applied.position = pos
            }
            is WindowPosition.Aligned -> {
                // Wrap-content (#546): the size is still the creation fallback;
                // the wrap-content effect above resolves `initialAligned` once
                // the real one is known.
                if (!applied.wrapSettled) return@LaunchedEffect
                // Use max(state.size, minimumSize) so the centring math matches
                // the size the window will actually occupy on screen — Tao
                // grows the window to honour `minimumSize` asynchronously, and
                // `state.size` still holds the (smaller) requested size at this
                // point.
                val effectiveSize = effectiveAlignedSize(state.size, minimumSize)
                // Resolving an alignment needs the monitor work area, which
                // Linux queries through the native window — and Tao creates
                // that asynchronously on its event loop. A JVM start is slow
                // enough that it is already there at first composition; a
                // native-image start is not, and a single failed attempt left
                // the window wherever the WM had centred it, for good, since
                // this effect only re-runs when `state.position` changes.
                if (alignWithRetries(window, pos, effectiveSize)) {
                    applied.position = pos
                }
            }
            else -> Unit // PlatformDefault: leave whatever Tao chose
        }
    }
    LaunchedEffect(window, state.placement) {
        if (state.placement != applied.placement) {
            // Always exit any active fullscreen/maximized state before applying
            // the new placement — Tao on macOS animates the fullscreen
            // transition and stacking the two calls without ordering can leave
            // the window in a wedged state.
            when (applied.placement) {
                WindowPlacement.Fullscreen -> window.setFullscreen(false)
                WindowPlacement.Maximized -> window.setMaximized(false)
                else -> Unit
            }
            when (state.placement) {
                WindowPlacement.Maximized -> window.setMaximized(true)
                WindowPlacement.Fullscreen -> window.setFullscreen(true)
                WindowPlacement.Floating -> Unit // already cleared above
            }
            applied.placement = state.placement
        }
    }
    LaunchedEffect(window, state.isMinimized) {
        if (state.isMinimized != applied.isMinimized) {
            window.setMinimized(state.isMinimized)
            applied.isMinimized = state.isMinimized
        }
    }

    // ── Other reactive params ──
    LaunchedEffect(window, title) { window.setTitle(title) }
    LaunchedEffect(window, alwaysOnTop) { window.setAlwaysOnTop(alwaysOnTop) }
    LaunchedEffect(window, alwaysOnBottom) { window.setAlwaysOnBottom(alwaysOnBottom) }
    LaunchedEffect(window, focusable) { window.setFocusable(focusable) }
    LaunchedEffect(window, clickThrough) { window.setIgnoreCursorEvents(clickThrough) }
    LaunchedEffect(window, visibleOnAllWorkspaces) {
        window.setVisibleOnAllWorkspaces(visibleOnAllWorkspaces)
    }
    LaunchedEffect(window, visible, sizePolicy.showReady.value) {
        if (visible) {
            if (!sizePolicy.showReady.value) return@LaunchedEffect
            window.show()
            // The JVM splash screen auto-closes when the first AWT Window becomes
            // visible. The Tao backend never creates AWT windows, so we close it
            // explicitly here — same semantic: "first app window is now shown".
            try {
                java.awt.SplashScreen
                    .getSplashScreen()
                    ?.close()
            } catch (_: Throwable) {
                // No-op in headless or non-splash environments.
            }
        } else {
            window.hide()
        }
    }
    // Dock-icon reference counting (macOS): a window that isn't hiddenFromDock
    // contributes to the app's Dock icon while it is visible, so a menu-bar /
    // agent app (nucleusApplication(dockIconFollowsWindows = true)) surfaces in
    // the Dock only while a real window is on screen. Idle unless that opt-in is
    // active; [TaoStandalonePopup] tray popups never route through here.
    if (Platform.Current == Platform.MacOS && !hiddenFromDock) {
        DisposableEffect(visible) {
            if (visible) TaoDockPolicy.onWindowShown()
            onDispose { if (visible) TaoDockPolicy.onWindowHidden() }
        }
    }
    LaunchedEffect(window, minimumSize) {
        if (minimumSize != null) {
            window.setMinimumSize(
                minimumSize.width.value.toDouble(),
                minimumSize.height.value.toDouble(),
            )
        } else {
            window.setMinimumSize(null, null)
        }
    }
    // Windows icons are sized in pixels from the scale factor: redraw them when it changes.
    if (Platform.Current == Platform.Windows && icon != null) {
        DisposableEffect(window, icon) {
            val listener = { scale: Float -> window.setWindowsIcons(icon, scale) }
            window.addScaleFactorListener(listener)
            onDispose { window.removeScaleFactorListener(listener) }
        }
    }
    LaunchedEffect(window, icon) {
        if (icon != null) {
            if (Platform.Current == Platform.Windows) {
                window.setWindowsIcons(icon)
            } else {
                icon.toRgbaIcon()?.let { (w, h, px) -> window.setIcon(w, h, px) }
            }
        } else {
            window.setIcon(0, 0, ByteArray(0))
            window.setTaskbarIcon(0, 0, ByteArray(0))
        }
    }
}

private const val WINDOWS_SMALL_ICON_DP = 16
private const val WINDOWS_TASKBAR_ICON_DP = 24

/**
 * Windows draws the title-bar icon at 16 dp and the taskbar icon at 24 dp, so each is rasterized at
 * exactly that many pixels at [scale] (straight alpha) rather than resampled by the shell. Alt+Tab
 * takes the taskbar icon too and scales it down to 16 dp: one `ICON_BIG` cannot be exact for both.
 */
internal fun TaoWindow.setWindowsIcons(
    icon: Painter,
    scale: Float = scaleFactor,
) {
    icon
        .toRgbaIcon((WINDOWS_SMALL_ICON_DP * scale).roundToInt().coerceAtLeast(1), premultiplied = false)
        ?.let { (w, h, px) -> setIcon(w, h, px) }
    icon
        .toRgbaIcon((WINDOWS_TASKBAR_ICON_DP * scale).roundToInt().coerceAtLeast(1), premultiplied = false)
        ?.let { (w, h, px) -> setTaskbarIcon(w, h, px) }
}

/**
 * Mirrors the AWT backend's first-frame maximized fix on macOS.
 *
 * The native work area is reported in physical pixels, but [WindowState.size]
 * is public Compose API and must stay in dp / macOS points.
 *
 * Returns the size [WindowState.size] held before, which the native window is
 * created at: tao keeps the creation frame as the one a maximized window is
 * restored to (`standard_frame`), so creating it at the work area would make
 * "restore" a screen-sized window pushed down by the title bar.
 */
@Composable
private fun WindowState.applyMacOsInitialMaximizedSize(): DpSize =
    remember(this) {
        val requested = size
        if (
            Platform.Current == Platform.MacOS &&
            placement == WindowPlacement.Maximized &&
            NativeTaoMacOsDecoBridge.isLoaded
        ) {
            val workArea = NativeTaoMacOsDecoBridge.nativeGetPrimaryMonitorWorkArea()
            val scale = primaryMacOsScaleFactor().toDouble()
            if (workArea != null && workArea.size == 4 && scale > 0.0) {
                val width = (workArea[2] / scale).roundToInt()
                val height = (workArea[3] / scale).roundToInt()
                if (width > 0 && height > 0) {
                    size = DpSize(width.dp, height.dp)
                }
            }
        }
        requested
    }

/**
 * How long [applyAlignedPosition] keeps retrying while the native window is
 * still being created on the Tao event loop — ~10 frames at 60 Hz, far past
 * any observed startup, and given up on rather than looped forever so a
 * genuinely unavailable monitor query cannot wedge the effect.
 */
private const val ALIGNED_POSITION_RETRIES = 10
private const val ALIGNED_POSITION_RETRY_MS = 16L

/** How long a wrap-content window waits hidden for a measurable content size (#532). */
private const val WRAP_CONTENT_SHOW_TIMEOUT_MS = 1_000L

/** Native px slop when matching a programmatic setInnerSize echo (#576). */
private const val PROGRAMMATIC_SIZE_ECHO_PX = 1

/** [applyAlignedPosition], retried while the native window is still being created (see [ALIGNED_POSITION_RETRIES]). */
private suspend fun alignWithRetries(
    window: TaoWindow,
    position: WindowPosition.Aligned,
    size: DpSize,
): Boolean {
    repeat(ALIGNED_POSITION_RETRIES) {
        if (applyAlignedPosition(window, position, size)) return true
        delay(ALIGNED_POSITION_RETRY_MS)
    }
    return applyAlignedPosition(window, position, size)
}

/**
 * Resolves a [WindowPosition.Aligned] against the primary monitor's work area
 * and pushes the resulting outer position to [window]. Returns `true` when the
 * position could be applied, `false` when the platform / native bridge is
 * unavailable.
 *
 * Supported on Windows (`nucleus_tao_windows_deco.dll`), macOS
 * (`libnucleus_tao_macos_deco.dylib`) and Linux (via the GDK-backed entry
 * points on the main `libnucleus_tao.so`). All three bridges expose the work
 * area as `[x, y, w, h]` in physical pixels with a top-left origin, so the
 * dp math below is platform-agnostic.
 *
 * On macOS [size] is treated as a fallback only — the actual NSWindow outer
 * size is queried via `nativeGetWindowRect`. Tao's `set_min_inner_size`
 * enforces a synchronous resize when the requested size is smaller than the
 * `DecoratedWindow` `minimumSize`, which lands in the Tao queue *before*
 * the LE pump runs the position effect; trusting `state.size` (still
 * holding the `rememberWindowState()` default until the resulting `Resized`
 * event makes it back to the JVM) would centre the window using a size that
 * doesn't match what's on screen and produce a visible mid-show jump.
 */
@Suppress("ReturnCount")
private fun applyAlignedPosition(
    window: TaoWindow,
    position: WindowPosition.Aligned,
    size: DpSize,
): Boolean {
    // The native window doesn't exist yet at first composition (Tao creates
    // it asynchronously on its event loop), so we always read the primary
    // monitor's scale directly — that's the monitor Tao will place the
    // window on by default, and it's the scale that pairs with the work-area
    // rect we just queried.
    val (workArea, scaleMilli) =
        when (Platform.Current) {
            Platform.Windows -> {
                if (!NativeTaoWindowsDecoBridge.isLoaded) return false
                val wa = NativeTaoWindowsDecoBridge.nativeGetPrimaryMonitorWorkArea() ?: return false
                wa to NativeTaoWindowsDecoBridge.nativeGetPrimaryMonitorScaleMilli().coerceAtLeast(1000)
            }
            Platform.MacOS -> {
                if (!NativeTaoMacOsDecoBridge.isLoaded) return false
                val wa = NativeTaoMacOsDecoBridge.nativeGetPrimaryMonitorWorkArea() ?: return false
                wa to NativeTaoMacOsDecoBridge.nativeGetPrimaryMonitorScaleMilli().coerceAtLeast(1000)
            }
            Platform.Linux -> {
                if (!NativeTaoBridge.isLoaded) return false
                warnIfWaylandIgnoresPosition(window)
                val wa = NativeTaoBridge.nativeLinuxPrimaryMonitorWorkArea(window.handle) ?: return false
                wa to NativeTaoBridge.nativeLinuxPrimaryMonitorScaleMilli(window.handle).coerceAtLeast(1000)
            }
            else -> return false
        }
    val scale = scaleMilli / 1000.0

    // Convert the work area to logical pixels so we can offset by the
    // dp-valued window size directly.
    val workXDp = workArea[0] / scale
    val workYDp = workArea[1] / scale
    val workWDp = (workArea[2] / scale).toInt()
    val workHDp = (workArea[3] / scale).toInt()

    val (winWDp, winHDp) =
        actualWindowSizeDp(window, scale)
            ?: (
                size.width.value
                    .toInt()
                    .coerceAtLeast(0) to
                    size.height.value
                        .toInt()
                        .coerceAtLeast(0)
            )

    val offset: IntOffset =
        position.alignment.align(
            size = IntSize(winWDp, winHDp),
            space = IntSize(workWDp, workHDp),
            layoutDirection = LayoutDirection.Ltr,
        )
    window.setOuterPosition(workXDp + offset.x, workYDp + offset.y)
    return true
}

private fun effectiveAlignedSize(
    size: DpSize,
    minimumSize: DpSize?,
): DpSize {
    if (minimumSize == null) return size
    val w = if (size.width.value < minimumSize.width.value) minimumSize.width else size.width
    val h = if (size.height.value < minimumSize.height.value) minimumSize.height else size.height
    return DpSize(w, h)
}

/**
 * Inflates [WindowState.size] before Tao creates the native window.
 *
 * This mirrors the AWT backend's first-frame fix. On native Wayland, clients
 * cannot force an absolute toplevel position, so the compositor places the
 * window at map time. Creating the window at the smaller default size and
 * applying [minimumSize] afterward can make that compositor placement visibly
 * shift or land off-centre. Updating [WindowState.size] up-front gives the
 * compositor the final geometry from the first map.
 */
@Composable
private fun WindowState.inflateToMinimumSize(minimumSize: DpSize?) {
    remember(this, minimumSize) {
        if (minimumSize != null) {
            val w = size.width
            val h = size.height
            if (w < minimumSize.width || h < minimumSize.height) {
                size = DpSize(maxOf(w, minimumSize.width), maxOf(h, minimumSize.height))
            }
        }
    }
}

/**
 * Converts an Absolute position for a Linux popup overlay into the coordinate
 * space [TaoWindow.setOuterPosition] expects on native Wayland: parent
 * **content-area** logical pixels. Apps (tab-drag ghosts) typically build
 * Absolute as `parent.boundsOnScreen + contentPointer`; strip the parent outer
 * origin so only the content-relative part remains. No-op on X11 (screen
 * coords) and for non-popup windows.
 */
private fun absolutePositionForPopup(
    window: TaoWindow,
    pos: WindowPosition.Absolute,
): Pair<Double, Double> {
    var x = pos.x.value.toDouble()
    var y = pos.y.value.toDouble()
    // Only native Wayland maps popups as subsurfaces of the parent; X11 uses
    // override-redirect root coordinates and must keep Absolute as-is.
    // Prefer the parent surface's backend: the popup may not be realised yet
    // on the first Absolute write, while the parent already has handles.
    val parent = if (window.isPopup) window.popupParent else null
    val offset = parent?.let { parentOuterOriginLogical(it) }
    if (offset != null) {
        x -= offset.first
        y -= offset.second
    }
    return x to y
}

/** Parent outer origin in logical dp when [parent] is a native Wayland surface. */
private fun parentOuterOriginLogical(parent: TaoWindow): Pair<Double, Double>? {
    if (Platform.Current != Platform.Linux || !NativeTaoBridge.isLoaded) return null
    val handles = NativeTaoBridge.nativeLinuxHandles(parent.handle) ?: return null
    if (handles.isEmpty() || handles[0] != 2L) return null
    val rect = parent.outerBoundsPx() ?: return null
    if (rect.size < 2) return null
    val scale = parent.scaleFactor.takeIf { it > 0f } ?: 1f
    return (rect[0] / scale).toDouble() to (rect[1] / scale).toDouble()
}

/**
 * One-shot warning emitted the first time a [WindowPosition.Aligned] is
 * resolved on a native Wayland session: the Wayland xdg-shell protocol forbids
 * clients from setting the absolute position of a toplevel, so the centring
 * math below runs but Tao's `set_outer_position` is a no-op — the compositor
 * keeps full authority over placement. Set `NUCLEUS_TAO_LINUX_RENDERER=x11`
 * (or `GDK_BACKEND=x11`) to fall back to XWayland if precise positioning is
 * required.
 *
 * The window's backend is derived from [NativeTaoBridge.nativeLinuxHandles]
 * (slot 0: 1 = Xlib, 2 = Wayland) so we don't have to second-guess GDK env
 * vars or the auto-pick logic in `event_loop.rs`.
 */
private val waylandPositionWarned =
    java.util.concurrent.atomic
        .AtomicBoolean(false)

private val decoratedWindowLogger: java.util.logging.Logger =
    java.util.logging.Logger
        .getLogger("dev.nucleusframework.window.tao.decoratedWindow")

private fun warnIfWaylandIgnoresPosition(window: TaoWindow) {
    if (waylandPositionWarned.get()) return
    if (Platform.Current != Platform.Linux || !NativeTaoBridge.isLoaded) return
    val handles = NativeTaoBridge.nativeLinuxHandles(window.handle) ?: return
    if (handles.isEmpty() || handles[0] != 2L) return
    if (!waylandPositionWarned.compareAndSet(false, true)) return
    decoratedWindowLogger.warning(
        "WindowPosition.Aligned ignored on native Wayland: the xdg-shell " +
            "protocol does not allow clients to set toplevel positions; the " +
            "compositor decides placement. Set NUCLEUS_TAO_LINUX_RENDERER=x11 " +
            "to fall back to XWayland.",
    )
}

/**
 * Reads the realised NSWindow outer size in dp via the macOS deco bridge, or
 * `null` when the window isn't yet on screen / the bridge is unavailable /
 * the platform doesn't expose a window-rect query.
 *
 * Used by [applyAlignedPosition] to defeat the `state.size` ↔ actual-size
 * skew introduced by Tao's `set_min_inner_size` (see that function's
 * doc-comment).
 */
private fun actualWindowSizeDp(
    window: TaoWindow,
    scale: Double,
): Pair<Int, Int>? {
    if (Platform.Current != Platform.MacOS) return null
    val nsView = window.nativeHandle
    if (nsView == 0L) return null
    val rect = NativeTaoMacOsDecoBridge.nativeGetWindowRect(nsView) ?: return null
    val w = (rect[2] / scale).toInt()
    val h = (rect[3] / scale).toInt()
    if (w <= 0 || h <= 0) return null
    return w to h
}

/**
 * Suspends until [window] reports real outer bounds (both axes past GTK's 1px
 * unallocated placeholder). Gives up after [X11_MAP_WAIT_RETRIES] polls — the
 * move is then issued regardless, which is the previous behaviour.
 */
private suspend fun awaitMappedOnX11(window: TaoWindow) {
    repeat(X11_MAP_WAIT_RETRIES) {
        val b = window.outerBoundsPx()
        if (b != null && b.size == RECT_ARRAY_LENGTH && b[2] > 1L && b[3] > 1L) return
        delay(X11_MAP_WAIT_RETRY_MS)
    }
}

private const val RECT_ARRAY_LENGTH = 4

/** ~1.5 s: a slow Xvfb maps well within this; a real session in a few polls. */
private const val X11_MAP_WAIT_RETRIES = 60
private const val X11_MAP_WAIT_RETRY_MS = 25L
