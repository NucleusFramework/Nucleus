package dev.nucleusframework.window.tao.deco

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.isSpecified
import androidx.compose.ui.graphics.takeOrElse
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.dp
import dev.nucleusframework.window.DecoratedWindowState
import dev.nucleusframework.window.LocalControlButtonsDirection
import dev.nucleusframework.window.LocalIsDarkTheme
import dev.nucleusframework.window.WindowControlSlot
import dev.nucleusframework.window.WindowControlType
import dev.nucleusframework.window.icons.windows.Close
import dev.nucleusframework.window.icons.windows.CloseDark
import dev.nucleusframework.window.icons.windows.CloseFullscreen
import dev.nucleusframework.window.icons.windows.CloseFullscreenDark
import dev.nucleusframework.window.icons.windows.CloseFullscreenInactive
import dev.nucleusframework.window.icons.windows.CloseFullscreenInactiveDark
import dev.nucleusframework.window.icons.windows.CloseHover
import dev.nucleusframework.window.icons.windows.CloseInactive
import dev.nucleusframework.window.icons.windows.CloseInactiveDark
import dev.nucleusframework.window.icons.windows.Maximize
import dev.nucleusframework.window.icons.windows.MaximizeDark
import dev.nucleusframework.window.icons.windows.MaximizeInactive
import dev.nucleusframework.window.icons.windows.MaximizeInactiveDark
import dev.nucleusframework.window.icons.windows.Minimize
import dev.nucleusframework.window.icons.windows.MinimizeDark
import dev.nucleusframework.window.icons.windows.MinimizeInactive
import dev.nucleusframework.window.icons.windows.MinimizeInactiveDark
import dev.nucleusframework.window.icons.windows.Restore
import dev.nucleusframework.window.icons.windows.RestoreDark
import dev.nucleusframework.window.icons.windows.RestoreInactive
import dev.nucleusframework.window.icons.windows.RestoreInactiveDark
import dev.nucleusframework.window.icons.windows.WindowsControlButtonIcons
import dev.nucleusframework.window.internal.WindowsCaptionButtonStyle
import dev.nucleusframework.window.internal.animateWindowsCaptionColor
import dev.nucleusframework.window.internal.windowsCaptionButtonBackground
import dev.nucleusframework.window.resolveWindowControl
import dev.nucleusframework.window.styling.TitleBarStyle
import dev.nucleusframework.window.tao.TaoWindow

private val WINDOWS_BUTTON_WIDTH = 46.dp

private const val CLOSE_HOVER_ALPHA_EPSILON = 0.02f

/**
 * Windows-style window controls (minimize / maximize-restore / close).
 *
 * Auto-injected by [TitleBar] when running on Windows; library users do not
 * need to call it directly. The glyphs come from Windows' own Segoe icon
 * font ([WindowsCaptionGlyphs]), like every native caption, with the vector
 * set as a fallback; hover/pressed fills follow WinUI.
 *
 * Drawn and handled entirely in Compose, but each button publishes its rect
 * to the native hit-test ([captionButtonHitZone]) so `WM_NCHITTEST` can
 * answer `HTMINBUTTON`/`HTMAXBUTTON`/`HTCLOSE` over it — which is what makes
 * Windows 11 show the Snap Layouts flyout on maximize hover. The native side
 * forwards the resulting NC clicks back as client messages, so hover, press
 * and click still run through the Compose handlers below.
 */
@Suppress("FunctionNaming")
@Composable
internal fun WindowControlsWindows(
    win: TaoWindow,
    state: DecoratedWindowState,
    style: TitleBarStyle,
    modifier: Modifier = Modifier,
    isFullscreen: Boolean = false,
    onExitFullscreen: (() -> Unit)? = null,
) {
    // Match the legacy AWT backend's window controls: LTR renders
    // Minimize/Maximize/Close, RTL mirrors it to Close/Maximize/Minimize.
    CompositionLocalProvider(LocalLayoutDirection provides LocalControlButtonsDirection.current) {
        Row(modifier = modifier.fillMaxHeight()) {
            for (slot in WindowControlSlot.entries) {
                val action = resolveWindowControl(slot, win, state, isFullscreen, onExitFullscreen)
                if (action != null) {
                    Box(Modifier.captionButtonHitZone(action.type)) {
                        WindowsWindowControl(action.type, state, style, action.onClick)
                    }
                }
            }
        }
    }
}

/**
 * Draws a single Fluent caption button. Shared by the [TitleBar]-injected
 * [WindowControlsWindows] row and the standalone `WindowControls` composable,
 * so both paths are pixel-identical.
 */
@Suppress("FunctionNaming")
@Composable
internal fun WindowsWindowControl(
    type: WindowControlType,
    state: DecoratedWindowState,
    style: TitleBarStyle,
    onClick: () -> Unit,
) {
    val isDark = LocalIsDarkTheme.current
    val isCloseButton = type == WindowControlType.Close

    // Deliberately no background of their own: under a backdrop the buttons
    // sit directly on the material, exactly like Windows 11's native caption
    // buttons on Mica — glyph and hover overlay only.

    WindowsCaptionButton(
        onClick = onClick,
        isDark = isDark,
        style = style,
        type = type,
        active = state.isActive,
        isCloseButton = isCloseButton,
    )
}

/**
 * Vector fallback per control, used when no Segoe icon font is installed, in
 * active/inactive x light/dark variants. Exit-fullscreen has its own set (the
 * "collapse" glyph).
 */
private fun windowsControlIcon(
    type: WindowControlType,
    active: Boolean,
    isDark: Boolean,
): ImageVector =
    when (type) {
        WindowControlType.Minimize ->
            pickVariant(
                active,
                isDark,
                WindowsControlButtonIcons.Minimize,
                WindowsControlButtonIcons.MinimizeDark,
                WindowsControlButtonIcons.MinimizeInactive,
                WindowsControlButtonIcons.MinimizeInactiveDark,
            )

        WindowControlType.Maximize ->
            pickVariant(
                active,
                isDark,
                WindowsControlButtonIcons.Maximize,
                WindowsControlButtonIcons.MaximizeDark,
                WindowsControlButtonIcons.MaximizeInactive,
                WindowsControlButtonIcons.MaximizeInactiveDark,
            )

        WindowControlType.Restore ->
            pickVariant(
                active,
                isDark,
                WindowsControlButtonIcons.Restore,
                WindowsControlButtonIcons.RestoreDark,
                WindowsControlButtonIcons.RestoreInactive,
                WindowsControlButtonIcons.RestoreInactiveDark,
            )

        WindowControlType.ExitFullscreen ->
            pickVariant(
                active,
                isDark,
                WindowsControlButtonIcons.CloseFullscreen,
                WindowsControlButtonIcons.CloseFullscreenDark,
                WindowsControlButtonIcons.CloseFullscreenInactive,
                WindowsControlButtonIcons.CloseFullscreenInactiveDark,
            )

        WindowControlType.Close ->
            pickVariant(
                active,
                isDark,
                WindowsControlButtonIcons.Close,
                WindowsControlButtonIcons.CloseDark,
                WindowsControlButtonIcons.CloseInactive,
                WindowsControlButtonIcons.CloseInactiveDark,
            )
    }

@Suppress("LongParameterList")
private fun pickVariant(
    active: Boolean,
    isDark: Boolean,
    light: ImageVector,
    dark: ImageVector,
    inactiveLight: ImageVector,
    inactiveDark: ImageVector,
): ImageVector =
    if (active) {
        if (isDark) dark else light
    } else {
        if (isDark) inactiveDark else inactiveLight
    }

private fun windowsControlDescription(type: WindowControlType): String =
    when (type) {
        WindowControlType.Minimize -> "Minimize"
        WindowControlType.Maximize -> "Maximize"
        WindowControlType.Restore -> "Restore"
        WindowControlType.Close -> "Close"
        WindowControlType.ExitFullscreen -> "Exit fullscreen"
    }

@OptIn(ExperimentalComposeUiApi::class)
@Suppress("FunctionNaming")
@Composable
private fun WindowsCaptionButton(
    onClick: () -> Unit,
    isDark: Boolean,
    style: TitleBarStyle,
    type: WindowControlType,
    active: Boolean,
    isCloseButton: Boolean = false,
    modifier: Modifier = Modifier,
) {
    var hovered by remember { mutableStateOf(false) }
    var pressed by remember { mutableStateOf(false) }
    val appearing = hovered || pressed

    val targetBackground =
        windowsCaptionButtonBackground(
            hovered = hovered,
            pressed = pressed,
            isCloseButton = isCloseButton,
            isDark = isDark,
            customHover = style.colors.iconButtonHoveredBackground,
            customPressed = style.colors.iconButtonPressedBackground,
        )
    val backgroundColor =
        animateWindowsCaptionColor(
            targetBackground,
            appearing = appearing,
            durationMillis = WindowsCaptionButtonStyle.BACKGROUND_FADE_OUT_MILLIS,
        )

    // Keep the white close glyph while the red fill is still fading out so
    // the X does not snap back to gray on a still-red background.
    val isCloseHovered =
        isCloseButton &&
            (appearing || backgroundColor.alpha > CLOSE_HOVER_ALPHA_EPSILON)
    Box(
        modifier =
            modifier
                .focusable(false)
                .fillMaxHeight()
                .width(WINDOWS_BUTTON_WIDTH)
                .background(backgroundColor)
                .onPointerEvent(PointerEventType.Enter) { hovered = true }
                .onPointerEvent(PointerEventType.Exit) {
                    hovered = false
                    pressed = false
                }.onPointerEvent(PointerEventType.Press) { pressed = true }
                .onPointerEvent(PointerEventType.Release) { pressed = false }
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onClick,
                ),
        contentAlignment = Alignment.Center,
    ) {
        CaptionButtonArtwork(type, active, isDark, hovered || pressed, isCloseHovered, style)
    }
}

/**
 * The button's glyph: Windows' own Segoe icon font when installed (#973),
 * otherwise the vector artwork. Tints from [TitleBarStyle] apply to both;
 * close hover is always white on the system red.
 */
@Suppress("FunctionNaming", "LongParameterList")
@Composable
private fun CaptionButtonArtwork(
    type: WindowControlType,
    active: Boolean,
    isDark: Boolean,
    hoveredOrPressed: Boolean,
    isCloseHovered: Boolean,
    style: TitleBarStyle,
) {
    val description = windowsControlDescription(type)
    val tint = captionButtonTint(hoveredOrPressed, isCloseHovered, style)
    val typeface = WindowsCaptionGlyphs.typeface
    if (typeface != null) {
        WindowsCaptionGlyph(
            typeface = typeface,
            type = type,
            color = tint.takeOrElse { WindowsCaptionGlyphs.color(active, isDark) },
            contentDescription = description,
        )
    } else {
        val icon =
            if (isCloseHovered) {
                WindowsControlButtonIcons.CloseHover
            } else {
                windowsControlIcon(type, active = active, isDark = isDark)
            }
        // The close hover artwork is already white; tint everything else.
        val colorFilter = if (isCloseHovered) null else tint.takeIf { it.isSpecified }?.let(ColorFilter::tint)
        Image(painter = rememberVectorPainter(icon), contentDescription = description, colorFilter = colorFilter)
    }
}

private fun captionButtonTint(
    hoveredOrPressed: Boolean,
    isCloseHovered: Boolean,
    style: TitleBarStyle,
): Color {
    val iconTint = style.colors.controlButtonIconColor
    val iconHoverTint = style.colors.controlButtonIconHoverColor
    return when {
        isCloseHovered -> Color.White
        hoveredOrPressed && iconHoverTint.isSpecified -> iconHoverTint
        else -> iconTint
    }
}
