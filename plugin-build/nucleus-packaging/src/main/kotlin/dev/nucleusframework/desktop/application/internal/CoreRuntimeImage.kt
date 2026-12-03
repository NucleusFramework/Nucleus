package dev.nucleusframework.desktop.application.internal

import dev.nucleusframework.packaging.NucleusLogger
import dev.nucleusframework.packaging.ProcessExecutor
import dev.nucleusframework.desktop.application.dsl.DEFAULT_RUNTIME_MODULES
import dev.nucleusframework.desktop.application.internal.files.cleanDir
import dev.nucleusframework.desktop.application.internal.files.copyTree
import dev.nucleusframework.desktop.application.internal.files.sha256Hex
import dev.nucleusframework.internal.utils.jvmToolPath
import java.io.File
import java.util.Locale

private const val ALIAS_NAME_MAX_LENGTH = 32
private const val ALIAS_HASH_LENGTH = 8
private const val JLINK_ZIP_COMPRESS_MIN_JDK = 21

/**
 * Shared JDK runtime image helpers (`jdeps` module analysis, `jlink` image creation, and
 * `keytool` CA certificate import) used by both `:plugin` and `:cli`.
 */
public object CoreRuntimeImage {
    /** Parses `jdeps --print-module-deps` output into a sorted list of module names. */
    public fun parseSuggestedModules(
        jdepsStdout: String,
        excludeDefaultModules: Boolean = false,
    ): List<String> {
        val defaultModules = if (excludeDefaultModules) DEFAULT_RUNTIME_MODULES.toHashSet() else emptySet()
        return jdepsStdout
            .splitToSequence(',', '\n', '\r')
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("Warning:") && it !in defaultModules }
            .distinct()
            .sorted()
            .toList()
    }

    /** Resolves modules to link with `jlink`, filtering `jdk.jlink` for JEP 493 compatibility. */
    public fun resolveJlinkModules(
        includeAllModules: Boolean,
        availableModules: List<String>,
        configuredModules: List<String>,
    ): List<String> =
        if (includeAllModules) {
            availableModules.filterNot { it == "jdk.jlink" }
        } else {
            configuredModules.distinct()
        }

    /** Returns the recommended `--compress` flag value for [jdkFeatureVersion]. */
    public fun defaultJlinkCompressionArg(jdkFeatureVersion: Int): String =
        if (jdkFeatureVersion >= JLINK_ZIP_COMPRESS_MIN_JDK) "zip-6" else RuntimeCompressionLevel.ZIP.id.toString()

    /** Builds the `jlink` CLI arguments for creating a minimized runtime image at [outputDir]. */
    @Suppress("LongParameterList")
    public fun buildJlinkArgs(
        modules: List<String>,
        outputDir: File?,
        stripDebug: Boolean = true,
        noHeaderFiles: Boolean = true,
        noManPages: Boolean = true,
        stripNativeCommands: Boolean = true,
        stripJreFonts: Boolean = true,
        compressionArg: String? = null,
    ): List<String> =
        buildList {
            if (modules.isNotEmpty()) {
                add("--add-modules")
                add(modules.joinToString(","))
            }
            if (stripDebug) add("--strip-debug")
            if (noHeaderFiles) add("--no-header-files")
            if (noManPages) add("--no-man-pages")
            if (stripNativeCommands) add("--strip-native-commands")
            if (stripJreFonts) add("--exclude-files=glob:/java.desktop/lib/fonts/**")
            if (!compressionArg.isNullOrBlank()) {
                add("--compress")
                add(compressionArg)
            }
            if (outputDir != null) {
                add("--output")
                add(outputDir.absolutePath)
            }
        }

    /**
     * Builds a unique, human-readable keystore alias for [cert] (`<sanitized-name>-<8-char-sha256>`).
     */
    public fun certAlias(cert: File): String {
        val namePart =
            cert.nameWithoutExtension
                .lowercase(Locale.ROOT)
                .replace(Regex("[^a-z0-9_-]"), "-")
                .take(ALIAS_NAME_MAX_LENGTH)
        val hashPart = sha256Hex(cert).take(ALIAS_HASH_LENGTH)
        return "$namePart-$hashPart"
    }

    /**
     * Copies [sourceRuntimeDir] into [destRuntimeDir] (preserving permissions) and imports [certificates]
     * into `cacerts`.
     */
    public fun patchCaCertificates(
        sourceRuntimeDir: File,
        destRuntimeDir: File,
        certificates: List<File>,
        javaHome: File,
        exec: ProcessExecutor,
        logger: NucleusLogger,
    ) {
        if (sourceRuntimeDir.canonicalFile != destRuntimeDir.canonicalFile) {
            cleanDir(destRuntimeDir)
            copyTree(sourceRuntimeDir, destRuntimeDir)
        }
        importCertificatesIntoRuntime(destRuntimeDir, certificates, javaHome, exec, logger)
    }

    /** Imports [certificates] directly into [runtimeDir]`/lib/security/cacerts` via `keytool`. */
    public fun importCertificatesIntoRuntime(
        runtimeDir: File,
        certificates: List<File>,
        javaHome: File,
        exec: ProcessExecutor,
        logger: NucleusLogger,
    ) {
        val cacertsFile = runtimeDir.resolve("lib/security/cacerts")
        check(cacertsFile.exists()) {
            "[caCerts] cacerts not found: ${cacertsFile.absolutePath}"
        }
        val certFiles = certificates.filter { it.exists() }
        if (certFiles.isEmpty()) {
            logger.lifecycle("[caCerts] No certificate files to import")
            return
        }
        val keytool = jvmToolPath("keytool", javaHome).let { if (it.isFile) it.absolutePath else "keytool" }
        for (cert in certFiles) {
            val alias = certAlias(cert)
            logger.lifecycle("[caCerts] Importing ${cert.name} as alias '$alias'")
            val result =
                exec.exec(
                    command =
                        listOf(
                            keytool,
                            "-importcert",
                            "-trustcacerts",
                            "-alias",
                            alias,
                            "-keystore",
                            cacertsFile.absolutePath,
                            "-storepass",
                            "changeit",
                            "-noprompt",
                            "-file",
                            cert.absolutePath,
                        ),
                    workingDir = null,
                    environment = emptyMap(),
                )
            when {
                result.succeeded -> logger.lifecycle("[caCerts] Imported ${cert.name}")
                result.output.contains("already exists") ->
                    logger.lifecycle("[caCerts] Alias '$alias' already exists, skipping ${cert.name}")
                else ->
                    error("[caCerts] keytool failed for ${cert.name} (exit ${result.exitCode}):\n${result.output}")
            }
        }
    }
}
