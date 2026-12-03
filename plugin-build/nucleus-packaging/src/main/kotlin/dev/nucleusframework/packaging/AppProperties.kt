package dev.nucleusframework.packaging

import dev.nucleusframework.desktop.application.internal.NucleusAppPropertiesSpec
import dev.nucleusframework.desktop.application.internal.NucleusAppPropertiesWriter
import dev.nucleusframework.desktop.application.internal.NucleusOptimization
import dev.nucleusframework.desktop.application.internal.electronbuilder.CoreElectronBuilderPackaging
import dev.nucleusframework.desktop.application.internal.windowsWidgetsClsid
import dev.nucleusframework.internal.utils.OS
import java.io.File

/**
 * Explicit inputs for [NucleusPackaging.resolveAppProperties] and
 * [NucleusPackaging.generateAppProperties].
 */
@ExperimentalNucleusPackagingApi
public data class AppPropertiesRequest(
    /**
     * Fallback application name used when `nativeDistributions.packageName` (and platform
     * overrides / `appName`) are unset (e.g. Gradle `project.name` or the project directory name).
     */
    val fallbackAppName: String,
    /**
     * Optional fallback version used when neither the target OS `packageVersion` nor
     * `nativeDistributions.packageVersion` is set (e.g. Gradle `project.version`).
     * Leave `null` to omit `app.version` when unconfigured (keeps the auto-updater in dev mode).
     */
    val fallbackVersion: String? = null,
    /**
     * Resolved application main class (e.g. from build-tool configuration or JAR manifest).
     * When `null` or blank, falls back to [PackagingConfig.mainClass].
     */
    val mainClass: String? = null,
    /** Target operating system used to resolve platform-specific `app.id` and `app.version`. */
    val targetOs: TargetOs = TargetOs.current(),
    /**
     * When `true`, also packages `nucleus/nucleus-app.properties` into `nucleus-app-metadata.jar`
     * inside the output directory so build tools can append it directly to the runtime classpath.
     */
    val createMetadataJar: Boolean = false,
)

/**
 * Resolved application metadata and runtime optimization flags written to
 * `nucleus/nucleus-app.properties` and read at runtime by `NucleusApp`.
 */
@ExperimentalNucleusPackagingApi
public data class ResolvedAppProperties(
    val appId: String,
    val appVersion: String? = null,
    val appVendor: String? = null,
    val appDescription: String? = null,
    val appName: String? = null,
    val appAumid: String = appId,
    val startupWmClass: String? = null,
    val linuxDesktopEntryId: String? = null,
    val startupTaskId: String? = null,
    val windowsWidgetsClsid: String? = null,
    val idleGc: Boolean = false,
    val partialRedraw: Boolean = false,
    val mallocArenas: Boolean = false,
)

/** Result produced by [NucleusPackaging.generateAppProperties] and [NucleusPackaging.writeAppProperties]. */
@ExperimentalNucleusPackagingApi
public data class AppPropertiesResult(
    /** Root output directory passed to the step. */
    val outputDir: File,
    /** Generated `nucleus/nucleus-app.properties` file inside [outputDir]. */
    val propertiesFile: File,
    /** Generated `nucleus-app-metadata.jar` when `createMetadataJar` was `true`, else `null`. */
    val metadataJar: File?,
    /** Resolved property values written to [propertiesFile]. */
    val properties: ResolvedAppProperties,
)

@OptIn(ExperimentalNucleusPackagingApi::class)
internal object AppPropertiesStep {
    private const val DEFAULT_MSIX_STARTUP_TASK_ID = "SlackStartup"

    fun resolve(
        config: PackagingConfig,
        request: AppPropertiesRequest,
    ): ResolvedAppProperties {
        val dist = config.nativeDistributions
        val opt =
            NucleusOptimization.resolve(
                master = config.nucleusOptimization,
                serialGc = config.optimization.serialGc,
                compactHeap = config.optimization.compactHeap,
                singleJar = config.optimization.singleJar,
                idleGc = config.optimization.idleGc,
                lastJdk = config.optimization.lastJdk,
                partialRedraw = config.optimization.partialRedraw,
                mallocArenas = config.optimization.mallocArenas,
            )

        val appId = resolvePlatformAppId(dist, request.targetOs, request.fallbackAppName)
        val appName =
            dist.appName?.takeIf { it.isNotBlank() }
                ?: dist.packageName?.takeIf { it.isNotBlank() }
                ?: request.fallbackAppName
        val appAumid =
            CoreElectronBuilderPackaging.resolveAppId(
                targetOS = OS.Windows,
                fallbackPackageName = dist.packageName,
            ) ?: appId
        val appVersion = resolveConfiguredVersion(dist, request.targetOs, request.fallbackVersion)
        val effectiveMainClass =
            request.mainClass?.takeIf { it.isNotBlank() }
                ?: config.mainClass?.takeIf { it.isNotBlank() }
        val startupWmClass =
            dist.linux.startupWMClass?.takeIf { it.isNotBlank() }
                ?: effectiveMainClass?.replace('.', '-')
        val linuxDesktopEntryId =
            dist.linux.desktopEntryName?.takeIf { it.isNotBlank() }
                ?: dist.linux.packageName?.takeIf { it.isNotBlank() }
                ?: dist.packageName?.takeIf { it.isNotBlank() }
        val startupTaskId =
            if (dist.windows.appx.addAutoLaunchExtension) {
                dist.windows.appx.startupTaskId?.takeIf { it.isNotBlank() } ?: DEFAULT_MSIX_STARTUP_TASK_ID
            } else {
                null
            }
        val widgetsClsid = resolveWindowsWidgetsClsid(dist)

        return ResolvedAppProperties(
            appId = appId,
            appVersion = appVersion,
            appVendor = dist.vendor?.takeIf { it.isNotBlank() },
            appDescription = dist.description?.takeIf { it.isNotBlank() },
            appName = appName,
            appAumid = appAumid,
            startupWmClass = startupWmClass,
            linuxDesktopEntryId = linuxDesktopEntryId,
            startupTaskId = startupTaskId,
            windowsWidgetsClsid = widgetsClsid,
            idleGc = opt.idleGc,
            partialRedraw = opt.partialRedraw,
            mallocArenas = opt.mallocArenas,
        )
    }

    fun write(
        properties: ResolvedAppProperties,
        outputDir: File,
        createMetadataJar: Boolean,
        services: PackagingServices,
    ): AppPropertiesResult {
        val spec =
            NucleusAppPropertiesSpec(
                appId = properties.appId,
                appVersion = properties.appVersion,
                appVendor = properties.appVendor,
                appDescription = properties.appDescription,
                appName = properties.appName,
                appAumid = properties.appAumid,
                startupWmClass = properties.startupWmClass,
                linuxDesktopEntryId = properties.linuxDesktopEntryId,
                startupTaskId = properties.startupTaskId,
                windowsWidgetsClsid = properties.windowsWidgetsClsid,
                idleGc = properties.idleGc,
                partialRedraw = properties.partialRedraw,
                mallocArenas = properties.mallocArenas,
            )

        val propertiesFile: File
        val metadataJar: File?
        if (createMetadataJar) {
            metadataJar = NucleusAppPropertiesWriter.writeToDirAndJar(spec, outputDir)
            propertiesFile = outputDir.resolve(NucleusAppPropertiesWriter.RESOURCE_ENTRY)
            services.logger.debug("Generated ${propertiesFile.absolutePath} and ${metadataJar.absolutePath}")
        } else {
            propertiesFile = NucleusAppPropertiesWriter.writeToDir(spec, outputDir)
            metadataJar = null
            services.logger.debug("Generated ${propertiesFile.absolutePath}")
        }
        return AppPropertiesResult(
            outputDir = outputDir,
            propertiesFile = propertiesFile,
            metadataJar = metadataJar,
            properties = properties,
        )
    }

    private fun resolvePlatformAppId(
        dist: DistributionsConfig,
        targetOs: TargetOs,
        fallbackAppName: String,
    ): String =
        when (targetOs) {
            TargetOs.MacOS ->
                dist.macOS.bundleID?.takeIf { it.isNotBlank() }
                    ?: dist.macOS.packageName?.takeIf { it.isNotBlank() }
                    ?: dist.packageName?.takeIf { it.isNotBlank() }
                    ?: fallbackAppName
            TargetOs.Linux ->
                dist.linux.packageName?.takeIf { it.isNotBlank() }
                    ?: dist.packageName?.takeIf { it.isNotBlank() }
                    ?: fallbackAppName
            TargetOs.Windows ->
                dist.windows.packageName?.takeIf { it.isNotBlank() }
                    ?: dist.packageName?.takeIf { it.isNotBlank() }
                    ?: fallbackAppName
        }

    private fun resolveConfiguredVersion(
        dist: DistributionsConfig,
        targetOs: TargetOs,
        fallbackVersion: String?,
    ): String? {
        val osVersion =
            when (targetOs) {
                TargetOs.Linux -> dist.linux.packageVersion
                TargetOs.MacOS -> dist.macOS.packageVersion
                TargetOs.Windows -> dist.windows.packageVersion
            }?.takeIf { it.isNotBlank() }
        return osVersion
            ?: dist.packageVersion?.takeIf { it.isNotBlank() }
            ?: fallbackVersion?.takeIf { it.isNotBlank() }
    }

    private fun resolveWindowsWidgetsClsid(dist: DistributionsConfig): String? {
        val widgets = dist.windows.widgets
        return when {
            !widgets.clsid.isNullOrBlank() && (widgets.enabled || widgets.definitions.isNotEmpty()) ->
                widgets.clsid
            widgets.definitions.isNotEmpty() || widgets.enabled -> {
                val identity =
                    dist.windows.appx.identityName?.takeIf { it.isNotBlank() }
                        ?: dist.packageName?.takeIf { it.isNotBlank() }
                        ?: dist.appName?.takeIf { it.isNotBlank() }
                        ?: "app"
                windowsWidgetsClsid(identity).toString()
            }
            else -> null
        }
    }
}
