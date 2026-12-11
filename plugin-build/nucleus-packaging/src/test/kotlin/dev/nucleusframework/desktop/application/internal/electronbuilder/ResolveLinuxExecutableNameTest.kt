package dev.nucleusframework.desktop.application.internal.electronbuilder

import dev.nucleusframework.desktop.application.dsl.TargetFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Locks in issue #244: the snap name must be overridable independently of packageName.
 */
class ResolveLinuxExecutableNameTest {
    @Test
    fun `snap name overrides executableName for the snap target`() {
        assertEquals(
            "my-cool-app",
            CoreElectronBuilderPackaging.resolveLinuxExecutableName(
                TargetFormat.Snap,
                snapName = "my-cool-app",
                executableName = "mypkg",
            ),
        )
    }

    @Test
    fun `snap name is ignored for non-snap targets`() {
        assertEquals(
            "mypkg",
            CoreElectronBuilderPackaging.resolveLinuxExecutableName(
                TargetFormat.Deb,
                snapName = "my-cool-app",
                executableName = "mypkg",
            ),
        )
    }

    @Test
    fun `blank snap name falls back to executableName`() {
        assertEquals(
            "mypkg",
            CoreElectronBuilderPackaging.resolveLinuxExecutableName(
                TargetFormat.Snap,
                snapName = "  ",
                executableName = "mypkg",
            ),
        )
    }

    @Test
    fun `null snap name falls back to executableName for the snap target`() {
        assertEquals(
            "mypkg",
            CoreElectronBuilderPackaging.resolveLinuxExecutableName(
                TargetFormat.Snap,
                snapName = null,
                executableName = "mypkg",
            ),
        )
    }

    @Test
    fun `null executableName and no snap name resolves to null`() {
        assertNull(
            CoreElectronBuilderPackaging.resolveLinuxExecutableName(
                TargetFormat.Snap,
                snapName = null,
                executableName = null,
            ),
        )
    }
}
