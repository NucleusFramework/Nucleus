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

package dev.nucleusframework.packaging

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
import dev.nucleusframework.desktop.application.internal.MsvcRedistLocator
import dev.nucleusframework.desktop.application.dsl.PublishMode
import dev.nucleusframework.desktop.application.dsl.ReleaseChannel
import dev.nucleusframework.desktop.application.dsl.ReleaseType
import dev.nucleusframework.desktop.application.dsl.TargetFormat
import kotlinx.serialization.Serializable
import kotlinx.serialization.UseSerializers

/**
 * Build-system-agnostic declarative desktop packaging configuration for Nucleus (JVM & GraalVM).
 *
 * Mirrors the Nucleus Gradle plugin DSL without any build-system or input-discovery concerns:
 * resolved file paths are supplied separately via [PackagingInputs].
 */
@ExperimentalNucleusPackagingApi
@Serializable
public data class PackagingConfig(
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

/** Per-knob overrides for [PackagingConfig.nucleusOptimization]. */
@ExperimentalNucleusPackagingApi
@Serializable
public data class OptimizationConfig(
    val serialGc: Boolean? = null,
    val compactHeap: Boolean? = null,
    val singleJar: Boolean? = null,
    val idleGc: Boolean? = null,
    val lastJdk: Boolean? = null,
    val partialRedraw: Boolean? = null,
    val mallocArenas: Boolean? = null,
)

/** Development and runtime debug flags matching `NucleusDebugSettings`. */
@ExperimentalNucleusPackagingApi
@Serializable
public data class DebugConfig(
    val partialRedrawTint: Boolean = false,
    val partialRedrawStats: Boolean = false,
    val partialRedrawVerify: Boolean = false,
    val recompositionOverlay: Boolean = false,
    val recompositionTop: Int = DEFAULT_RECOMPOSITION_TOP,
    val allowNucleusRuntimeLogging: Boolean = false,
    val nucleusLoggingLevel: String = "INFO",
) {
    /** Defaults for [DebugConfig]. */
    public companion object {
        /** Default number of top recomposing composables printed per report. */
        public const val DEFAULT_RECOMPOSITION_TOP: Int = 10
    }
}

/** Extra launcher packaged alongside the primary application binary. */
@ExperimentalNucleusPackagingApi
@Serializable
public data class AdditionalLauncherConfig(
    val name: String,
    val mainClass: String? = null,
    val args: List<String> = emptyList(),
    val jvmArgs: List<String> = emptyList(),
    val iconFile: String? = null,
    val description: String? = null,
    val winConsole: Boolean? = null,
    val appVersion: String? = null,
    val module: String? = null,
    val mainJar: String? = null,
)

/** Release build type configuration (ProGuard). */
@ExperimentalNucleusPackagingApi
@Serializable
public data class BuildTypesConfig(
    val release: ReleaseBuildTypeConfig = ReleaseBuildTypeConfig(),
)

/** Release build type settings. */
@ExperimentalNucleusPackagingApi
@Serializable
public data class ReleaseBuildTypeConfig(
    val proguard: ProguardConfig = ProguardConfig(),
)

/** ProGuard shrinking and obfuscation settings. */
@ExperimentalNucleusPackagingApi
@Serializable
public data class ProguardConfig(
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
@ExperimentalNucleusPackagingApi
@Serializable
public data class AotCacheConfig(
    val enabled: Boolean = false,
    val compatibility: AotCacheCompatibility = AotCacheCompatibility.COMPATIBILITY,
    val safetyTimeoutSeconds: Long = 120,
    val adapterCaching: Boolean = true,
    val extraTrainingJvmArgs: List<String> = emptyList(),
)

/** Sandboxing escape-hatch settings for store distributions (Mac App Store / Flatpak). */
@ExperimentalNucleusPackagingApi
@Serializable
public data class SandboxingConfig(
    val keepNativeLibsInJar: List<String> = emptyList(),
)

/** Node.js toolchain settings for electron-builder. */
@ExperimentalNucleusPackagingApi
@Serializable
public data class NodeJsConfig(
    val autoDownload: Boolean = true,
    val version: String = "22",
    val customPath: String? = null,
    val installDir: String? = null,
)

/** GitHub release publishing configuration. */
@ExperimentalNucleusPackagingApi
@Serializable
public data class GithubPublishConfig(
    val enabled: Boolean = false,
    val owner: String? = null,
    val repo: String? = null,
    val token: String? = null,
    val releaseType: ReleaseType = ReleaseType.Draft,
    val channel: ReleaseChannel = ReleaseChannel.Latest,
)

/** AWS S3 release publishing configuration. */
@ExperimentalNucleusPackagingApi
@Serializable
public data class S3PublishConfig(
    val enabled: Boolean = false,
    val bucket: String? = null,
    val region: String? = null,
    val path: String? = null,
    val acl: String? = null,
    val channel: ReleaseChannel = ReleaseChannel.Latest,
)

/** Generic HTTP auto-update feed publishing configuration. */
@ExperimentalNucleusPackagingApi
@Serializable
public data class GenericPublishConfig(
    val enabled: Boolean = false,
    val url: String? = null,
    val channel: ReleaseChannel = ReleaseChannel.Latest,
    val useMultipleRangeRequest: Boolean = true,
)

/** Auto-update publishing providers configuration. */
@ExperimentalNucleusPackagingApi
@Serializable
public data class PublishConfig(
    val publishMode: PublishMode = PublishMode.Never,
    val github: GithubPublishConfig = GithubPublishConfig(),
    val s3: S3PublishConfig = S3PublishConfig(),
    val generic: GenericPublishConfig = GenericPublishConfig(),
)

/** Unified cross-platform signing convenience block. */
@ExperimentalNucleusPackagingApi
@Serializable
public data class UnifiedSigningConfig(
    val enabled: Boolean = false,
)

/** Full `nativeDistributions` block mirroring `JvmApplicationDistributions`. */
@ExperimentalNucleusPackagingApi
@Serializable
public data class DistributionsConfig(
    val targetFormats: List<TargetFormat> = emptyList(),
    val packageName: String? = null,
    val appName: String? = null,
    val packageVersion: String? = null,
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
    public fun isSandboxed(format: TargetFormat): Boolean =
        when (format) {
            TargetFormat.Pkg -> macOS.pkg.appStore
            TargetFormat.Flatpak -> true
            else -> false
        }

    /** Effective AOT enabled flag (honors both `enableAotCache` and `aotCache.enabled`). */
    public val isAotCacheEnabled: Boolean
        get() = enableAotCache || aotCache.enabled
}

/** GraalVM toolchain download configuration. */
@ExperimentalNucleusPackagingApi
@Serializable
public data class GraalvmToolchainConfig(
    val autoDownload: Boolean = true,
    val distribution: GraalvmDistribution = GraalvmDistribution.COMMUNITY,
    val channel: GraalvmChannel = GraalvmChannel.INNOVATION,
    val version: String? = null,
    val home: String? = null,
    val installDir: String? = null,
    val macosIntelFallback: Boolean = true,
)

/** GraalVM Profile-Guided Optimization settings (Oracle GraalVM). */
@ExperimentalNucleusPackagingApi
@Serializable
public data class GraalvmPgoConfig(
    val enabled: Boolean = true,
    val profile: String? = null,
)

/** Oracle GraalVM Reachability Metadata Repository settings (L2). */
@ExperimentalNucleusPackagingApi
@Serializable
public data class GraalvmMetadataRepoConfig(
    val enabled: Boolean = true,
    val version: String = "1.1.4",
    val localZip: String? = null,
    val excludedModules: Set<String> = emptySet(),
    val moduleToConfigVersion: Map<String, String> = emptyMap(),
)

/** macOS-specific settings for GraalVM native images. */
@ExperimentalNucleusPackagingApi
@Serializable
public data class GraalvmMacOSConfig(
    val cStubsSrc: String? = null,
    val minimumSystemVersion: String = "12.0",
    val macOsSdkVersion: String = "26.0",
)

/** Windows-specific settings for GraalVM native images. */
@ExperimentalNucleusPackagingApi
@Serializable
public data class GraalvmWindowsConfig(
    val bundleCRuntime: Boolean = true,
    /** C runtime DLLs to bundle; an empty list bundles none, like the Gradle DSL. */
    val dlls: List<String> = MsvcRedistLocator.CPP_RUNTIME_DLLS,
    val sourceDir: String? = null,
)

/** Full `graalvm` native-image configuration mirroring `GraalvmSettings`. */
@ExperimentalNucleusPackagingApi
@Serializable
public data class GraalvmConfig(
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
    val nativeImageConfigBaseDir: String? = null,
    val macOS: GraalvmMacOSConfig = GraalvmMacOSConfig(),
    val windows: GraalvmWindowsConfig = GraalvmWindowsConfig(),
)
