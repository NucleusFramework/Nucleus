package dev.nucleusframework.packaging

import dev.nucleusframework.desktop.application.dsl.GraalvmDistribution
import dev.nucleusframework.desktop.application.internal.GraalvmToolchainProvisioner
import dev.nucleusframework.desktop.application.internal.GraalvmToolchainRequest
import dev.nucleusframework.desktop.application.internal.NODE_HOME_ENV
import dev.nucleusframework.desktop.application.internal.NodeToolchainProvisioner
import dev.nucleusframework.desktop.application.internal.NodeToolchainRequest
import dev.nucleusframework.desktop.application.internal.NucleusJdkToolchainProvisioner
import dev.nucleusframework.desktop.application.internal.NucleusJdkToolchainRequest
import dev.nucleusframework.desktop.application.internal.ToolchainDownloads
import dev.nucleusframework.desktop.application.internal.electronbuilder.ElectronBuilderToolManager
import dev.nucleusframework.desktop.application.internal.files.resolvePath
import dev.nucleusframework.desktop.application.internal.graalvmVersionOf
import dev.nucleusframework.desktop.application.internal.isOracleGraalvmInstallation
import dev.nucleusframework.internal.utils.OS
import dev.nucleusframework.internal.utils.findExecutableInPath
import dev.nucleusframework.internal.utils.jvmToolPath
import java.io.File

/**
 * Inputs for [NucleusToolchains.resolveJdk], resolving an explicit JDK, auto-provisioning the
 * pinned OpenJDK 27 toolchain, or probing `JAVA_HOME`, `java.home`, and `PATH`.
 */
@ExperimentalNucleusPackagingApi
public data class JdkResolveRequest(
    /** Explicit JDK home directory; validated to contain `bin/java` when provided. */
    val configuredJavaHome: File? = null,
    /**
     * When `true` and [configuredJavaHome] is `null`, provisions the pinned OpenJDK 27 (or
     * BellSoft Liberica fallback) into [installBaseDir], honoring `NUCLEUS_JDK_HOME`.
     */
    val autoDownloadLatest: Boolean = false,
    /** Cache directory for auto-downloaded JDK installations. */
    val installBaseDir: File = NucleusToolchains.defaultCacheRoot().resolve("jdk"),
    /** Host operating system used when provisioning a JDK archive. */
    val targetOs: TargetOs = TargetOs.current(),
    /** Host CPU architecture used when provisioning a JDK archive. */
    val targetArch: TargetArch = TargetArch.current(),
)

/**
 * Inputs for [NucleusToolchains.resolveGraalvm], resolving an explicit GraalVM home, scanning
 * local caches / `GRAALVM_HOME`, or auto-provisioning GraalVM CE / Oracle GraalVM / Liberica NIK.
 */
@ExperimentalNucleusPackagingApi
public data class GraalvmResolveRequest(
    /** GraalVM toolchain settings (`distribution`, `channel`, `version`, `home`, `autoDownload`, `installDir`). */
    val config: GraalvmToolchainConfig = GraalvmToolchainConfig(),
    /**
     * Cache directory for auto-downloaded GraalVM toolchains. Defaults to [GraalvmToolchainConfig.installDir]
     * when non-blank, otherwise `<defaultCacheRoot>/graalvm`.
     */
    val installBaseDir: File =
        config.installDir?.takeIf { it.isNotBlank() }?.let(::File)
            ?: NucleusToolchains.defaultCacheRoot().resolve("graalvm"),
    /**
     * Optional extra directories scanned for a matching cached GraalVM installation before
     * downloading (for example, `NucleusToolchains.gradleCacheRoot().resolve("graalvm")`).
     */
    val additionalSearchRoots: List<File> = emptyList(),
    /** Falls back to BellSoft Liberica NIK on macOS x64 where GraalVM 25+ dropped Intel builds. */
    val macosIntelFallback: Boolean = true,
    /** Host operating system used when provisioning a GraalVM archive. */
    val targetOs: TargetOs = TargetOs.current(),
    /** Host CPU architecture used when provisioning a GraalVM archive. */
    val targetArch: TargetArch = TargetArch.current(),
)

/** Resolved Node.js home directory and `node` / `npm` executables returned by [NucleusToolchains.resolveNode]. */
@ExperimentalNucleusPackagingApi
public data class NodeToolchainInfo(
    /** Root directory of the Node.js installation. */
    val home: File,
    /** Path to the `node` (or `node.exe`) executable. */
    val node: File,
    /** Path to the `npm` (or `npm.cmd`) executable. */
    val npm: File,
)

/**
 * Inputs for [NucleusToolchains.resolveNode], resolving a custom Node.js installation,
 * `NUCLEUS_NODE_HOME`, system `PATH`, or an auto-provisioned Node.js runtime.
 */
@ExperimentalNucleusPackagingApi
public data class NodeResolveRequest(
    /** Node.js settings (`version`, `autoDownload`, `installDir`, `customPath`). */
    val config: NodeJsConfig = NodeJsConfig(),
    /**
     * Cache directory for auto-downloaded Node.js runtimes. Defaults to [NodeJsConfig.installDir]
     * when non-blank, otherwise `<defaultCacheRoot>/nodejs`.
     */
    val installBaseDir: File =
        config.installDir?.takeIf { it.isNotBlank() }?.let(::File)
            ?: NucleusToolchains.defaultCacheRoot().resolve("nodejs"),
    /**
     * When `true`, probes system `PATH` for Node.js 18+ before attempting an auto-download.
     * When `false`, provisions the configured Node.js version first when [NodeJsConfig.autoDownload] is `true`.
     */
    val preferSystemPath: Boolean = true,
    /**
     * When `true` and auto-download fails (e.g., offline environment), falls back to a compatible
     * Node.js 18+ installation on `PATH` before failing.
     */
    val fallbackToSystemPathOnDownloadError: Boolean = true,
    /** Host operating system used when provisioning a Node.js archive. */
    val targetOs: TargetOs = TargetOs.current(),
    /** Host CPU architecture used when provisioning a Node.js archive. */
    val targetArch: TargetArch = TargetArch.current(),
)

/**
 * Inputs for [NucleusToolchains.resolveProguard], resolving a ProGuard runtime classpath without
 * requiring Gradle dependency resolution.
 */
@ExperimentalNucleusPackagingApi
public data class ProguardResolveRequest(
    /** ProGuard settings (`version` and optional explicit `proguardJar`). */
    val config: ProguardConfig = ProguardConfig(),
    /** Optional project directory used to resolve a relative [ProguardConfig.proguardJar] path. */
    val projectDir: File? = null,
    /** Cache directory storing downloaded ProGuard JARs. */
    val cacheDir: File = NucleusToolchains.defaultCacheRoot().resolve("proguard/${config.version}"),
    /** Optional local Maven repository checked before downloading from [mavenRepoBaseUrl]. */
    val localMavenRepoDir: File? = File(System.getProperty("user.home"), ".m2/repository"),
    /** Base URL of the Maven repository used to download ProGuard artifacts. */
    val mavenRepoBaseUrl: String = "https://repo1.maven.org/maven2",
)

/**
 * Inputs for [NucleusToolchains.resolveOracleMetadataRepo], resolving a local or downloaded
 * Oracle GraalVM Reachability Metadata Repository archive (L2).
 */
@ExperimentalNucleusPackagingApi
public data class OracleMetadataRepoRequest(
    /** Metadata repository settings (`enabled`, `version`, `localZip`). */
    val config: GraalvmMetadataRepoConfig = GraalvmMetadataRepoConfig(),
    /** Optional project directory used to resolve a relative [GraalvmMetadataRepoConfig.localZip] path. */
    val projectDir: File? = null,
    /** Cache directory storing the downloaded metadata repository zip. */
    val cacheDir: File =
        NucleusToolchains.defaultCacheRoot().resolve("graalvm-metadata-repo/${config.version}"),
)

/**
 * Optional toolchain resolution and auto-provisioning helpers shared by the Gradle plugin, the
 * Nucleus CLI, and external build-tool adapters.
 *
 * All [NucleusPackaging] steps accept toolchain paths as plain inputs, so callers that manage
 * their own JDK, GraalVM, Node.js, or ProGuard installations never need to call this object.
 */
@ExperimentalNucleusPackagingApi
public object NucleusToolchains {
    /** Primary writable Nucleus cache root (`$NUCLEUS_HOME` or `~/.nucleus`). */
    public fun defaultCacheRoot(): File {
        val env = System.getenv("NUCLEUS_HOME")?.takeIf { it.isNotBlank() }
        return if (env != null) File(env) else File(System.getProperty("user.home"), ".nucleus")
    }

    /** Gradle plugin Nucleus cache root (`${GRADLE_USER_HOME:-~/.gradle}/nucleus`) for read-through reuse. */
    public fun gradleCacheRoot(): File {
        val gradleHome = System.getenv("GRADLE_USER_HOME")?.takeIf { it.isNotBlank() }
        val base = if (gradleHome != null) File(gradleHome) else File(System.getProperty("user.home"), ".gradle")
        return base.resolve("nucleus")
    }

    /** Returns the pinned `electron-builder` installation cache directory under [cacheRoot]. */
    public fun defaultElectronBuilderCacheDir(cacheRoot: File = defaultCacheRoot()): File =
        cacheRoot.resolve("electron-builder/${ElectronBuilderToolManager.ELECTRON_BUILDER_VERSION}")

    /** Resolves or auto-provisions the packaging JDK home directory described by [request]. */
    public fun resolveJdk(
        request: JdkResolveRequest = JdkResolveRequest(),
        services: PackagingServices = PackagingServices(),
    ): File = JdkToolchainResolver.resolve(request, services)

    /** Inspects [home] (or `home/Contents/Home`) and returns [GraalvmToolchainInfo] if `native-image` is present. */
    public fun inspectGraalvm(home: File): GraalvmToolchainInfo? = GraalvmToolchainResolver.inspectOrNull(home)

    /** Resolves or auto-provisions the GraalVM toolchain described by [request]. */
    public fun resolveGraalvm(
        request: GraalvmResolveRequest = GraalvmResolveRequest(),
        services: PackagingServices = PackagingServices(),
    ): GraalvmToolchainInfo = GraalvmToolchainResolver.resolve(request, services)

    /** Resolves or auto-provisions a compatible Node.js 18+ toolchain described by [request]. */
    public fun resolveNode(
        request: NodeResolveRequest = NodeResolveRequest(),
        services: PackagingServices = PackagingServices(),
    ): NodeToolchainInfo = NodeToolchainResolver.resolve(request, services)

    /** Resolves or downloads the ProGuard runtime classpath described by [request]. */
    public fun resolveProguard(
        request: ProguardResolveRequest = ProguardResolveRequest(),
        services: PackagingServices = PackagingServices(),
    ): List<File> = ArtifactToolchainResolver.resolveProguard(request, services)

    /**
     * Resolves or downloads the Oracle GraalVM Reachability Metadata Repository zip (L2).
     * Returns `null` when disabled or when downloading fails offline (logging a warning).
     */
    public fun resolveOracleMetadataRepo(
        request: OracleMetadataRepoRequest = OracleMetadataRepoRequest(),
        services: PackagingServices = PackagingServices(),
    ): File? = ArtifactToolchainResolver.resolveOracleMetadataRepo(request, services)
}

@OptIn(ExperimentalNucleusPackagingApi::class)
private object JdkToolchainResolver {
    fun resolve(
        request: JdkResolveRequest,
        services: PackagingServices,
    ): File {
        request.configuredJavaHome?.let { dir ->
            check(jvmToolPath("java", dir).isFile) {
                "Configured javaHome does not contain bin/java: ${dir.absolutePath}"
            }
            return dir
        }

        if (request.autoDownloadLatest) {
            return NucleusJdkToolchainProvisioner.provision(
                request =
                    NucleusJdkToolchainRequest(
                        os = request.targetOs.toInternalOs(),
                        arch = request.targetArch.toInternalArch(),
                        installBaseDir = request.installBaseDir,
                    ),
                exec = services.processExecutor,
                logger = services.logger,
            )
        }

        return probeLocalJdk()
            ?: error("No JDK found. Set JAVA_HOME or configure application.javaHome.")
    }

    private fun probeLocalJdk(): File? {
        val envHome = System.getenv("JAVA_HOME")?.takeIf { it.isNotBlank() }?.let(::File)
        if (envHome != null && jvmToolPath("java", envHome).isFile) {
            return envHome
        }
        val propHome = System.getProperty("java.home")?.takeIf { it.isNotBlank() }?.let(::File)
        if (propHome != null && jvmToolPath("java", propHome).isFile) {
            return propHome
        }
        // In a GraalVM native binary `java.home` is unset; resolve via `java` on PATH (following symlinks).
        val pathJava = findExecutableInPath("java") ?: return null
        val resolvedHome = pathJava.canonicalFile.parentFile?.parentFile
        return resolvedHome?.takeIf { jvmToolPath("java", it).isFile }
    }
}

@OptIn(ExperimentalNucleusPackagingApi::class)
private object GraalvmToolchainResolver {
    private const val SEARCH_MAX_DEPTH = 4

    fun inspectOrNull(home: File): GraalvmToolchainInfo? {
        val resolved = home.resolve("Contents/Home").takeIf { it.isDirectory } ?: home
        val niBin = GraalvmToolchainProvisioner.nativeImageExecutable(resolved) ?: return null
        return GraalvmToolchainInfo(
            home = resolved,
            nativeImage = niBin,
            isOracle = isOracleGraalvmInstallation(resolved),
            version = graalvmVersionOf(resolved),
        )
    }

    fun resolve(
        request: GraalvmResolveRequest,
        services: PackagingServices,
    ): GraalvmToolchainInfo {
        val config = request.config
        config.home?.takeIf { it.isNotBlank() }?.let { explicit ->
            return inspectOrThrow(File(explicit))
        }

        if (!config.autoDownload) {
            return probeLocalWithoutDownload(request, services.logger)
                ?: error("No GraalVM installation found (set GRAALVM_HOME or enable graalvm.toolchain.autoDownload)")
        }

        if (request.additionalSearchRoots.isNotEmpty() && System.getenv("GRAALVM_HOME").isNullOrBlank()) {
            findCached(config.distribution, request.additionalSearchRoots)?.let { cached ->
                services.logger.debug("Reusing cached GraalVM at ${cached.home.absolutePath}")
                return cached
            }
        }

        val resolvedVersion =
            config.version?.takeIf { it.isNotBlank() }
                ?: config.channel.defaultVersion
        val home =
            GraalvmToolchainProvisioner.provision(
                request =
                    GraalvmToolchainRequest(
                        distribution = config.distribution,
                        version = resolvedVersion,
                        os = request.targetOs.toInternalOs(),
                        arch = request.targetArch.toInternalArch(),
                        macosIntelFallback = request.macosIntelFallback,
                        installBaseDir = request.installBaseDir,
                    ),
                exec = services.processExecutor,
                logger = services.logger,
            )
        return inspectOrThrow(home)
    }

    private fun inspectOrThrow(home: File): GraalvmToolchainInfo =
        inspectOrNull(home)
            ?: error("Invalid GraalVM home (missing bin/native-image): ${home.absolutePath}")

    private fun probeLocalWithoutDownload(
        request: GraalvmResolveRequest,
        logger: NucleusLogger,
    ): GraalvmToolchainInfo? {
        val distribution = request.config.distribution
        val wantsOracle = distribution == GraalvmDistribution.ORACLE
        System.getenv("GRAALVM_HOME")?.takeIf { it.isNotBlank() }?.let { envHome ->
            val inst = inspectOrNull(File(envHome))
            if (inst != null) {
                if (inst.isOracle == wantsOracle) {
                    logger.debug("Using GRAALVM_HOME at ${inst.home.absolutePath}")
                    return inst
                }
                logger.warn(
                    "Ignoring GRAALVM_HOME at ${inst.home.absolutePath}: distribution mismatch " +
                        "(expected ${distribution.label})",
                )
            }
        }
        val roots = listOf(request.installBaseDir) + request.additionalSearchRoots
        return findCached(distribution, roots)
    }

    private fun findCached(
        distribution: GraalvmDistribution,
        roots: List<File>,
    ): GraalvmToolchainInfo? {
        val wantsOracle = distribution == GraalvmDistribution.ORACLE
        for (root in roots) {
            if (!root.isDirectory) continue
            val match =
                root
                    .walkTopDown()
                    .maxDepth(SEARCH_MAX_DEPTH)
                    .mapNotNull { dir -> if (dir.isDirectory) inspectOrNull(dir) else null }
                    .firstOrNull { it.isOracle == wantsOracle }
            if (match != null) return match
        }
        return null
    }
}

@OptIn(ExperimentalNucleusPackagingApi::class)
private object NodeToolchainResolver {
    private const val MIN_NODE_MAJOR = 18

    @Suppress("ReturnCount")
    fun resolve(
        request: NodeResolveRequest,
        services: PackagingServices,
    ): NodeToolchainInfo {
        val config = request.config
        val os = request.targetOs.toInternalOs()

        config.customPath?.takeIf { it.isNotBlank() }?.let { custom ->
            val path = File(custom)
            val pair = if (path.isDirectory) nodePairInDir(path) else nodePairFromBinary(path, os)
            checkNotNull(pair) { "Configured nodeJs.customPath is not a valid Node installation: $custom" }
            validateNodeVersion(pair.node, services)
            return pair
        }

        System.getenv(NODE_HOME_ENV)?.takeIf { it.isNotBlank() }?.let { envHome ->
            nodePairInDir(File(envHome))?.let { pair ->
                validateNodeVersion(pair.node, services)
                return pair
            }
        }

        if (request.preferSystemPath) {
            findValidSystemNode(services)?.let { return it }
        }

        if (config.autoDownload) {
            val provisioned =
                runCatching {
                    NodeToolchainProvisioner.provision(
                        request =
                            NodeToolchainRequest(
                                version = config.version,
                                os = os,
                                arch = request.targetArch.toInternalArch(),
                                installBaseDir = request.installBaseDir,
                            ),
                        exec = services.processExecutor,
                        logger = services.logger,
                    )
                }
            val failure = provisioned.exceptionOrNull()
            if (failure == null) {
                val inst = provisioned.getOrThrow()
                return NodeToolchainInfo(home = inst.home, node = inst.node, npm = inst.npm)
            }
            if (request.fallbackToSystemPathOnDownloadError) {
                services.logger.warn("Could not provision Node.js ($failure) — falling back to system PATH.")
                findValidSystemNode(services)?.let { return it }
            }
            throw failure
        }

        return findValidSystemNode(services)
            ?: error("Node.js $MIN_NODE_MAJOR+ was not found on PATH and nodeJs.autoDownload is false")
    }

    private fun findValidSystemNode(services: PackagingServices): NodeToolchainInfo? {
        val systemNode = findExecutableInPath("node") ?: return null
        val systemNpm = findExecutableInPath("npm") ?: return null
        val version = probeNodeVersion(systemNode, services.processExecutor) ?: return null
        val major = NodeToolchainProvisioner.majorOf(version) ?: return null
        if (major < MIN_NODE_MAJOR) return null
        services.logger.info("Using Node.js: ${systemNode.absolutePath} ($version)")
        val home = systemNode.parentFile?.parentFile ?: systemNode.parentFile ?: systemNode
        return NodeToolchainInfo(home = home, node = systemNode, npm = systemNpm)
    }

    private fun nodePairInDir(dir: File): NodeToolchainInfo? =
        NodeToolchainProvisioner
            .installationAt(dir)
            ?.takeIf { it.node.isFile && it.npm.isFile }
            ?.let { NodeToolchainInfo(home = it.home, node = it.node, npm = it.npm) }

    private fun nodePairFromBinary(
        nodeBin: File,
        os: OS,
    ): NodeToolchainInfo? {
        if (!nodeBin.isFile) return null
        val npmName = if (os == OS.Windows) "npm.cmd" else "npm"
        val npmBin = nodeBin.parentFile?.resolve(npmName)?.takeIf { it.isFile } ?: findExecutableInPath("npm")
        val home = nodeBin.parentFile?.parentFile ?: nodeBin.parentFile ?: nodeBin
        return npmBin?.let { NodeToolchainInfo(home = home, node = nodeBin, npm = it) }
    }

    private fun validateNodeVersion(
        node: File,
        services: PackagingServices,
    ) {
        val version = probeNodeVersion(node, services.processExecutor) ?: return
        val major = NodeToolchainProvisioner.majorOf(version) ?: 0
        check(major >= MIN_NODE_MAJOR) {
            "Node.js $MIN_NODE_MAJOR+ is required, found $version at ${node.absolutePath}"
        }
        services.logger.info("Using Node.js: ${node.absolutePath} ($version)")
    }

    private fun probeNodeVersion(
        node: File,
        executor: ProcessExecutor,
    ): String? {
        val result =
            executor.exec(
                command = listOf(node.absolutePath, "--version"),
                workingDir = null,
                environment = emptyMap(),
            )
        if (result.exitCode != 0) return null
        return result.output.trim().takeIf { it.isNotEmpty() }
    }
}

@OptIn(ExperimentalNucleusPackagingApi::class)
private object ArtifactToolchainResolver {
    private const val PROGUARD_CORE_VERSION = "9.1.7"
    private const val JSON_VERSION = "20231013"
    private val defaultHeaders = mapOf("User-Agent" to "Nucleus-Packaging")

    fun resolveProguard(
        request: ProguardResolveRequest,
        services: PackagingServices,
    ): List<File> {
        request.config.proguardJar?.takeIf { it.isNotBlank() }?.let { explicit ->
            val file = resolveAgainstProject(explicit, request.projectDir)
            check(file.isFile) { "Configured proguardJar not found: ${file.absolutePath}" }
            return listOf(file)
        }

        val artifacts =
            listOf(
                Triple("com/guardsquare", "proguard-base", request.config.version),
                Triple("com/guardsquare", "proguard-core", PROGUARD_CORE_VERSION),
                Triple("org/json", "json", JSON_VERSION),
            )
        val baseUrl = request.mavenRepoBaseUrl.trimEnd('/')
        return artifacts.map { (groupPath, artifact, ver) ->
            val jarName = "$artifact-$ver.jar"
            val cached = request.cacheDir.resolve(jarName)
            val m2 = request.localMavenRepoDir?.resolve("$groupPath/$artifact/$ver/$jarName")
            when {
                cached.isFile -> cached
                m2 != null && m2.isFile -> m2
                else -> {
                    val url = "$baseUrl/$groupPath/$artifact/$ver/$jarName"
                    services.logger.info("Downloading $url")
                    ToolchainDownloads.downloadAtomically(url = url, dest = cached, headers = defaultHeaders)
                }
            }
        }
    }

    fun resolveOracleMetadataRepo(
        request: OracleMetadataRepoRequest,
        services: PackagingServices,
    ): File? {
        val repoCfg = request.config
        if (!repoCfg.enabled) return null
        repoCfg.localZip?.takeIf { it.isNotBlank() }?.let { local ->
            return resolveAgainstProject(local, request.projectDir).takeIf { it.isFile }
        }
        val cached = request.cacheDir.resolve("graalvm-reachability-metadata-${repoCfg.version}.zip")
        if (!cached.isFile) {
            // Same artifact the Gradle plugin resolves
            // (org.graalvm.buildtools:graalvm-reachability-metadata:<version>:repository@zip). Oracle's
            // GitHub releases publish no such zip: that URL answers 404 and silently dropped L2.
            val url =
                "https://repo1.maven.org/maven2/org/graalvm/buildtools/graalvm-reachability-metadata/" +
                    "${repoCfg.version}/graalvm-reachability-metadata-${repoCfg.version}-repository.zip"
            runCatching {
                services.logger.lifecycle("Downloading Oracle GraalVM metadata repository v${repoCfg.version}...")
                ToolchainDownloads.downloadAtomically(url = url, dest = cached, headers = defaultHeaders)
            }.onFailure { err ->
                services.logger.warn(
                    "Could not download Oracle metadata repository (${err.message}); continuing without L2",
                )
                return null
            }
        }
        return cached.takeIf { it.isFile }
    }

    private fun resolveAgainstProject(
        path: String,
        projectDir: File?,
    ): File = if (projectDir != null) resolvePath(projectDir, path) else File(path)
}
