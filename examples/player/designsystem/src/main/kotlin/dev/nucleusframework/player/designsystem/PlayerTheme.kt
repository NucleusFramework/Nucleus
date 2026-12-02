package dev.nucleusframework.player.designsystem

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.sp
import dev.nucleusframework.window.NucleusDecoratedWindowTheme
import dev.nucleusframework.window.jewel.rememberJewelTitleBarStyle
import dev.nucleusframework.window.jewel.rememberJewelWindowStyle
import org.jetbrains.jewel.foundation.theme.JewelTheme
import org.jetbrains.jewel.intui.standalone.theme.IntUiTheme
import org.jetbrains.jewel.intui.standalone.theme.createDefaultTextStyle
import org.jetbrains.jewel.intui.standalone.theme.createEditorTextStyle
import org.jetbrains.jewel.intui.standalone.theme.darkThemeDefinition
import org.jetbrains.jewel.intui.standalone.theme.default
import org.jetbrains.jewel.intui.standalone.theme.lightThemeDefinition
import org.jetbrains.jewel.ui.ComponentStyling
import org.jetbrains.jewel.ui.theme.colorPalette

/** Every colour the player draws with; features read these, never a Jewel scheme. */
@Immutable
data class PlayerColors(
    /** Behind the content of panes and tool windows. */
    val background: Color,
    /** Chrome: title bar, transport bar, side pane. */
    val panel: Color,
    /** Behind the picture, whatever the theme. */
    val stage: Color,
    val raised: Color,
    val border: Color,
    val text: Color,
    val textMuted: Color,
    val accent: Color,
    /** Background of the row playing or selected. */
    val selection: Color,
    val error: Color,
    val isDark: Boolean,
)

@Immutable
data class PlayerTypography(
    val title: TextStyle,
    val heading: TextStyle,
    val body: TextStyle,
    val small: TextStyle,
    /** Times and figures: they must not jiggle as they change. */
    val mono: TextStyle,
)

private val LocalPlayerColors = staticCompositionLocalOf<PlayerColors> { error("PlayerTheme is missing") }
private val LocalPlayerTypography = staticCompositionLocalOf<PlayerTypography> { error("PlayerTheme is missing") }

/**
 * IntelliJ's Int UI (Jewel standalone), light or dark, plus the Jewel decorated-window styling,
 * so every window opened below it (the main window, the tool windows) wears the same chrome.
 */
@Composable
fun PlayerTheme(
    isDark: Boolean,
    content: @Composable () -> Unit,
) {
    val textStyle = JewelTheme.createDefaultTextStyle()
    val editorStyle = JewelTheme.createEditorTextStyle()
    val definition =
        remember(isDark, textStyle, editorStyle) {
            if (isDark) {
                JewelTheme.darkThemeDefinition(defaultTextStyle = textStyle, editorTextStyle = editorStyle)
            } else {
                JewelTheme.lightThemeDefinition(defaultTextStyle = textStyle, editorTextStyle = editorStyle)
            }
        }
    IntUiTheme(theme = definition, styling = ComponentStyling.default()) {
        CompositionLocalProvider(
            LocalPlayerColors provides jewelColors(),
            LocalPlayerTypography provides jewelTypography(),
        ) {
            NucleusDecoratedWindowTheme(
                isDark = isDark,
                windowStyle = rememberJewelWindowStyle(),
                titleBarStyle = rememberJewelTitleBarStyle(),
                content = content,
            )
        }
    }
}

/** Theme-agnostic access to the player's tokens. */
object PlayerTheme {
    val colors: PlayerColors
        @Composable @ReadOnlyComposable
        get() = LocalPlayerColors.current

    val typography: PlayerTypography
        @Composable @ReadOnlyComposable
        get() = LocalPlayerTypography.current
}

@Composable
private fun jewelColors(): PlayerColors {
    val global = JewelTheme.globalColors
    val palette = JewelTheme.colorPalette
    val dark = JewelTheme.isDark
    return PlayerColors(
        background = if (dark) palette.gray(1) else palette.gray(14),
        panel = global.panelBackground,
        stage = Color.Black,
        raised = if (dark) palette.gray(3) else palette.gray(12),
        border = if (dark) palette.gray(3) else palette.gray(11),
        text = global.text.normal,
        textMuted = global.text.info,
        accent = if (dark) palette.blue(6) else palette.blue(4),
        selection = if (dark) palette.blue(2) else palette.blue(11),
        error = if (dark) palette.red(8) else palette.red(4),
        isDark = dark,
    )
}

@Composable
private fun jewelTypography(): PlayerTypography {
    val base = JewelTheme.defaultTextStyle
    val size = base.fontSize.value
    return PlayerTypography(
        title = base.withSize((size + 5).sp, FontWeight.SemiBold),
        heading = base.copy(fontWeight = FontWeight.SemiBold),
        body = base,
        small = base.withSize((size - 1).sp),
        mono = JewelTheme.editorTextStyle.withSize(12.sp),
    )
}

private fun TextStyle.withSize(
    size: TextUnit,
    fontWeight: FontWeight? = this.fontWeight,
): TextStyle {
    val scaled = lineHeight.isSp && fontSize.isSp
    val lineHeight = if (scaled) (lineHeight.value * size.value / fontSize.value).sp else lineHeight
    return copy(fontSize = size, lineHeight = lineHeight, fontWeight = fontWeight)
}
