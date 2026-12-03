package dev.nucleusframework.cli.toolchains

import dev.nucleusframework.cli.core.CliLogger
import dev.nucleusframework.cli.core.CoreBridge
import dev.nucleusframework.cli.core.LogMode
import dev.nucleusframework.cli.core.NucleusCliException
import dev.nucleusframework.cli.core.ProcessRunner
import dev.nucleusframework.cli.core.ProcessSpec
import dev.nucleusframework.cli.core.cliFail
import dev.nucleusframework.desktop.application.internal.NucleusJdkToolchainProvisioner
import dev.nucleusframework.desktop.application.internal.NucleusJdkToolchainRequest
import dev.nucleusframework.internal.utils.currentArch
import dev.nucleusframework.internal.utils.currentOS
import dev.nucleusframework.internal.utils.findExecutableInPath
import dev.nucleusframework.internal.utils.jvmToolPath
import java.io.File

/** Probed capabilities and metadata of a packaging JDK. */
data class JdkInfo(
    val javaHome: File,
    val featureVersion: Int,
    val rawVersion: String,
    val availableModules: List<String>,
    val hasJlink: Boolean,
    val hasJpackage: Boolean,
    val hasJdeps: Boolean,
    val hasKeytool: Boolean,
)

/**
 * Resolves the packaging JDK (explicit `javaHome`, optional auto-provisioned OpenJDK 27 via
 * `:core`'s [NucleusJdkToolchainProvisioner] when `nucleusOptimization.lastJdk` is enabled,
 * `JAVA_HOME`, or current JVM) and probes its version and available JPMS modules.
 */
internal object JdkProvisioner {
    private const val MIN_PACKAGING_JDK = 17

    /** Resolves the packaging JDK home directory. */
    fun resolveJavaHome(
        configuredJavaHome: String?,
        autoDownloadLatest: Boolean,
        logger: CliLogger,
        runner: ProcessRunner,
    ): File {
        if (!configuredJavaHome.isNullOrBlank()) {
            val dir = File(configuredJavaHome)
            if (!jvmToolPath("java", dir).isFile) {
                throw NucleusCliException("Configured javaHome does not contain bin/java: ${dir.absolutePath}")
            }
            return dir
        }

        if (autoDownloadLatest) {
            return NucleusJdkToolchainProvisioner.provision(
                request =
                    NucleusJdkToolchainRequest(
                        os = currentOS,
                        arch = currentArch,
                        installBaseDir = CachePaths.jdkDir(),
                    ),
                exec = CoreBridge.asCoreExec(runner),
                logger = logger,
            )
        }

        val envHome = System.getenv("JAVA_HOME")?.takeIf { it.isNotBlank() }?.let(::File)
        if (envHome != null && jvmToolPath("java", envHome).isFile) {
            return envHome
        }
        val propHome = System.getProperty("java.home")?.takeIf { it.isNotBlank() }?.let(::File)
        if (propHome != null && jvmToolPath("java", propHome).isFile) {
            return propHome
        }
        // In a GraalVM native binary `java.home` is unset; resolve via `java` on PATH (following symlinks).
        val pathJava = findExecutableInPath("java")
        if (pathJava != null) {
            val resolvedHome = pathJava.canonicalFile.parentFile?.parentFile
            if (resolvedHome != null && jvmToolPath("java", resolvedHome).isFile) {
                return resolvedHome
            }
        }
        throw NucleusCliException("No JDK found. Set JAVA_HOME, configure application.javaHome, or pass --java-home.")
    }

    /** Probes [javaHome] for its JDK feature version, available modules, and packaging tools. */
    fun probe(
        javaHome: File,
        runner: ProcessRunner,
    ): JdkInfo {
        val javaBin = jvmToolPath("java", javaHome)
        if (!javaBin.isFile) {
            throw NucleusCliException("Invalid javaHome (missing bin/java): ${javaHome.absolutePath}")
        }
        val verResult =
            runner.run(
                ProcessSpec(
                    executable = javaBin,
                    args = listOf("-version"),
                    logMode = LogMode.Never,
                ),
            )
        val combined = (verResult.stderr + "\n" + verResult.stdout).trim()
        val versionMatch = Regex("""version "([^"]+)"""").find(combined)
        val rawVersion = versionMatch?.groupValues?.get(1) ?: readReleaseVersion(javaHome) ?: "unknown"
        val featureVersion = parseFeatureVersion(rawVersion)

        val modResult =
            runner.run(
                ProcessSpec(
                    executable = javaBin,
                    args = listOf("--list-modules"),
                    checkExitCode = false,
                    logMode = LogMode.Never,
                ),
            )
        val modules =
            modResult.stdout
                .lineSequence()
                .map { it.substringBefore('@').trim() }
                .filter { it.isNotEmpty() }
                .distinct()
                .sorted()
                .toList()

        return JdkInfo(
            javaHome = javaHome,
            featureVersion = featureVersion,
            rawVersion = rawVersion,
            availableModules = modules,
            hasJlink = jvmToolPath("jlink", javaHome).isFile,
            hasJpackage = jvmToolPath("jpackage", javaHome).isFile,
            hasJdeps = jvmToolPath("jdeps", javaHome).isFile,
            hasKeytool = jvmToolPath("keytool", javaHome).isFile,
        )
    }

    /** Validates that [info] satisfies minimum requirements for jlink/jpackage packaging. */
    fun validateForPackaging(info: JdkInfo) {
        if (info.featureVersion < MIN_PACKAGING_JDK) {
            cliFail(
                "Nucleus packaging requires JDK $MIN_PACKAGING_JDK+, but found ${info.rawVersion} " +
                    "at ${info.javaHome.absolutePath}",
            )
        }
        if (!info.hasJlink) {
            cliFail("JDK at ${info.javaHome.absolutePath} is missing 'jlink'")
        }
        if (!info.hasJpackage) {
            cliFail("JDK at ${info.javaHome.absolutePath} is missing 'jpackage'")
        }
    }

    internal fun parseFeatureVersion(raw: String): Int {
        val cleaned = raw.trim().removePrefix("1.")
        val major = cleaned.takeWhile { it.isDigit() }
        return major.toIntOrNull() ?: 0
    }

    private fun readReleaseVersion(javaHome: File): String? =
        javaHome
            .resolve("release")
            .takeIf { it.isFile }
            ?.readLines()
            ?.firstOrNull { it.startsWith("JAVA_VERSION=") }
            ?.substringAfter('=')
            ?.trim('"')
}
