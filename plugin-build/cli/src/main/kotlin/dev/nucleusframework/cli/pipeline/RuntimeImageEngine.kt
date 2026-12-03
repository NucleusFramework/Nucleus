package dev.nucleusframework.cli.pipeline

import dev.nucleusframework.cli.config.DistributionsConfig
import dev.nucleusframework.cli.core.CliLogger
import dev.nucleusframework.cli.core.CoreBridge
import dev.nucleusframework.cli.core.LogMode
import dev.nucleusframework.cli.core.NucleusCliException
import dev.nucleusframework.cli.core.ProcessRunner
import dev.nucleusframework.cli.core.ProcessSpec
import dev.nucleusframework.cli.toolchains.JdkInfo
import dev.nucleusframework.cli.toolchains.JdkProvisioner
import dev.nucleusframework.desktop.application.internal.CoreRuntimeImage
import dev.nucleusframework.desktop.application.internal.files.deleteRecursivelySafe
import dev.nucleusframework.desktop.application.internal.files.resolvePath
import dev.nucleusframework.internal.utils.jvmToolPath
import java.io.File

/**
 * Handles JDK runtime inspection (`check-runtime`), JPMS module discovery (`suggest-modules`),
 * custom runtime image creation via `jlink`, and CA certificate patching via `:core`'s
 * [CoreRuntimeImage].
 */
internal object RuntimeImageEngine {
    /** Probes and validates [javaHome] for packaging. */
    fun checkRuntime(
        javaHome: File,
        logger: CliLogger,
        runner: ProcessRunner,
    ): JdkInfo {
        val info = JdkProvisioner.probe(javaHome, runner)
        JdkProvisioner.validateForPackaging(info)
        logger.lifecycle(
            "JDK runtime OK: ${info.rawVersion} (feature ${info.featureVersion}, " +
                "${info.availableModules.size} modules) at ${info.javaHome.absolutePath}",
        )
        return info
    }

    /** Runs `jdeps` over [jars] to suggest required JPMS modules for `nativeDistributions.modules`. */
    fun suggestModules(
        javaHome: File,
        jdkInfo: JdkInfo,
        jars: List<File>,
        logger: CliLogger,
        runner: ProcessRunner,
    ): List<String> {
        if (!jdkInfo.hasJdeps) {
            throw NucleusCliException("JDK at ${javaHome.absolutePath} does not provide 'jdeps'")
        }
        val jdeps = jvmToolPath("jdeps", javaHome)
        val args =
            mutableListOf(
                "--ignore-missing-deps",
                "--print-module-deps",
                "--multi-release",
                jdkInfo.featureVersion.toString(),
            )
        jars.forEach { args += it.absolutePath }

        logger.lifecycle("Analyzing JPMS module dependencies with jdeps across ${jars.size} JAR(s)...")
        val res =
            runner.run(
                ProcessSpec(executable = jdeps, args = args, checkExitCode = false, logMode = LogMode.Never),
            )
        val suggested = CoreRuntimeImage.parseSuggestedModules(res.stdout, excludeDefaultModules = false)
        logger.lifecycle("Suggested modules: ${suggested.joinToString(", ")}")
        return suggested
    }

    /** Creates the custom minimized JRE via `jlink` and optionally imports trusted CA certificates. */
    fun createRuntimeImage(
        javaHome: File,
        jdkInfo: JdkInfo,
        dist: DistributionsConfig,
        projectDir: File,
        outputDir: File,
        logger: CliLogger,
        runner: ProcessRunner,
    ): File {
        val runtimeDir = outputDir.resolve("runtime")
        deleteRecursivelySafe(runtimeDir)
        runtimeDir.parentFile?.mkdirs()

        val modules =
            CoreRuntimeImage.resolveJlinkModules(
                includeAllModules = dist.includeAllModules,
                availableModules = jdkInfo.availableModules,
                configuredModules = dist.modules,
            )

        if (modules.isEmpty()) {
            throw NucleusCliException("No JDK modules configured for jlink runtime image")
        }

        val jlink = jvmToolPath("jlink", javaHome)
        val args =
            buildList {
                add("--add-modules")
                add(modules.joinToString(","))
                add("--strip-debug")
                add("--no-header-files")
                add("--no-man-pages")
                add("--strip-native-commands")
                if (dist.stripJreFonts) {
                    add("--exclude-files=glob:/java.desktop/lib/fonts/**")
                }
                add("--compress")
                add(CoreRuntimeImage.defaultJlinkCompressionArg(jdkInfo.featureVersion))
                add("--output")
                add(runtimeDir.absolutePath)
            }

        logger.lifecycle(
            "Creating custom JRE with jlink (${modules.size} modules, stripJreFonts=${dist.stripJreFonts})",
        )
        runner.run(ProcessSpec(executable = jlink, args = args, logMode = LogMode.OnlyWhenVerbose))

        if (dist.trustedCertificates.isNotEmpty()) {
            patchCaCertificates(javaHome, runtimeDir, dist.trustedCertificates, projectDir, logger, runner)
        }
        return runtimeDir
    }

    /** Imports [certificatePaths] into the runtime image's `lib/security/cacerts` via `keytool`. */
    fun patchCaCertificates(
        javaHome: File,
        runtimeDir: File,
        certificatePaths: List<String>,
        projectDir: File,
        logger: CliLogger,
        runner: ProcessRunner,
    ) {
        val certFiles =
            certificatePaths.map { certPath ->
                val certFile = resolvePath(projectDir, certPath)
                if (!certFile.isFile) {
                    throw NucleusCliException("Trusted certificate file not found: ${certFile.absolutePath}")
                }
                certFile
            }
        CoreRuntimeImage.importCertificatesIntoRuntime(
            runtimeDir = runtimeDir,
            certificates = certFiles,
            javaHome = javaHome,
            exec = CoreBridge.asCoreExec(runner),
            logger = logger,
        )
    }
}
