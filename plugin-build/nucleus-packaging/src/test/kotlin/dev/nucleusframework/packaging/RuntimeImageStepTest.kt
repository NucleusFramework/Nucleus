package dev.nucleusframework.packaging

import dev.nucleusframework.desktop.application.internal.CoreRuntimeImage
import dev.nucleusframework.internal.utils.executableName
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class RuntimeImageStepTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `checkRuntime probes version, vendor, and modules using ProcessExecutor`() {
        val fakeJdk = createFakeJdk("java", "jlink", "jpackage", "jdeps", "keytool")
        val fakeExec =
            ProcessExecutor { cmd, _, _ ->
                when {
                    cmd.contains("--list-modules") ->
                        ProcessResult(0, "java.base@25.0.1\njava.desktop@25.0.1\njdk.jlink@25.0.1\n")
                    else ->
                        ProcessResult(
                            0,
                            """
                            Property settings:
                                java.vendor = Eclipse Adoptium
                                java.version = 25.0.1
                            """.trimIndent(),
                        )
                }
            }

        val info =
            NucleusPackaging.checkRuntime(
                request = CheckRuntimeRequest(javaHome = fakeJdk, targetOs = TargetOs.Linux),
                services = PackagingServices(processExecutor = fakeExec),
            )

        assertEquals(25, info.featureVersion)
        assertEquals("25.0.1", info.rawVersion)
        assertEquals("Eclipse Adoptium", info.vendor)
        assertEquals(listOf("java.base", "java.desktop", "jdk.jlink"), info.availableModules)
        assertTrue(info.hasJlink)
        assertTrue(info.hasJpackage)
        assertTrue(info.hasJdeps)
    }

    @Test
    fun `checkRuntime rejects Homebrew JDK on macOS when checkJdkVendor is enabled`() {
        val fakeJdk = createFakeJdk("java", "jlink", "jpackage")
        val fakeExec =
            ProcessExecutor { cmd, _, _ ->
                if (cmd.contains("--list-modules")) {
                    ProcessResult(0, "java.base@21\n")
                } else {
                    ProcessResult(0, "java.vendor = Homebrew\njava.version = 21.0.2\n")
                }
            }

        val error =
            runCatching {
                NucleusPackaging.checkRuntime(
                    request =
                        CheckRuntimeRequest(
                            javaHome = fakeJdk,
                            checkJdkVendor = true,
                            targetOs = TargetOs.MacOS,
                        ),
                    services = PackagingServices(processExecutor = fakeExec),
                )
            }.exceptionOrNull()
        assertTrue(error?.message?.contains("Homebrew") == true)
    }

    @Test
    fun `buildJlinkArgs includes stripJreFonts exclusion and compression`() {
        val outDir = tempFolder.newFolder("rt")
        val args =
            CoreRuntimeImage.buildJlinkArgs(
                modules = listOf("java.base", "java.desktop"),
                outputDir = outDir,
                stripJreFonts = true,
                compressionArg = "zip-6",
            )
        assertTrue(args.contains("--add-modules"))
        assertTrue(args.contains("java.base,java.desktop"))
        assertTrue(args.contains("--exclude-files=glob:/java.desktop/lib/fonts/**"))
        assertTrue(args.contains("--compress"))
        assertTrue(args.contains("zip-6"))
        assertTrue(args.contains(outDir.absolutePath))

        val withoutStrip =
            CoreRuntimeImage.buildJlinkArgs(
                modules = listOf("java.base"),
                outputDir = outDir,
                stripJreFonts = false,
            )
        assertFalse(withoutStrip.contains("--exclude-files=glob:/java.desktop/lib/fonts/**"))
    }

    private fun createFakeJdk(vararg tools: String): File {
        val jdkDir = tempFolder.newFolder("fake-jdk")
        val bin = jdkDir.resolve("bin").apply { mkdirs() }
        for (tool in tools) {
            bin.resolve(executableName(tool)).writeText("#!/bin/sh\n")
        }
        return jdkDir
    }
}
