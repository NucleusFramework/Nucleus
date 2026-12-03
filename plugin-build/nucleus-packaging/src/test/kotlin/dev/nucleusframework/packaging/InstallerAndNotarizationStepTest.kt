package dev.nucleusframework.packaging

import dev.nucleusframework.desktop.application.dsl.TargetFormat
import dev.nucleusframework.desktop.application.internal.NotarizationAuth
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class InstallerAndNotarizationStepTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `electronBuilder config builder covers Linux, macOS, and Windows formats`() {
        val dist =
            DistributionsConfig(
                packageName = "demo",
                appName = "Demo App",
                packageVersion = "1.5.0",
                vendor = "Demo Co",
                fileAssociations =
                    listOf(
                        FileAssociationConfig(
                            mimeType = "application/x-demo",
                            extension = "dmo",
                            description = "Demo Document",
                        ),
                    ),
                urlProtocols = listOf(UrlProtocolConfig(name = "Demo Protocol", schemes = listOf("demo"))),
                macOS = MacOSConfig(bundleID = "com.example.demo"),
                windows = WindowsConfig(nsis = NsisConfig(oneClick = false)),
                linux = LinuxConfig(debMaintainer = "ops@example.com"),
            )
        val baseDir = tempFolder.newFolder("eb-cfg")

        val rpmYaml =
            ElectronBuilderConfigBuilder.generate(
                ElectronBuilderConfigContext(dist, baseDir, TargetFormat.Rpm, TargetArch.X64, "demo"),
            )
        assertTrue(rpmYaml.contains("--rpm-auto-add-directories"))
        assertTrue(rpmYaml.contains("x-scheme-handler/demo;"))
        assertTrue(rpmYaml.contains("publish: null"))

        val dmgYaml =
            ElectronBuilderConfigBuilder.generate(
                ElectronBuilderConfigContext(
                    dist,
                    baseDir,
                    TargetFormat.Dmg,
                    TargetArch.Arm64,
                    "demo",
                    macBundleName = "Demo App",
                ),
            )
        assertTrue(dmgYaml.contains("appId: \"com.example.demo\""))
        assertTrue(dmgYaml.contains("productName: \"Demo App\""))

        val nsisYaml =
            ElectronBuilderConfigBuilder.generate(
                ElectronBuilderConfigContext(dist, baseDir, TargetFormat.Nsis, TargetArch.X64, "demo"),
            )
        assertTrue(nsisYaml.contains("oneClick: false"))
    }

    @Test
    fun `notarization resolveAuth supports keychainProfile, apiKey, and appleID`() {
        val root = tempFolder.newFolder("proj")
        val keychainAuth =
            NotarizationStep.resolveAuth(
                MacOSNotarizationConfig(keychainProfile = "AC_PROFILE", keychainPath = "/tmp/login.keychain"),
                root,
            )
        assertEquals(
            NotarizationAuth.KeychainProfile("AC_PROFILE", "/tmp/login.keychain"),
            keychainAuth,
        )

        val apiKeyAuth =
            NotarizationStep.resolveAuth(
                MacOSNotarizationConfig(apiKeyFile = "keys/AuthKey.p8", apiKeyId = "KEY123", apiIssuer = "ISSUER"),
                root,
            )
        assertEquals(
            NotarizationAuth.ApiKey(root.resolve("keys/AuthKey.p8").absolutePath, "KEY123", "ISSUER"),
            apiKeyAuth,
        )

        val appleIdAuth =
            NotarizationStep.resolveAuth(
                MacOSNotarizationConfig(appleID = "dev@example.com", password = "secret", teamID = "TEAM1"),
                root,
            )
        assertEquals(NotarizationAuth.AppleId("dev@example.com", "secret", "TEAM1"), appleIdAuth)
    }

    @Test
    fun `notarization rejects non-macOS targetOs`() {
        val pkg = tempFolder.newFile("demo.dmg")
        val err =
            runCatching {
                NucleusPackaging.notarize(
                    config = PackagingConfig(),
                    request = NotarizeRequest(packageFile = pkg, targetOs = TargetOs.Linux),
                )
            }.exceptionOrNull()
        assertTrue(err is IllegalStateException)
        assertTrue(err?.message?.contains("macOS") == true)
    }
}
