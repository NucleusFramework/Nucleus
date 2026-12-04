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
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Guards the fix for issue #251: fpm-generated RPMs omit `%dir` entries for the app's own
 * directory tree, so the jpackage launcher — which discovers the app/runtime dirs by scanning
 * `rpm -ql` for paths ending in /app and /runtime — cannot find its .cfg and fails on Fedora/RHEL.
 * The generated RPM config must pass `--rpm-auto-add-directories` to fpm so it owns those dirs.
 */
class ElectronBuilderRpmConfigTest {
    private fun distributions(): JvmApplicationDistributions =
        ProjectBuilder.builder().build().objects.newInstance(JvmApplicationDistributions::class.java)

    private fun renderLinux(
        distributions: JvmApplicationDistributions,
        targetFormat: TargetFormat,
    ): String =
        NucleusPackaging
            .resolveInstallerInputs(
                config = PackagingConfig(nativeDistributions = distributions.toDistributionsConfig()),
                request =
                    ResolveInstallerInputsRequest(
                        targetFormat = targetFormat,
                        fallbackPackageName = "nucleusdemo",
                        targetArch = TargetArch.X64,
                        executableName = "nucleusdemo",
                    ),
            ).configYaml

    /** [path] as the generator writes it inside a double-quoted YAML string (Windows backslashes escaped). */
    private fun yamlQuoted(path: String): String = "\"${path.replace("\\", "\\\\")}\""

    @Test
    fun `rpm config passes --rpm-auto-add-directories to fpm`() {
        val yaml = renderLinux(distributions(), TargetFormat.Rpm)

        assertTrue(yaml, yaml.contains("rpm:"))
        assertTrue(yaml, yaml.contains("fpm:"))
        assertTrue(yaml, yaml.contains("--rpm-auto-add-directories"))
    }

    @Test
    fun `rpm auto-add coexists with rpm depends`() {
        val distributions = distributions()
        distributions.linux.rpmRequires = listOf("libX11")

        val yaml = renderLinux(distributions, TargetFormat.Rpm)

        assertTrue(yaml, yaml.contains("- \"libX11\""))
        assertTrue(yaml, yaml.contains("--rpm-auto-add-directories"))
    }

    @Test
    fun `deb config does not emit the rpm-only fpm flag`() {
        val yaml = renderLinux(distributions(), TargetFormat.Deb)

        assertTrue(yaml, yaml.contains("deb:"))
        assertFalse(yaml, yaml.contains("--rpm-auto-add-directories"))
    }

    @Test
    fun `deb config passes before-install to fpm when configured`() {
        val project = ProjectBuilder.builder().build()
        val distributions = project.objects.newInstance(JvmApplicationDistributions::class.java)
        val beforeInstall = project.layout.buildDirectory.file("before-install.sh").get().asFile
        beforeInstall.parentFile.mkdirs()
        beforeInstall.writeText("#!/bin/bash\nsystemctl stop wgtunnel-daemon.service || true\n")
        distributions.linux.beforeInstall.set(beforeInstall)

        val yaml = renderLinux(distributions, TargetFormat.Deb)

        assertTrue(yaml, yaml.contains("fpm:"))
        assertTrue(yaml, yaml.contains("--before-install"))
        assertTrue(yaml, yaml.contains(yamlQuoted(beforeInstall.absolutePath)))
        assertFalse(yaml, yaml.contains("--rpm-auto-add-directories"))
    }

    @Test
    fun `rpm config merges before-remove with auto-add-directories`() {
        val project = ProjectBuilder.builder().build()
        val distributions = project.objects.newInstance(JvmApplicationDistributions::class.java)
        val beforeRemove = project.layout.buildDirectory.file("before-remove.sh").get().asFile
        beforeRemove.parentFile.mkdirs()
        beforeRemove.writeText("#!/bin/bash\n")
        distributions.linux.beforeRemove.set(beforeRemove)

        val yaml = renderLinux(distributions, TargetFormat.Rpm)

        assertTrue(yaml, yaml.contains("--rpm-auto-add-directories"))
        assertTrue(yaml, yaml.contains("--before-remove"))
        assertTrue(yaml, yaml.contains(yamlQuoted(beforeRemove.absolutePath)))
    }

    @Test
    fun `desktop entry keeps the display name while productName is the executable name`() {
        val distributions = distributions()
        distributions.appName = "Nucleus Demo"

        val yaml = renderLinux(distributions, TargetFormat.Deb)

        assertTrue(yaml, yaml.contains("      \"Name\": \"Nucleus Demo\""))
    }

    @Test
    fun `explicit desktop Name entry wins over appName`() {
        val distributions = distributions()
        distributions.appName = "Nucleus Demo"
        distributions.linux.appImage.desktopEntries = mapOf("Name" to "Custom")

        val yaml = renderLinux(distributions, TargetFormat.Deb)

        assertTrue(yaml, yaml.contains("      \"Name\": \"Custom\""))
        assertFalse(yaml, yaml.contains("Nucleus Demo"))
    }

    @Test
    fun `snap title is the display name`() {
        val distributions = distributions()
        distributions.appName = "Nucleus Demo"

        val yaml = renderLinux(distributions, TargetFormat.Snap)

        assertTrue(yaml, yaml.contains("  title: \"Nucleus Demo\""))
    }
}
