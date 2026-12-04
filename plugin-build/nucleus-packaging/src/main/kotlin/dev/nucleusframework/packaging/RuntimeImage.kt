package dev.nucleusframework.packaging

import dev.nucleusframework.desktop.application.internal.CoreRuntimeImage
import dev.nucleusframework.desktop.application.internal.files.deleteRecursivelySafe
import dev.nucleusframework.desktop.application.internal.files.normalizedPath
import dev.nucleusframework.desktop.application.internal.files.resolvePath
import dev.nucleusframework.internal.utils.MIN_JAVA_RUNTIME_VERSION
import dev.nucleusframework.internal.utils.jvmToolPath
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Probed capabilities and metadata of a packaging JDK installation. */
@ExperimentalNucleusPackagingApi
public data class JdkRuntimeInfo(
    /** Resolved root directory of the JDK installation. */
    val javaHome: File,
    /** Major/feature Java version (e.g. `17`, `21`, `25`). */
    val featureVersion: Int,
    /** Raw version string reported by the JDK (e.g. `"25.0.1"`). */
    val rawVersion: String,
    /** Reported JDK vendor string (e.g. `"Eclipse Adoptium"`, `"Homebrew"`), if detectable. */
    val vendor: String?,
    /** Sorted list of JPMS modules available in this JDK. */
    val availableModules: List<String>,
    /** Whether `bin/jlink` exists in [javaHome]. */
    val hasJlink: Boolean,
    /** Whether `bin/jpackage` exists in [javaHome]. */
    val hasJpackage: Boolean,
    /** Whether `bin/jdeps` exists in [javaHome]. */
    val hasJdeps: Boolean,
    /** Whether `bin/keytool` exists in [javaHome]. */
    val hasKeytool: Boolean,
)

/** Inputs for [NucleusPackaging.checkRuntime], validating a JDK for desktop packaging. */
@ExperimentalNucleusPackagingApi
public data class CheckRuntimeRequest(
    /** JDK home directory to probe and validate. */
    val javaHome: File,
    /** Rejects Homebrew JDK on macOS (known packaging incompatibilities) when `true`. */
    val checkJdkVendor: Boolean = true,
    /** Requires `jlink` and `jpackage` in addition to `java` when `true`. */
    val requirePackagingTools: Boolean = true,
    /** Target host OS used for vendor compatibility checks (e.g. Homebrew on macOS). */
    val targetOs: TargetOs = TargetOs.current(),
)

/** Inputs for [NucleusPackaging.suggestRuntimeModules], running `jdeps --print-module-deps`. */
@ExperimentalNucleusPackagingApi
public data class SuggestModulesRequest(
    /** Packaging JDK home directory providing `jdeps`. */
    val javaHome: File,
    /** Target JDK feature version passed to `jdeps --multi-release`. */
    val jdkFeatureVersion: Int,
    /** Runtime classpath JARs to analyze. */
    val jars: List<File>,
    /**
     * Optional primary JAR analyzed against `--class-path <jars>`. When `null`, all [jars] are
     * passed directly as positional arguments to `jdeps`.
     */
    val mainJar: File? = null,
    /** Filters out Nucleus's built-in default runtime modules when `true`. */
    val excludeDefaultModules: Boolean = false,
)

/** Inputs for [NucleusPackaging.createRuntimeImage], building a custom JRE via `jlink`. */
@ExperimentalNucleusPackagingApi
public data class RuntimeImageRequest(
    /** Packaging JDK home directory providing `jlink` (and `keytool` if certificates are configured). */
    val javaHome: File,
    /** Destination directory receiving the created runtime image. */
    val outputDir: File,
    /** Feature version of [javaHome] (used to select default `--compress` syntax). */
    val jdkFeatureVersion: Int,
    /** Available JDK modules (required when `config.nativeDistributions.includeAllModules` is `true`). */
    val availableModules: List<String> = emptyList(),
    /** Optional project root used to resolve relative `trustedCertificates` paths. */
    val projectDir: File? = null,
    /** Additional pre-resolved CA certificate files to import into the runtime's `cacerts`. */
    val certificateFiles: List<File> = emptyList(),
    /** Passes `--strip-debug` to `jlink`. */
    val stripDebug: Boolean = true,
    /** Passes `--no-header-files` to `jlink`. */
    val noHeaderFiles: Boolean = true,
    /** Passes `--no-man-pages` to `jlink`. */
    val noManPages: Boolean = true,
    /** Passes `--strip-native-commands` to `jlink`. */
    val stripNativeCommands: Boolean = true,
    /**
     * Optional explicit `--compress` argument; defaults based on [jdkFeatureVersion]
     * when [useDefaultCompression] is `true`.
     */
    val compressionArg: String? = null,
    /**
     * When `true` (default), imports configured `trustedCertificates` into the
     * generated runtime image's `cacerts`.
     */
    val importTrustedCertificates: Boolean = true,
    /**
     * When `true` (default) and [compressionArg] is null, applies the recommended
     * `--compress` level for [jdkFeatureVersion].
     */
    val useDefaultCompression: Boolean = true,
    /** Additional raw CLI arguments prepended before `jlink` options. */
    val extraArgs: List<String> = emptyList(),
)

/** Inputs for [NucleusPackaging.patchCaCertificates], copying a runtime image and importing CA certs. */
@ExperimentalNucleusPackagingApi
public data class PatchCaCertificatesRequest(
    /** Source JLink runtime image directory. */
    val sourceRuntimeDir: File,
    /** Destination directory receiving the patched runtime image copy (may equal [sourceRuntimeDir] for in-place). */
    val destRuntimeDir: File,
    /** PEM or DER CA certificate files to import into `lib/security/cacerts`. */
    val certificates: List<File>,
    /** JDK home directory providing `keytool`. */
    val javaHome: File,
)

/** Inputs for [NucleusPackaging.patchMacJvm], creating a vtool-patched `java` launcher mirror. */
@ExperimentalNucleusPackagingApi
public data class PatchMacJvmRequest(
    /** Source JDK home directory whose `bin/java` is copied and patched. */
    val sourceJavaHome: File,
    /** Destination mirror JDK directory receiving `bin/java` and symlinked `lib/`. */
    val outputJavaHome: File,
    /** Minimum macOS version passed to `vtool -set-build-version`. */
    val minimumSystemVersion: String,
    /** Target macOS SDK version passed to `vtool -set-build-version` (e.g. `"26.0"`). */
    val sdkVersion: String,
)

@OptIn(ExperimentalNucleusPackagingApi::class)
internal object RuntimeImageStep {
    fun probeRuntime(
        javaHome: File,
        services: PackagingServices,
    ): JdkRuntimeInfo {
        val javaBin = jvmToolPath("java", javaHome)
        if (!javaBin.isFile) {
            error(
                "Failed to check JDK distribution: '${javaBin.name}' is missing\n" +
                    "JDK distribution path: ${javaHome.absolutePath}",
            )
        }

        val releaseProps = readReleaseProperties(javaHome)
        val verResult =
            services.processExecutor.exec(
                command = listOf(javaBin.absolutePath, "-XshowSettings:properties", "-version"),
                workingDir = null,
                environment = emptyMap(),
            )
        val combined = verResult.output.trim()
        val rawVersion =
            extractJavaProperty(combined, "java.version")
                ?: Regex("""version "([^"]+)"""").find(combined)?.groupValues?.get(1)
                ?: releaseProps["JAVA_VERSION"]
                ?: "unknown"
        val featureVersion = parseFeatureVersion(rawVersion)
        val vendor =
            extractJavaProperty(combined, "java.vendor")
                ?: releaseProps["IMPLEMENTOR"]

        val modResult =
            services.processExecutor.exec(
                command = listOf(javaBin.absolutePath, "--list-modules"),
                workingDir = null,
                environment = emptyMap(),
            )
        val modules =
            modResult.stdout
                .lineSequence()
                .map { it.substringBefore('@').trim() }
                .filter { it.isNotEmpty() }
                .distinct()
                .sorted()
                .toList()

        return JdkRuntimeInfo(
            javaHome = javaHome,
            featureVersion = featureVersion,
            rawVersion = rawVersion,
            vendor = vendor,
            availableModules = modules,
            hasJlink = jvmToolPath("jlink", javaHome).isFile,
            hasJpackage = jvmToolPath("jpackage", javaHome).isFile,
            hasJdeps = jvmToolPath("jdeps", javaHome).isFile,
            hasKeytool = jvmToolPath("keytool", javaHome).isFile,
        )
    }

    fun checkRuntime(
        request: CheckRuntimeRequest,
        services: PackagingServices,
    ): JdkRuntimeInfo {
        val javaHome = request.javaHome
        val requiredToolNames =
            if (request.requirePackagingTools) listOf("java", "jlink", "jpackage") else listOf("java")
        val missing =
            requiredToolNames
                .map { jvmToolPath(it, javaHome) }
                .filterNot { it.exists() }
                .map { "'${it.name}'" }
        if (missing.isNotEmpty()) {
            val detail =
                if (missing.size == 1) {
                    "${missing.single()} is missing"
                } else {
                    "${missing.joinToString(", ")} are missing"
                }
            error(
                "Failed to check JDK distribution: $detail\n" +
                    "JDK distribution path: ${javaHome.absolutePath}",
            )
        }

        val info = probeRuntime(javaHome, services)
        check(info.featureVersion >= MIN_JAVA_RUNTIME_VERSION) {
            "Failed to check JDK distribution: minimum required JDK version is '$MIN_JAVA_RUNTIME_VERSION', " +
                "but actual version is '${info.featureVersion}' (${info.rawVersion})\n" +
                "JDK distribution path: ${javaHome.absolutePath}"
        }

        if (request.checkJdkVendor) {
            val vendor = info.vendor
            if (vendor == null) {
                services.logger.warn("JDK vendor probe failed: ${javaHome.absolutePath}")
            } else if (request.targetOs == TargetOs.MacOS && vendor.equals("homebrew", ignoreCase = true)) {
                error(
                    """
                        |Homebrew's JDK distribution may cause issues with packaging.
                        |See: https://github.com/JetBrains/compose-multiplatform/issues/3107
                        |Possible solutions:
                        |* Use other vendor's JDK distribution, such as Amazon Corretto;
                        |* Disable vendor check if you want to continue using Homebrew distribution at your own risk.
                    """.trimMargin(),
                )
            }
        }

        services.logger.lifecycle(
            "JDK runtime OK: ${info.rawVersion} (feature ${info.featureVersion}, " +
                "${info.availableModules.size} modules) at ${info.javaHome.absolutePath}",
        )
        return info
    }

    fun suggestModules(
        request: SuggestModulesRequest,
        services: PackagingServices,
    ): List<String> {
        val jdeps = jvmToolPath("jdeps", request.javaHome)
        check(jdeps.isFile) {
            "JDK at ${request.javaHome.absolutePath} does not provide '${jdeps.name}'"
        }
        val args =
            buildList {
                add("--print-module-deps")
                add("--ignore-missing-deps")
                add("--multi-release")
                add(request.jdkFeatureVersion.toString())
                if (request.mainJar != null) {
                    add("--class-path")
                    add(request.jars.joinToString(File.pathSeparator) { it.normalizedPath() })
                    add(request.mainJar.normalizedPath())
                } else {
                    request.jars.forEach { add(it.absolutePath) }
                }
            }

        services.logger.lifecycle("Analyzing JPMS module dependencies with jdeps across ${request.jars.size} JAR(s)...")
        val result =
            services.processExecutor.exec(
                command = listOf(jdeps.absolutePath) + args,
                workingDir = null,
                environment = emptyMap(),
            )
        val suggested = CoreRuntimeImage.parseSuggestedModules(result.stdout, request.excludeDefaultModules)
        services.logger.lifecycle("Suggested modules: ${suggested.joinToString(", ")}")
        return suggested
    }

    fun createRuntimeImage(
        config: PackagingConfig,
        request: RuntimeImageRequest,
        services: PackagingServices,
    ): File {
        val dist = config.nativeDistributions
        val runtimeDir = request.outputDir
        deleteRecursivelySafe(runtimeDir)
        runtimeDir.parentFile?.mkdirs()

        val modules =
            CoreRuntimeImage.resolveJlinkModules(
                includeAllModules = dist.includeAllModules,
                availableModules = request.availableModules,
                configuredModules = dist.modules,
            )
        check(modules.isNotEmpty()) {
            "No JDK modules configured for jlink runtime image"
        }

        val jlink = jvmToolPath("jlink", request.javaHome)
        val compression =
            request.compressionArg
                ?: if (request.useDefaultCompression) {
                    CoreRuntimeImage.defaultJlinkCompressionArg(request.jdkFeatureVersion)
                } else {
                    null
                }
        val args =
            request.extraArgs +
                CoreRuntimeImage.buildJlinkArgs(
                    modules = modules,
                    outputDir = runtimeDir,
                    stripDebug = request.stripDebug,
                    noHeaderFiles = request.noHeaderFiles,
                    noManPages = request.noManPages,
                    stripNativeCommands = request.stripNativeCommands,
                    stripJreFonts = dist.stripJreFonts,
                    compressionArg = compression,
                )

        services.logger.lifecycle(
            "Creating custom JRE with jlink (${modules.size} modules, stripJreFonts=${dist.stripJreFonts})",
        )
        val execResult =
            services.processExecutor.exec(
                command = listOf(jlink.absolutePath) + args,
                workingDir = null,
                environment = emptyMap(),
            )
        if (!execResult.succeeded) {
            error("jlink failed with exit code ${execResult.exitCode}:\n${execResult.output.trim()}")
        }

        if (request.importTrustedCertificates) {
            val certs =
                resolveTrustedCertificates(
                    dist.trustedCertificates,
                    request.projectDir,
                    request.certificateFiles,
                )
            if (certs.isNotEmpty()) {
                CoreRuntimeImage.importCertificatesIntoRuntime(
                    runtimeDir = runtimeDir,
                    certificates = certs,
                    javaHome = request.javaHome,
                    exec = services.processExecutor,
                    logger = services.logger,
                )
            }
        }
        return runtimeDir
    }

    fun patchCaCertificates(
        request: PatchCaCertificatesRequest,
        services: PackagingServices,
    ): File {
        CoreRuntimeImage.patchCaCertificates(
            sourceRuntimeDir = request.sourceRuntimeDir,
            destRuntimeDir = request.destRuntimeDir,
            certificates = request.certificates,
            javaHome = request.javaHome,
            exec = services.processExecutor,
            logger = services.logger,
        )
        return request.destRuntimeDir
    }

    fun patchMacJvm(
        request: PatchMacJvmRequest,
        services: PackagingServices,
    ): File {
        val sourceBin = File(request.sourceJavaHome, "bin/java")
        if (!sourceBin.exists()) {
            services.logger.warn("Source java binary not found at ${sourceBin.absolutePath} — skipping patch.")
            return request.outputJavaHome
        }
        val vtool = File("/usr/bin/vtool")
        if (!vtool.exists()) {
            services.logger.warn(
                "vtool not found at /usr/bin/vtool — skipping macOS SDK version patch. " +
                    "Install Xcode Command Line Tools to enable Liquid Glass.",
            )
            return request.outputJavaHome
        }

        val outHome = request.outputJavaHome
        outHome.mkdirs()
        val binDir = File(outHome, "bin").apply { mkdirs() }
        val patchedBin = File(binDir, "java")

        val libLink = File(outHome, "lib")
        if (Files.isSymbolicLink(libLink.toPath()) || libLink.exists()) libLink.delete()
        Files.createSymbolicLink(libLink.toPath(), File(request.sourceJavaHome, "lib").toPath())

        Files.copy(sourceBin.toPath(), patchedBin.toPath(), StandardCopyOption.REPLACE_EXISTING)
        patchedBin.setExecutable(true)

        services.logger.lifecycle(
            "Patching JVM binary: minos=${request.minimumSystemVersion} sdk=${request.sdkVersion} (Liquid Glass)...",
        )

        services.processExecutor.exec(
            command = listOf("/usr/bin/codesign", "--remove-signature", patchedBin.absolutePath),
            workingDir = null,
            environment = emptyMap(),
        )
        val vtoolResult =
            services.processExecutor.exec(
                command =
                    listOf(
                        "/usr/bin/vtool",
                        "-set-build-version",
                        "macos",
                        request.minimumSystemVersion,
                        request.sdkVersion,
                        "-tool",
                        "ld",
                        "0.0",
                        "-replace",
                        "-output",
                        patchedBin.absolutePath,
                        patchedBin.absolutePath,
                    ),
                workingDir = null,
                environment = emptyMap(),
            )
        if (!vtoolResult.succeeded) {
            services.logger.warn(
                "vtool exited with code ${vtoolResult.exitCode} — Liquid Glass patch may have failed",
            )
            return outHome
        }
        services.processExecutor.exec(
            command = listOf("/usr/bin/codesign", "-s", "-", "-f", patchedBin.absolutePath),
            workingDir = null,
            environment = emptyMap(),
        )

        services.logger.lifecycle("Patched binary cached at ${patchedBin.absolutePath}")
        return outHome
    }

    internal fun parseFeatureVersion(raw: String): Int {
        val cleaned = raw.trim().removePrefix("1.")
        val major = cleaned.takeWhile { it.isDigit() }
        return major.toIntOrNull() ?: 0
    }

    private fun resolveTrustedCertificates(
        configuredPaths: List<String>,
        projectDir: File?,
        extraFiles: List<File>,
    ): List<File> {
        val resolved =
            configuredPaths.map { certPath ->
                val certFile = if (projectDir != null) resolvePath(projectDir, certPath) else File(certPath)
                check(certFile.isFile) { "Trusted certificate file not found: ${certFile.absolutePath}" }
                certFile
            }
        return resolved + extraFiles
    }

    private fun readReleaseProperties(javaHome: File): Map<String, String> {
        val releaseFile = javaHome.resolve("release")
        if (!releaseFile.isFile) return emptyMap()
        return releaseFile
            .readLines()
            .mapNotNull { line ->
                val idx = line.indexOf('=')
                if (idx <= 0) {
                    null
                } else {
                    line.substring(0, idx).trim() to line.substring(idx + 1).trim().trim('"')
                }
            }.toMap()
    }

    private fun extractJavaProperty(
        settingsOutput: String,
        key: String,
    ): String? {
        val prefix = "$key ="
        return settingsOutput
            .lineSequence()
            .map { it.trim() }
            .firstOrNull { it.startsWith(prefix) }
            ?.substringAfter(prefix)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
    }
}
