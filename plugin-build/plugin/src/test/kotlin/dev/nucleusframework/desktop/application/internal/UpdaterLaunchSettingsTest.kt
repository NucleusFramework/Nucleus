package dev.nucleusframework.desktop.application.internal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UpdaterLaunchSettingsTest {
    @Test
    fun `settings map to the environment names the runtime reads`() {
        assertEquals("NUCLEUS_UPDATER_FEED_URL", UpdaterLaunchSettings.environmentName("nucleus.updater.feedUrl"))
        assertEquals("NUCLEUS_UPDATER_SIMULATE", UpdaterLaunchSettings.environmentName("nucleus.updater.simulate"))
        assertEquals(
            "NUCLEUS_UPDATER_SIMULATE_JUST_UPDATED_FROM",
            UpdaterLaunchSettings.environmentName("nucleus.updater.simulate.justUpdatedFrom"),
        )
    }

    @Test
    fun `byte rates accept plain, k and m suffixes`() {
        assertEquals(2_000_000L, UpdaterLaunchSettings.parseByteRate("2000000"))
        assertEquals(512L * 1024, UpdaterLaunchSettings.parseByteRate("512k"))
        assertEquals(3L * 1024 * 1024 / 2, UpdaterLaunchSettings.parseByteRate("1.5M"))
        assertNull(UpdaterLaunchSettings.parseByteRate("fast"))
        assertNull(UpdaterLaunchSettings.parseByteRate("0"))
    }
}
