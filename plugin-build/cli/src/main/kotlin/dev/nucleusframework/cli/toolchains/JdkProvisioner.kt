package dev.nucleusframework.cli.toolchains

import dev.nucleusframework.cli.core.CliLogger
import dev.nucleusframework.cli.core.CoreBridge
import dev.nucleusframework.cli.core.NucleusCliException
import dev.nucleusframework.cli.core.ProcessRunner
import dev.nucleusframework.desktop.application.internal.NucleusJdkToolchainProvisioner
import dev.nucleusframework.desktop.application.internal.NucleusJdkToolchainRequest
import dev.nucleusframework.internal.utils.currentArch
import dev.nucleusframework.internal.utils.currentOS
import dev.nucleusframework.internal.utils.findExecutableInPath
import dev.nucleusframework.internal.utils.jvmToolPath
import java.io.File

/**
 * Resolves the packaging JDK (explicit `javaHome`, optional auto-provisioned OpenJDK 27 via
 * `:nucleus-packaging`'s [NucleusJdkToolchainProvisioner] when `nucleusOptimization.lastJdk` is
 * enabled, `JAVA_HOME`, or current JVM).
 */
internal object JdkProvisioner {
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
}
