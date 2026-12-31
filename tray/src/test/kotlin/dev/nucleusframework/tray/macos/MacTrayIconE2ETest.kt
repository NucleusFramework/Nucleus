package dev.nucleusframework.tray.macos

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import dev.nucleusframework.tray.NativeTray
import dev.nucleusframework.tray.utils.IconRenderProperties
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The image a real `NSStatusItem` draws for a composable icon: AppKit must find a frame of the
 * exact pixel size at 1x and 2x, never resize a large master by itself.
 */
class MacTrayIconE2ETest {
    @Test
    fun `a composable icon has an exact frame at 1x and 2x`() =
        withTray(IconRenderProperties.forCurrentOperatingSystem()) { snapshot ->
            assertEquals(18 to 18, snapshot.imageWidth to snapshot.imageHeight)
            assertEquals(listOf(18 to 18, 36 to 36), snapshot.frames["shown"])
        }

    @Test
    fun `the light and dark icons have exact frames too`() =
        withTray(IconRenderProperties.forCurrentOperatingSystem(), appearanceIcons = true) { snapshot ->
            for (image in listOf("shown", "light", "dark")) {
                assertEquals(listOf(18 to 18, 36 to 36), snapshot.frames[image], image)
            }
        }

    @Test
    fun `a wide icon keeps its aspect ratio`() =
        withTray(IconRenderProperties.forCurrentOperatingSystem(sceneWidth = 384)) { snapshot ->
            assertEquals(36 to 18, snapshot.imageWidth to snapshot.imageHeight)
            assertEquals(listOf(36 to 18, 72 to 36), snapshot.frames["shown"])
        }

    /** A Retina frame wider than the 256 px an ICO directory can declare: AppKit reads the PNG's own size. */
    @Test
    fun `an icon wider than an ico directory entry still loads`() =
        withTray(IconRenderProperties.forCurrentOperatingSystem(sceneWidth = 1536)) { snapshot ->
            assertEquals(144 to 18, snapshot.imageWidth to snapshot.imageHeight)
            assertEquals(listOf(144 to 18, 288 to 36), snapshot.frames["shown"])
        }

    private fun withTray(
        properties: IconRenderProperties,
        appearanceIcons: Boolean = false,
        verify: (MacProbe.Snapshot) -> Unit,
    ) {
        if (!MacProbe.isMac) return
        val tray = NativeTray()
        try {
            tray.updateComposable(
                iconContent = { Icon(Color.Red) },
                iconRenderProperties = properties,
                tooltip = "icon",
                lightIconContent = if (appearanceIcons) ({ Icon(Color.Black) }) else null,
                darkIconContent = if (appearanceIcons) ({ Icon(Color.White) }) else null,
            )
            verify(
                MacProbe.awaitValue("icon shown") {
                    MacProbe.snapshot(tray.instanceKey())?.takeIf {
                        it.imageHeight > 0 && (!appearanceIcons || "dark" in it.frames)
                    }
                },
            )
        } finally {
            tray.dispose()
            MacProbe.awaitStatusItems(0, "status item of the test released")
        }
    }
}

@Composable
private fun Icon(color: Color) {
    Box(Modifier.fillMaxSize().background(color))
}
