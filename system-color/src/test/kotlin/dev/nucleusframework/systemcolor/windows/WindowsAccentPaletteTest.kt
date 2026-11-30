package dev.nucleusframework.systemcolor.windows

import androidx.compose.ui.graphics.luminance
import dev.nucleusframework.core.runtime.Platform
import org.junit.jupiter.api.Assumptions.assumeTrue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class WindowsAccentPaletteTest {
    @Test
    fun readsShellPaletteAroundTheDwmAccent() {
        assumeTrue(Platform.Current == Platform.Windows && NativeWindowsSystemColorBridge.isLoaded)

        val palette = assertNotNull(NativeWindowsSystemColorBridge.getAccentPalette())
        println(palette)

        // UISettings' Accent is the color stored in the DWM key.
        val dwmAccent = NativeWindowsSystemColorBridge.getAccentColor()
        if (dwmAccent != null) {
            assertEquals(dwmAccent.copy(alpha = 1f), palette.accent.copy(alpha = 1f))
        }

        val darkToLight =
            listOf(
                palette.dark3,
                palette.dark2,
                palette.dark1,
                palette.accent,
                palette.light1,
                palette.light2,
                palette.light3,
            )
        darkToLight.zipWithNext().forEach { (darker, lighter) ->
            assertTrue(darker.luminance() <= lighter.luminance(), "$darker should not be lighter than $lighter")
        }
    }
}
