package dev.nucleusframework.desktop.application.internal.electronbuilder

import dev.nucleusframework.desktop.application.dsl.JvmApplicationDistributions
import dev.nucleusframework.desktop.application.dsl.TargetFormat
import dev.nucleusframework.desktop.application.internal.toDistributionsConfig
import dev.nucleusframework.packaging.NucleusPackaging
import dev.nucleusframework.packaging.PackagingConfig
import dev.nucleusframework.packaging.ResolveInstallerInputsRequest
import dev.nucleusframework.packaging.TargetArch
import org.gradle.testfixtures.ProjectBuilder
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * `windows { widgets { } }` must change nothing for an app that declares no widget.
 */
class ElectronBuilderAppXWidgetsConfigTest {
    private fun distributions(): JvmApplicationDistributions =
        ProjectBuilder.builder().build().objects.newInstance(JvmApplicationDistributions::class.java)

    @Test
    fun `no widget leaves the appx config untouched`() {
        val yaml =
            NucleusPackaging
                .resolveInstallerInputs(
                    config = PackagingConfig(nativeDistributions = distributions().toDistributionsConfig()),
                    request =
                        ResolveInstallerInputsRequest(
                            targetFormat = TargetFormat.AppX,
                            fallbackPackageName = "Demo",
                            targetArch = TargetArch.X64,
                            executableName = "Demo",
                        ),
                ).configYaml

        assertFalse(yaml, yaml.contains("customManifestPath"))
        assertFalse(yaml, yaml.contains("customExtensionsPath"))
    }
}
