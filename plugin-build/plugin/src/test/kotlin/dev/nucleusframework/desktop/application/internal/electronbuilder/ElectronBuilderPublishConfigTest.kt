package dev.nucleusframework.desktop.application.internal.electronbuilder

import dev.nucleusframework.desktop.application.dsl.JvmApplicationDistributions
import dev.nucleusframework.desktop.application.dsl.PublishSettings
import dev.nucleusframework.desktop.application.dsl.TargetFormat
import dev.nucleusframework.desktop.application.internal.toDistributionsConfig
import dev.nucleusframework.packaging.NucleusPackaging
import dev.nucleusframework.packaging.PackagingConfig
import dev.nucleusframework.packaging.ResolveInstallerInputsRequest
import org.gradle.testfixtures.ProjectBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Verifies the `publishAutoUpdate: false` switch the per-format manifest fix relies on: electron-builder
 * must always stop uploading the S3 `<channel><osSuffix>.yml` (so the plugin publishes a single merged
 * manifest), while artifacts and other providers are untouched.
 */
class ElectronBuilderPublishConfigTest {
    private fun render(configure: PublishSettings.() -> Unit): String {
        val dist = ProjectBuilder.builder().build().objects.newInstance(JvmApplicationDistributions::class.java)
        dist.publish.configure()
        return NucleusPackaging
            .resolveInstallerInputs(
                config = PackagingConfig(nativeDistributions = dist.toDistributionsConfig()),
                request =
                    ResolveInstallerInputsRequest(
                        targetFormat = TargetFormat.Deb,
                        fallbackPackageName = "demo",
                        redactSecrets = false,
                    ),
            ).configYaml
    }

    @Test
    fun `s3 publish always emits publishAutoUpdate false`() {
        val yaml =
            render {
                s3.enabled = true
                s3.bucket = "my-bucket"
            }

        assertTrue(yaml, yaml.contains("- provider: s3"))
        assertTrue(yaml, yaml.contains("publishAutoUpdate: false"))
    }

    @Test
    fun `github-only publish never emits publishAutoUpdate`() {
        val yaml =
            render {
                github.enabled = true
                github.owner = "owner"
                github.repo = "repo"
            }

        assertTrue(yaml, yaml.contains("- provider: github"))
        assertFalse(yaml, yaml.contains("publishAutoUpdate"))
    }

    @Test
    fun `mixed providers suppress only the s3 manifest`() {
        val yaml =
            render {
                github.enabled = true
                github.owner = "owner"
                github.repo = "repo"
                s3.enabled = true
                s3.bucket = "my-bucket"
            }

        // publishAutoUpdate: false appears exactly once (under the s3 entry, not the github entry).
        assertTrue(yaml, yaml.contains("- provider: github"))
        assertTrue(yaml, yaml.contains("- provider: s3"))
        assertEquals(1, Regex("publishAutoUpdate: false").findAll(yaml).count())
    }
}
