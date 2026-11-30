package dev.nucleusframework.systemcolor.windows

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import dev.nucleusframework.core.runtime.Platform
import java.util.function.Consumer

/**
 * The light and dark shades the Windows shell generates from the user's accent color,
 * as read with `UISettings.GetColorValue` (`UIColorType.AccentDark3` … `AccentLight3`).
 *
 * These are the colors behind WinUI's `SystemAccentColorDark1-3` / `SystemAccentColorLight1-3`
 * resources, so a Fluent-styled UI built on them matches Settings and WinUI apps.
 *
 * @property dark3 The darkest shade (`AccentDark3`).
 * @property dark2 `AccentDark2`.
 * @property dark1 `AccentDark1`.
 * @property accent The accent color itself (`Accent`).
 * @property light1 `AccentLight1`.
 * @property light2 `AccentLight2`.
 * @property light3 The lightest shade (`AccentLight3`).
 */
@Immutable
public class WindowsAccentPalette(
    public val dark3: Color,
    public val dark2: Color,
    public val dark1: Color,
    public val accent: Color,
    public val light1: Color,
    public val light2: Color,
    public val light3: Color,
) {
    override fun equals(other: Any?): Boolean =
        this === other ||
            other is WindowsAccentPalette &&
            dark3 == other.dark3 &&
            dark2 == other.dark2 &&
            dark1 == other.dark1 &&
            accent == other.accent &&
            light1 == other.light1 &&
            light2 == other.light2 &&
            light3 == other.light3

    override fun hashCode(): Int {
        var result = dark3.hashCode()
        result = 31 * result + dark2.hashCode()
        result = 31 * result + dark1.hashCode()
        result = 31 * result + accent.hashCode()
        result = 31 * result + light1.hashCode()
        result = 31 * result + light2.hashCode()
        result = 31 * result + light3.hashCode()
        return result
    }

    override fun toString(): String =
        "WindowsAccentPalette(dark3=$dark3, dark2=$dark2, dark1=$dark1, accent=$accent, " +
            "light1=$light1, light2=$light2, light3=$light3)"
}

/**
 * Composable that reactively returns the Windows accent palette: the accent color and the
 * light and dark shades the shell generates from it.
 *
 * Windows only: returns null on other platforms (macOS and Linux expose a single accent color,
 * see [dev.nucleusframework.systemcolor.systemAccentColor]) and when the palette cannot be read.
 * Automatically updates when the user changes the accent color.
 */
@Composable
public fun windowsAccentPalette(): WindowsAccentPalette? {
    if (Platform.Current != Platform.Windows) return null
    val paletteState = remember { mutableStateOf(WindowsSystemColorDetector.getAccentPalette()) }
    DisposableEffect(Unit) {
        val listener = Consumer<WindowsAccentPalette> { paletteState.value = it }
        WindowsSystemColorDetector.registerPaletteListener(listener)
        onDispose {
            WindowsSystemColorDetector.removePaletteListener(listener)
        }
    }
    return paletteState.value
}
