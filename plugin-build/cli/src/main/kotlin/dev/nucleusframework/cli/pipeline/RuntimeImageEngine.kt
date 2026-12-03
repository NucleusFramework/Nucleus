package dev.nucleusframework.cli.pipeline

import dev.nucleusframework.cli.config.DistributionsConfig
import dev.nucleusframework.cli.core.CliLogger
import dev.nucleusframework.cli.core.FileUtils
import dev.nucleusframework.cli.core.LogMode
import dev.nucleusframework.cli.core.NucleusCliException
import dev.nucleusframework.cli.core.OsUtils
import dev.nucleusframework.cli.core.ProcessRunner
import dev.nucleusframework.cli.core.ProcessSpec
import dev.nucleusframework.cli.toolchains.JdkInfo
import dev.nucleusframework.cli.toolchains.JdkProvisioner
import java.io.File

/**
 * Handles JDK runtime inspection (`check-runtime`), JPMS module discovery (`suggest-modules`),
 * custom runtime image creation via `jlink` (with `stripJreFonts`, `--strip-debug`, JEP 493
 * `jdk.jlink` filtering), and CA certificate patching via `keytool`.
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
        val jdeps = OsUtils.jvmTool(javaHome, "jdeps")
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
        val suggested =
            res.stdout
                .trim()
                .split(',', '\n', '\r')
                .map { it.trim() }
                .filter { it.isNotEmpty() && !it.startsWith("Warning:") }
                .distinct()
                .sorted()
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
        FileUtils.deleteRecursivelySafe(runtimeDir)
        runtimeDir.parentFile?.mkdirs()

        val modules =
            if (dist.includeAllModules) {
                // JEP 493 JDKs (without jmods/) refuse to link jdk.jlink, and shipped apps never need it.
                jdkInfo.availableModules.filterNot { it == "jdk.jlink" }
            } else {
                dist.modules.distinct()
            }

        if (modules.isEmpty()) {
            throw NucleusCliException("No JDK modules configured for jlink runtime image")
        }

        val jlink = OsUtils.jvmTool(javaHome, "jlink")
        val args = mutableListOf<String>()
        args += listOf("--add-modules", modules.joinToString(","))
        args += "--strip-debug"
        args += "--no-header-files"
        args += "--no-man-pages"
        args += "--strip-native-commands"
        if (dist.stripJreFonts) {
            args += "--exclude-files=glob:/java.desktop/lib/fonts/**"
        }
        val compressLevel = if (jdkInfo.featureVersion >= JLINK_ZIP_COMPRESS_MIN_JDK) "zip-6" else "2"
        args += listOf("--compress", compressLevel)
        args += listOf("--output", runtimeDir.absolutePath)

        logger.lifecycle(
            "Creating custom JRE with jlink (${modules.size} modules, stripJreFonts=${dist.stripJreFonts})",
        )
        runner.run(ProcessSpec(executable = jlink, args = args, logMode = LogMode.OnlyWhenVerbose))

        if (dist.trustedCertificates.isNotEmpty()) {
            patchCaCertificates(javaHome, runtimeDir, dist.trustedCertificates, projectDir, logger, runner)
        }
        return runtimeDir
    }

    private const val JLINK_ZIP_COMPRESS_MIN_JDK = 21

    /** Imports [certificatePaths] into the runtime image's `lib/security/cacerts` via `keytool`. */
    fun patchCaCertificates(
        javaHome: File,
        runtimeDir: File,
        certificatePaths: List<String>,
        projectDir: File,
        logger: CliLogger,
        runner: ProcessRunner,
    ) {
        val cacerts = runtimeDir.resolve("lib/security/cacerts")
        if (!cacerts.isFile) {
            logger.warn("cacerts not found in runtime image at ${cacerts.absolutePath}; skipping CA patch")
            return
        }
        val keytool = OsUtils.jvmTool(javaHome, "keytool")
        for ((index, certPath) in certificatePaths.withIndex()) {
            val certFile = FileUtils.resolvePath(projectDir, certPath)
            if (!certFile.isFile) {
                throw NucleusCliException("Trusted certificate file not found: ${certFile.absolutePath}")
            }
            val alias = "nucleus-ca-$index-${certFile.nameWithoutExtension}"
            logger.info("Importing CA certificate '${certFile.name}' into runtime cacerts (alias=$alias)")
            runner.run(
                ProcessSpec(
                    executable = keytool,
                    args =
                        listOf(
                            "-importcert",
                            "-noprompt",
                            "-trustcacerts",
                            "-alias",
                            alias,
                            "-file",
                            certFile.absolutePath,
                            "-keystore",
                            cacerts.absolutePath,
                            "-storepass",
                            "changeit",
                        ),
                    logMode = LogMode.OnlyWhenVerbose,
                    sensitiveArgs = setOf("changeit"),
                ),
            )
        }
    }
}
