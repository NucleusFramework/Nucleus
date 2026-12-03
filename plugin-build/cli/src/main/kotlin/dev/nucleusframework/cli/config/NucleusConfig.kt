@file:UseSerializers(
    TargetFormatSerializer::class,
    GarbageCollectorSerializer::class,
    CompressionLevelSerializer::class,
    ReleaseChannelSerializer::class,
    ReleaseTypeSerializer::class,
    PublishModeSerializer::class,
    AotCacheCompatibilitySerializer::class,
    GraalvmDistributionSerializer::class,
    GraalvmChannelSerializer::class,
    NativeImageMarchSerializer::class,
    NativeImageOptimizationSerializer::class,
    NativeImageGarbageCollectorSerializer::class,
    ExactReachabilityKindSerializer::class,
)

package dev.nucleusframework.cli.config

import dev.nucleusframework.desktop.application.dsl.AotCacheCompatibility
import dev.nucleusframework.desktop.application.dsl.CompressionLevel
import dev.nucleusframework.desktop.application.dsl.DEFAULT_RUNTIME_MODULES
import dev.nucleusframework.desktop.application.dsl.ExactReachabilityMetadata
import dev.nucleusframework.desktop.application.dsl.GarbageCollector
import dev.nucleusframework.desktop.application.dsl.GraalvmChannel
import dev.nucleusframework.desktop.application.dsl.GraalvmDistribution
import dev.nucleusframework.desktop.application.dsl.NativeImageGarbageCollector
import dev.nucleusframework.desktop.application.dsl.NativeImageMarch
import dev.nucleusframework.desktop.application.dsl.NativeImageOptimization
import dev.nucleusframework.desktop.application.dsl.PublishMode
import dev.nucleusframework.desktop.application.dsl.ReleaseChannel
import dev.nucleusframework.desktop.application.dsl.ReleaseType
import dev.nucleusframework.desktop.application.dsl.TargetFormat
import kotlinx.serialization.Serializable
import kotlinx.serialization.UseSerializers

/**
 * Root declarative configuration for the Nucleus CLI (`nucleus.toml`, `nucleus.yaml`, or
 * `nucleus.json`), mirroring 100% of the Nucleus Gradle plugin DSL plus build-system-agnostic
 * input discovery under [build].
 */
@Serializable
data class NucleusConfig(
    val build: BuildInputConfig = BuildInputConfig(),
    val application: ApplicationConfig = ApplicationConfig(),
)

/**
 * Build-system-agnostic inputs telling the CLI where the compiled JVM artifacts live (from Amper,
 * Maven, Bazel, Mill, sbt, `kotlinc`, or any custom script).
 */
@Serializable
data class BuildInputConfig(
    /** Optional shell command executed before packaging (skipped with `--skip-build`). */
    val command: String? = null,
    /** Working directory for [command] (defaults to config directory). */
    val workingDir: String? = null,
    /** Application entry point FQN; auto-detected from `Main-Class` manifest attribute when unset. */
    val mainClass: String? = null,
    /** Explicit primary application JAR path. */
    val mainJar: String? = null,
    /** Directory containing runtime dependency JARs (and optionally the main JAR). */
    val classpathDir: String? = null,
    /** Path to a classpath file (entries separated by newlines, `:`, or `;`). */
    val classpathFile: String? = null,
    /** Explicit list of JAR paths or directories forming the runtime classpath. */
    val classpath: List<String> = emptyList(),
    /** Pre-built fat/uber/deploy JAR (Bazel `*_deploy.jar`, Mill assembly, Maven shade). */
    val uberJar: String? = null,
    /** Root directory of platform-layered application resources (`common/`, `linux/`, `macos/`, `windows/`). */
    val appResourcesDir: String? = null,
    /** Project resource directories auto-registered for GraalVM native-image inclusion. */
    val projectResourceDirs: List<String> = emptyList(),
    /** Project compiled class directories scanned for GraalVM orphan/reflective class detection. */
    val projectClassDirs: List<String> = emptyList(),
    /** Output directory for all generated packaging artifacts. */
    val outputDir: String = "build/nucleus",
)

/** Application runtime, optimization, ProGuard, distribution, and GraalVM configuration. */
@Serializable
data class ApplicationConfig(
    val mainClass: String? = null,
    val javaHome: String? = null,
    val args: List<String> = emptyList(),
    val jvmArgs: List<String> = emptyList(),
    val garbageCollector: GarbageCollector? = null,
    val nucleusOptimization: Boolean = false,
    val optimization: OptimizationConfig = OptimizationConfig(),
    val debug: DebugConfig = DebugConfig(),
    val additionalLaunchers: List<AdditionalLauncherConfig> = emptyList(),
    val buildTypes: BuildTypesConfig = BuildTypesConfig(),
    val nativeDistributions: DistributionsConfig = DistributionsConfig(),
    val graalvm: GraalvmConfig = GraalvmConfig(),
)

/** Per-knob overrides for `application.nucleusOptimization`. */
@Serializable
data class OptimizationConfig(
    val serialGc: Boolean? = null,
    val compactHeap: Boolean? = null,
    val singleJar: Boolean? = null,
    val idleGc: Boolean? = null,
    val lastJdk: Boolean? = null,
    val partialRedraw: Boolean? = null,
    val mallocArenas: Boolean? = null,
)

/** Development/runtime debug flags matching `NucleusDebugSettings`. */
@Serializable
data class DebugConfig(
    val partialRedrawTint: Boolean = false,
    val recompositionOverlay: Boolean = false,
    val allowNucleusRuntimeLogging: Boolean = false,
    val nucleusLoggingLevel: String = "INFO",
)

/** Extra launcher packaged alongside the primary application binary. */
@Serializable
data class AdditionalLauncherConfig(
    val name: String,
    val mainClass: String,
    val args: List<String> = emptyList(),
    val jvmArgs: List<String> = emptyList(),
    val iconFile: String? = null,
    val description: String? = null,
    val winConsole: Boolean? = null,
)

/** Release build type configuration (ProGuard). */
@Serializable
data class BuildTypesConfig(
    val release: ReleaseBuildTypeConfig = ReleaseBuildTypeConfig(),
)

/** Release build type settings. */
@Serializable
data class ReleaseBuildTypeConfig(
    val proguard: ProguardConfig = ProguardConfig(),
)

/** ProGuard shrinking/obfuscation settings. */
@Serializable
data class ProguardConfig(
    val isEnabled: Boolean = false,
    val version: String = "7.6.1",
    val proguardJar: String? = null,
    val obfuscate: Boolean = false,
    val optimize: Boolean = true,
    val joinOutputJars: Boolean = false,
    val configurationFiles: List<String> = emptyList(),
    val consumerRules: Boolean = false,
    val consumerRulesExclusions: List<String> = emptyList(),
    val maxHeapSize: String? = null,
)

/** JDK 25+ Project Leyden AOT cache settings. */
@Serializable
data class AotCacheConfig(
    val enabled: Boolean = false,
    val compatibility: AotCacheCompatibility = AotCacheCompatibility.COMPATIBILITY,
    val safetyTimeoutSeconds: Long = 120,
    val adapterCaching: Boolean = true,
    val extraTrainingJvmArgs: List<String> = emptyList(),
)

/** Sandboxing escape-hatch settings for store distributions (Mac App Store / Flatpak). */
@Serializable
data class SandboxingConfig(
    val keepNativeLibsInJar: List<String> = emptyList(),
)

/** Node.js toolchain settings for electron-builder. */
@Serializable
data class NodeJsConfig(
    val autoDownload: Boolean = true,
    val version: String = "22",
    val customPath: String? = null,
    val installDir: String? = null,
)

/** GitHub release publishing configuration. */
@Serializable
data class GithubPublishConfig(
    val enabled: Boolean = false,
    val owner: String? = null,
    val repo: String? = null,
    val token: String? = null,
    val releaseType: ReleaseType = ReleaseType.Draft,
    val channel: ReleaseChannel = ReleaseChannel.Latest,
)

/** AWS S3 release publishing configuration. */
@Serializable
data class S3PublishConfig(
    val enabled: Boolean = false,
    val bucket: String? = null,
    val region: String? = null,
    val path: String? = null,
    val acl: String? = null,
    val channel: ReleaseChannel = ReleaseChannel.Latest,
)

/** Generic HTTP auto-update feed publishing configuration. */
@Serializable
data class GenericPublishConfig(
    val enabled: Boolean = false,
    val url: String? = null,
    val channel: ReleaseChannel = ReleaseChannel.Latest,
)

/** Auto-update publishing providers configuration. */
@Serializable
data class PublishConfig(
    val publishMode: PublishMode = PublishMode.Never,
    val github: GithubPublishConfig = GithubPublishConfig(),
    val s3: S3PublishConfig = S3PublishConfig(),
    val generic: GenericPublishConfig = GenericPublishConfig(),
)

/** Unified cross-platform signing convenience block. */
@Serializable
data class UnifiedSigningConfig(
    val enabled: Boolean = false,
)

/** Full `nativeDistributions` block mirroring `JvmApplicationDistributions`. */
@Serializable
data class DistributionsConfig(
    val targetFormats: List<TargetFormat> = emptyList(),
    val packageName: String? = null,
    val appName: String? = null,
    val packageVersion: String = "1.0.0",
    val description: String? = null,
    val copyright: String? = null,
    val vendor: String? = null,
    val homepage: String? = null,
    val licenseFile: String? = null,
    val artifactName: String? = null,
    val compressionLevel: CompressionLevel? = null,
    val splashImage: String? = null,
    val modules: List<String> = DEFAULT_RUNTIME_MODULES,
    val includeAllModules: Boolean = false,
    val stripJreFonts: Boolean = true,
    val cleanupNativeLibs: Boolean = false,
    val enableAotCache: Boolean = false,
    val aotCache: AotCacheConfig = AotCacheConfig(),
    val sandboxing: SandboxingConfig = SandboxingConfig(),
    val appLinks: List<String> = emptyList(),
    val urlProtocols: List<UrlProtocolConfig> = emptyList(),
    val fileAssociations: List<FileAssociationConfig> = emptyList(),
    val trustedCertificates: List<String> = emptyList(),
    val nodeJs: NodeJsConfig = NodeJsConfig(),
    val publish: PublishConfig = PublishConfig(),
    val signing: UnifiedSigningConfig = UnifiedSigningConfig(),
    val macOS: MacOSConfig = MacOSConfig(),
    val windows: WindowsConfig = WindowsConfig(),
    val linux: LinuxConfig = LinuxConfig(),
) {
    /** True when [format] requires the sandboxed store pipeline (Flatpak or App Store PKG). */
    fun isSandboxed(format: TargetFormat): Boolean =
        when (format) {
            TargetFormat.Pkg -> macOS.pkg.appStore
            TargetFormat.Flatpak -> true
            else -> false
        }

    /** Effective AOT enabled flag (honors both `enableAotCache` and `aotCache.enabled`). */
    val isAotCacheEnabled: Boolean
        get() = enableAotCache || aotCache.enabled
}

/** GraalVM toolchain download configuration. */
@Serializable
data class GraalvmToolchainConfig(
    val autoDownload: Boolean = true,
    val distribution: GraalvmDistribution = GraalvmDistribution.COMMUNITY,
    val channel: GraalvmChannel = GraalvmChannel.INNOVATION,
    val version: String? = null,
    val home: String? = null,
    val installDir: String? = null,
)

/** GraalVM Profile-Guided Optimization settings (Oracle GraalVM). */
@Serializable
data class GraalvmPgoConfig(
    val enabled: Boolean = true,
    val profile: String? = null,
)

/** Oracle GraalVM Reachability Metadata Repository settings (L2). */
@Serializable
data class GraalvmMetadataRepoConfig(
    val enabled: Boolean = true,
    val version: String = "1.1.4",
    val localZip: String? = null,
)

/** Full `graalvm` native-image configuration mirroring `GraalvmSettings`. */
@Serializable
data class GraalvmConfig(
    val isEnabled: Boolean = false,
    val headless: Boolean = false,
    val javaLanguageVersion: Int = 25,
    val imageName: String? = null,
    val march: NativeImageMarch? = null,
    val optimization: NativeImageOptimization? = null,
    val allCharsets: Boolean = false,
    val mlProfileInference: Boolean = true,
    val autoIncludeResources: Boolean = true,
    val advancedObfuscation: Boolean = false,
    val maxHeapSize: String? = null,
    val maxHeapSizePercent: Int = 25,
    val garbageCollector: NativeImageGarbageCollector? = null,
    val exactReachabilityMetadata: ExactReachabilityMetadata.Kind = ExactReachabilityMetadata.Kind.APP_PACKAGES,
    val exactReachabilityPackages: List<String> = emptyList(),
    val detectOrphanProjectClasses: Boolean = true,
    val reflectionForProjectClasses: Boolean = false,
    val buildArgs: List<String> = emptyList(),
    val jvmArgs: List<String> = emptyList(),
    val toolchain: GraalvmToolchainConfig = GraalvmToolchainConfig(),
    val pgo: GraalvmPgoConfig = GraalvmPgoConfig(),
    val metadataRepository: GraalvmMetadataRepoConfig = GraalvmMetadataRepoConfig(),
    val cRuntimeDlls: List<String> = emptyList(),
    val metadataDir: String? = null,
)
