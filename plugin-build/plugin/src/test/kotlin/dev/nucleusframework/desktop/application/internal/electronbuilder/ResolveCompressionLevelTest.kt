package dev.nucleusframework.desktop.application.internal.electronbuilder

import dev.nucleusframework.desktop.application.dsl.CompressionLevel
import dev.nucleusframework.desktop.application.dsl.JvmApplicationDistributions
import dev.nucleusframework.desktop.application.dsl.TargetFormat
import dev.nucleusframework.desktop.application.internal.toDistributionsConfig
import dev.nucleusframework.packaging.NucleusPackaging
import dev.nucleusframework.packaging.PackagingConfig
import dev.nucleusframework.packaging.ResolveInstallerInputsRequest
import org.gradle.testfixtures.ProjectBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Per-format compression overrides for AppImage and Windows portable.
 *
 * Global [JvmApplicationDistributions.compressionLevel] stays the default; format-local
 * settings win so apps can keep Ultra for DEB/DMG while packaging AppImage/portable lighter.
 */
class ResolveCompressionLevelTest {
    private fun distributions(): JvmApplicationDistributions =
        ProjectBuilder.builder().build().objects.newInstance(JvmApplicationDistributions::class.java)

    private fun resolvedCompressionId(
        dist: JvmApplicationDistributions,
        format: TargetFormat,
    ): String? {
        val yaml =
            NucleusPackaging
                .resolveInstallerInputs(
                    config = PackagingConfig(nativeDistributions = dist.toDistributionsConfig()),
                    request = ResolveInstallerInputsRequest(targetFormat = format, fallbackPackageName = "demo"),
                ).configYaml
        return Regex("^compression: \"([^\"]+)\"$", RegexOption.MULTILINE).find(yaml)?.groupValues?.get(1)
    }

    @Test
    fun `null global and no override yields null`() {
        val dist = distributions()
        assertNull(resolvedCompressionId(dist, TargetFormat.AppImage))
        assertNull(resolvedCompressionId(dist, TargetFormat.Portable))
        assertNull(resolvedCompressionId(dist, TargetFormat.Deb))
    }

    @Test
    fun `global level applies to every format without override`() {
        val dist = distributions()
        dist.compressionLevel = CompressionLevel.Ultra

        assertEquals(CompressionLevel.Ultra.id, resolvedCompressionId(dist, TargetFormat.AppImage))
        assertEquals(CompressionLevel.Ultra.id, resolvedCompressionId(dist, TargetFormat.Portable))
        assertEquals(CompressionLevel.Ultra.id, resolvedCompressionId(dist, TargetFormat.Deb))
        assertEquals(CompressionLevel.Ultra.id, resolvedCompressionId(dist, TargetFormat.Nsis))
        assertEquals(CompressionLevel.Ultra.id, resolvedCompressionId(dist, TargetFormat.Dmg))
    }

    @Test
    fun `appImage override wins over global`() {
        val dist = distributions()
        dist.compressionLevel = CompressionLevel.Ultra
        dist.linux.appImage.compressionLevel = CompressionLevel.Normal

        assertEquals(CompressionLevel.Normal.id, resolvedCompressionId(dist, TargetFormat.AppImage))
        // Sibling Linux formats keep the global level.
        assertEquals(CompressionLevel.Ultra.id, resolvedCompressionId(dist, TargetFormat.Deb))
        assertEquals(CompressionLevel.Ultra.id, resolvedCompressionId(dist, TargetFormat.Rpm))
    }

    @Test
    fun `portable override wins over global`() {
        val dist = distributions()
        dist.compressionLevel = CompressionLevel.Ultra
        dist.windows.portable.compressionLevel = CompressionLevel.Store

        assertEquals(CompressionLevel.Store.id, resolvedCompressionId(dist, TargetFormat.Portable))
        // Sibling Windows formats keep the global level.
        assertEquals(CompressionLevel.Ultra.id, resolvedCompressionId(dist, TargetFormat.Nsis))
        assertEquals(CompressionLevel.Ultra.id, resolvedCompressionId(dist, TargetFormat.Msi))
    }

    @Test
    fun `format override without global is still used`() {
        val dist = distributions()
        dist.linux.appImage.compressionLevel = CompressionLevel.Store
        dist.windows.portable.compressionLevel = CompressionLevel.Normal

        assertEquals(CompressionLevel.Store.id, resolvedCompressionId(dist, TargetFormat.AppImage))
        assertEquals(CompressionLevel.Normal.id, resolvedCompressionId(dist, TargetFormat.Portable))
        assertNull(resolvedCompressionId(dist, TargetFormat.Deb))
    }

    @Test
    fun `appImage and portable overrides are independent`() {
        val dist = distributions()
        dist.compressionLevel = CompressionLevel.Maximum
        dist.linux.appImage.compressionLevel = CompressionLevel.Normal
        dist.windows.portable.compressionLevel = CompressionLevel.Store

        assertEquals(CompressionLevel.Normal.id, resolvedCompressionId(dist, TargetFormat.AppImage))
        assertEquals(CompressionLevel.Store.id, resolvedCompressionId(dist, TargetFormat.Portable))
        assertEquals(CompressionLevel.Maximum.id, resolvedCompressionId(dist, TargetFormat.Nsis))
    }
}
