package dev.nucleusframework.packaging

import dev.nucleusframework.desktop.application.dsl.CompressionLevel
import dev.nucleusframework.desktop.application.dsl.GarbageCollector
import dev.nucleusframework.desktop.application.dsl.TargetFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PackagingConfigTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `default PackagingConfig exposes expected defaults`() {
        val config = PackagingConfig()
        assertNull(config.mainClass)
        assertTrue(config.jvmArgs.isEmpty())
        assertNull(config.garbageCollector)
        assertEquals("1.0.0", config.nativeDistributions.packageVersion)
        assertNull(config.nativeDistributions.compressionLevel)
        assertTrue(config.nativeDistributions.isSandboxed(TargetFormat.Flatpak))
        assertFalse(config.nativeDistributions.isSandboxed(TargetFormat.Deb))
        assertFalse(config.nativeDistributions.isAotCacheEnabled)
        assertEquals(CompressionLevel.Maximum, CompressionLevel.Maximum)
        assertEquals(GarbageCollector.G1, GarbageCollector.G1)
    }

    @Test
    fun `PackagingInputs holds resolved paths without scanning`() {
        val root = tempFolder.root
        val mainJar = root.resolve("app.jar")
        val outputDir = root.resolve("out")
        val inputs =
            PackagingInputs(
                mainClass = "com.example.MainKt",
                mainJar = mainJar,
                runtimeJars = listOf(mainJar),
                outputDir = outputDir,
                projectDir = root,
            )
        assertEquals("com.example.MainKt", inputs.mainClass)
        assertEquals(root, inputs.projectDir)
        assertEquals(outputDir, inputs.outputDir)
        assertEquals(mainJar, inputs.mainJar)
        assertEquals(listOf(mainJar), inputs.runtimeJars)
        assertTrue(inputs.projectClassDirs.isEmpty())
    }

    @Test
    fun `PackagingServices defaults to NoopNucleusLogger and ProcessBuilderExecutor`() {
        val services = PackagingServices()
        assertEquals(NoopNucleusLogger, services.logger)
        assertEquals(ProcessBuilderExecutor, services.processExecutor)
    }

    @Test
    fun `ProcessResult succeeded reflects exitCode zero`() {
        assertTrue(ProcessResult(0, "ok").succeeded)
        assertFalse(ProcessResult(1, "fail").succeeded)
    }
}
