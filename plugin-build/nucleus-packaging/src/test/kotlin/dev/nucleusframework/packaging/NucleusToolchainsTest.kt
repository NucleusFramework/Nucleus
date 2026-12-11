package dev.nucleusframework.packaging

import dev.nucleusframework.desktop.application.dsl.GraalvmDistribution
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class NucleusToolchainsTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `resolveJdk returns configuredJavaHome when bin java exists and fails otherwise`() {
        val currentJdk = File(System.getProperty("java.home"))
        val resolved = NucleusToolchains.resolveJdk(JdkResolveRequest(configuredJavaHome = currentJdk))
        assertEquals(currentJdk, resolved)

        val emptyDir = tempFolder.newFolder("not-a-jdk")
        val failure =
            runCatching {
                NucleusToolchains.resolveJdk(JdkResolveRequest(configuredJavaHome = emptyDir))
            }.exceptionOrNull()
        assertNotNull(failure)
    }

    @Test
    fun `inspectGraalvm and resolveGraalvm detect Oracle vs Community installations from release file`() {
        val ceHome = createFakeGraalHome("graal-ce", implementor = "GraalVM Community", version = "25.4.4.1.1")
        val oracleHome = createFakeGraalHome("graal-oracle", implementor = "Oracle Corporation", version = "25.0.2")

        val ceInfo = NucleusToolchains.inspectGraalvm(ceHome)
        assertNotNull(ceInfo)
        assertFalse(ceInfo!!.isOracle)
        assertEquals("25.4.4.1.1", ceInfo.version)

        val oracleInfo = NucleusToolchains.inspectGraalvm(oracleHome)
        assertNotNull(oracleInfo)
        assertTrue(oracleInfo!!.isOracle)
        assertEquals("25.0.2", oracleInfo.version)

        val resolved =
            NucleusToolchains.resolveGraalvm(
                GraalvmResolveRequest(
                    config =
                        GraalvmToolchainConfig(
                            distribution = GraalvmDistribution.ORACLE,
                            autoDownload = false,
                        ),
                    installBaseDir = tempFolder.newFolder("empty-cache"),
                    additionalSearchRoots = listOf(ceHome.parentFile),
                ),
            )
        assertEquals(oracleHome.canonicalFile, resolved.home.canonicalFile)
        assertTrue(resolved.isOracle)
    }

    @Test
    fun `resolveNode validates customPath version through ProcessExecutor`() {
        val nodeHome = tempFolder.newFolder("fake-node")
        val binDir = nodeHome.resolve("bin").apply { mkdirs() }
        val nodeBin = binDir.resolve("node").apply { writeText("#!/bin/sh\n") }
        val npmBin = binDir.resolve("npm").apply { writeText("#!/bin/sh\n") }

        val fakeExec =
            ProcessExecutor { _, _, _ ->
                ProcessResult(exitCode = 0, output = "v22.14.0\n")
            }
        val info =
            NucleusToolchains.resolveNode(
                request = NodeResolveRequest(config = NodeJsConfig(customPath = nodeHome.absolutePath)),
                services = PackagingServices(processExecutor = fakeExec),
            )
        assertEquals(nodeBin, info.node)
        assertEquals(npmBin, info.npm)

        val oldExec =
            ProcessExecutor { _, _, _ ->
                ProcessResult(exitCode = 0, output = "v16.20.0\n")
            }
        val failure =
            runCatching {
                NucleusToolchains.resolveNode(
                    request = NodeResolveRequest(config = NodeJsConfig(customPath = nodeHome.absolutePath)),
                    services = PackagingServices(processExecutor = oldExec),
                )
            }.exceptionOrNull()
        assertNotNull(failure)
    }

    @Test
    fun `resolveProguard supports explicit jar and local cache reuse`() {
        val explicitJar = tempFolder.newFile("custom-proguard.jar")
        val explicitResult =
            NucleusToolchains.resolveProguard(
                ProguardResolveRequest(
                    config = ProguardConfig(proguardJar = explicitJar.name),
                    projectDir = tempFolder.root,
                ),
            )
        assertEquals(listOf(explicitJar), explicitResult)

        val cacheDir = tempFolder.newFolder("pg-cache")
        val base = cacheDir.resolve("proguard-base-7.10.0.jar").apply { writeBytes(byteArrayOf(1)) }
        val core = cacheDir.resolve("proguard-core-9.1.7.jar").apply { writeBytes(byteArrayOf(2)) }
        val json = cacheDir.resolve("json-20231013.jar").apply { writeBytes(byteArrayOf(3)) }

        val cachedResult =
            NucleusToolchains.resolveProguard(
                ProguardResolveRequest(
                    config = ProguardConfig(version = "7.10.0"),
                    cacheDir = cacheDir,
                    localMavenRepoDir = null,
                ),
            )
        assertEquals(listOf(base, core, json), cachedResult)
    }

    @Test
    fun `resolveOracleMetadataRepo returns null when disabled and returns localZip when provided`() {
        assertNull(
            NucleusToolchains.resolveOracleMetadataRepo(
                OracleMetadataRepoRequest(config = GraalvmMetadataRepoConfig(enabled = false)),
            ),
        )

        val zip = tempFolder.newFile("oracle-repo.zip")
        val resolved =
            NucleusToolchains.resolveOracleMetadataRepo(
                OracleMetadataRepoRequest(
                    config = GraalvmMetadataRepoConfig(enabled = true, localZip = zip.name),
                    projectDir = tempFolder.root,
                ),
            )
        assertEquals(zip, resolved)
    }

    private fun createFakeGraalHome(
        name: String,
        implementor: String,
        version: String,
    ): File {
        val root = tempFolder.root.resolve("graal-roots").apply { mkdirs() }
        val home = root.resolve(name).apply { mkdirs() }
        val bin = home.resolve("bin").apply { mkdirs() }
        bin.resolve("native-image").writeText("#!/bin/sh\n")
        home.resolve("release").writeText(
            """
            IMPLEMENTOR="$implementor"
            GRAALVM_VERSION="$version"
            """.trimIndent(),
        )
        return home
    }
}
