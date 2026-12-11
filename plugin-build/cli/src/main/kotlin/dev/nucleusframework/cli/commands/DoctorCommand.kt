package dev.nucleusframework.cli.commands

import dev.nucleusframework.cli.core.CliLogger
import dev.nucleusframework.cli.core.CoreBridge
import dev.nucleusframework.cli.core.LogMode
import dev.nucleusframework.cli.core.ProcessRunner
import dev.nucleusframework.cli.core.ProcessSpec
import dev.nucleusframework.internal.utils.OS
import dev.nucleusframework.internal.utils.currentArch
import dev.nucleusframework.internal.utils.currentOS
import dev.nucleusframework.internal.utils.findExecutableInPath
import dev.nucleusframework.internal.utils.jvmToolPath
import dev.nucleusframework.packaging.GraalvmResolveRequest
import dev.nucleusframework.packaging.GraalvmToolchainConfig
import dev.nucleusframework.packaging.JdkResolveRequest
import dev.nucleusframework.packaging.NucleusPackaging
import dev.nucleusframework.packaging.NucleusToolchains
import java.io.File
import java.util.Locale

/**
 * Implements `nucleus doctor` — inspects the host OS, JDK toolchain (`jlink`, `jpackage`, `jdeps`),
 * Node.js/npm, GraalVM (`native-image`), local Nucleus caches, and OS-native packaging tools.
 */
internal object DoctorCommand {
    /** Runs environment diagnostics and prints a concise summary table. */
    fun run(
        javaHomeOverride: String?,
        logger: CliLogger,
        runner: ProcessRunner,
    ) {
        val services = CoreBridge.asPackagingServices(logger, runner)
        logger.lifecycle("Nucleus CLI Environment Check")
        logger.lifecycle("  OS / Arch       : ${currentOS.id} / ${currentArch.id}")
        logger.lifecycle("  Nucleus cache   : ${NucleusToolchains.defaultCacheRoot().absolutePath}")

        val javaHome =
            runCatching {
                NucleusToolchains.resolveJdk(
                    request =
                        JdkResolveRequest(
                            configuredJavaHome = javaHomeOverride?.takeIf { it.isNotBlank() }?.let(::File),
                            autoDownloadLatest = false,
                        ),
                    services = services,
                )
            }.getOrNull()
        if (javaHome != null) {
            val info = NucleusPackaging.probeRuntime(javaHome, services)
            logger.lifecycle(
                "  JDK             : [OK] Java ${info.featureVersion} (${info.rawVersion}) " +
                    "at ${javaHome.absolutePath}",
            )
            for (tool in listOf("jlink", "jpackage", "jdeps", "keytool")) {
                val f = jvmToolPath(tool, javaHome)
                val status = if (f.isFile) "[OK]" else "[MISSING]"
                logger.lifecycle("    %-14s: %s".format(Locale.ROOT, tool, status))
            }
        } else {
            logger.lifecycle("  JDK             : [MISSING] Set JAVA_HOME or --java-home")
        }

        val node = findExecutableInPath("node")
        val npm = findExecutableInPath("npm")
        if (node != null && npm != null) {
            val ver =
                runner
                    .run(ProcessSpec(node, listOf("--version"), checkExitCode = false, logMode = LogMode.Never))
                    .stdout
                    .trim()
            logger.lifecycle("  Node.js         : [OK] $ver (${node.absolutePath})")
        } else {
            logger.lifecycle("  Node.js         : [AUTO] Not on PATH (will auto-download when packaging)")
        }

        val graal =
            runCatching {
                NucleusToolchains.resolveGraalvm(
                    request =
                        GraalvmResolveRequest(
                            config = GraalvmToolchainConfig(autoDownload = false),
                            additionalSearchRoots = listOf(NucleusToolchains.gradleCacheRoot().resolve("graalvm")),
                        ),
                    services = services,
                )
            }.getOrNull()
        if (graal != null) {
            val kind = if (graal.isOracle) "Oracle" else "Community"
            val ver = graal.version.orEmpty()
            logger.lifecycle("  GraalVM         : [OK] $kind $ver (${graal.home.absolutePath})")
        } else {
            logger.lifecycle(
                "  GraalVM         : [AUTO] Not installed locally (will auto-download when building native)",
            )
        }

        val osTools =
            when (currentOS) {
                OS.Linux ->
                    listOf("dpkg-deb", "rpmbuild", "flatpak-builder", "gpg", "patchelf", "strip", "xvfb-run")
                OS.MacOS -> listOf("codesign", "xcrun", "hdiutil", "productbuild", "pkgbuild", "sips")
                OS.Windows -> listOf("signtool", "makeappx", "rc")
            }
        logger.lifecycle("  OS Tools        :")
        for (tool in osTools) {
            val found = findExecutableInPath(tool)
            val detail = found?.absolutePath ?: "not installed"
            val tag = if (found != null) "[OK]" else "[--]"
            logger.lifecycle("    %-15s %s %s".format(Locale.ROOT, tool, tag, detail))
        }
    }
}
