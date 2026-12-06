package dev.nucleusframework.window.tao.scene

import androidx.compose.foundation.layout.Box
import androidx.compose.ui.Modifier
import androidx.compose.ui.keepScreenOn
import dev.nucleusframework.core.runtime.Platform
import dev.nucleusframework.energymanager.AwakeMode
import dev.nucleusframework.energymanager.EnergyManager
import dev.nucleusframework.window.tao.TaoUriHandler
import org.junit.After
import org.junit.Assume.assumeTrue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class TaoKeepScreenOnTest {
    @After
    fun tearDown() {
        TaoKeepScreenOn.resetForTests()
        EnergyManager.releaseAwake()
    }

    @Test
    fun `PlatformContext setter refcounts across scenes`() {
        assumeAvailable()
        val first = TestContext()
        val second = TestContext()

        first.isKeepScreenOnEnabled = true
        assertTrue(EnergyManager.isAwakeActive())

        second.isKeepScreenOnEnabled = true
        first.isKeepScreenOnEnabled = false
        assertTrue(EnergyManager.isAwakeActive(), "second scene must keep the request")

        second.isKeepScreenOnEnabled = false
        assertFalse(EnergyManager.isAwakeActive())
    }

    @Test
    fun `idempotent setter does not double-acquire`() {
        assumeAvailable()
        val context = TestContext()
        context.isKeepScreenOnEnabled = true
        context.isKeepScreenOnEnabled = true
        context.isKeepScreenOnEnabled = false
        assertFalse(EnergyManager.isAwakeActive())
    }

    @Test
    fun `keepScreenOn does not drop an explicit keepAwake slot`() {
        assumeAvailable()
        EnergyManager.keepAwake(AwakeMode.SYSTEM_AND_DISPLAY)
        val context = TestContext()
        context.isKeepScreenOnEnabled = true
        context.isKeepScreenOnEnabled = false
        assertTrue(EnergyManager.isAwakeActive(), "app-owned keepAwake must survive")
        EnergyManager.releaseAwake()
        assertFalse(EnergyManager.isAwakeActive())
    }

    @Test
    fun `Modifier keepScreenOn attaches and detaches through the scene`() {
        assumeAvailable()
        runTaoSceneTest {
            setContent {
                Box(Modifier.keepScreenOn())
            }
            assertTrue(EnergyManager.isAwakeActive())
        }
        assertFalse(EnergyManager.isAwakeActive())
    }

    @Test
    fun `scenes open links with the OS opener, never AWT's Desktop`() {
        assertSame(TaoUriHandler, TestContext().uriHandler)
        val uri = "https://example.com/a b?q=1&r=2"
        assertEquals(listOf("xdg-open", uri), TaoUriHandler.openerCommand(Platform.Linux, uri))
        assertEquals(listOf("open", uri), TaoUriHandler.openerCommand(Platform.MacOS, uri))
        assertEquals(
            listOf("rundll32", "url.dll,FileProtocolHandler", uri),
            TaoUriHandler.openerCommand(Platform.Windows, uri),
        )
    }

    private fun assumeAvailable() {
        assumeTrue("Energy manager not available", EnergyManager.isAvailable())
    }

    private class TestContext : TaoPlatformContextBase()
}
