package dev.nucleusframework.desktop.application.internal

import dev.nucleusframework.desktop.application.dsl.JvmApplicationDistributions
import dev.nucleusframework.packaging.AppXConfig
import dev.nucleusframework.packaging.DebugConfig
import dev.nucleusframework.packaging.DistributionsConfig
import dev.nucleusframework.packaging.LinuxConfig
import dev.nucleusframework.packaging.MacOSConfig
import dev.nucleusframework.packaging.OptimizationConfig
import dev.nucleusframework.packaging.PackagingConfig
import dev.nucleusframework.packaging.WindowsConfig
import dev.nucleusframework.packaging.WindowsWidgetDefinitionConfig
import dev.nucleusframework.packaging.WindowsWidgetsConfig

/**
 * Single adapter converting the Gradle `nucleus { application { ... } }` extension data
 * ([JvmApplicationData]) into the build-system-agnostic [PackagingConfig] model.
 *
 * Intentionally avoids realizing lazy toolchain providers (such as
 * [JvmApplicationData.javaHomeOverride]) so calling this inside a Gradle `Provider` never triggers
 * eager JDK downloads during configuration.
 */
internal fun JvmApplicationData.toPackagingConfig(): PackagingConfig =
    PackagingConfig(
        mainClass = mainClass,
        javaHome = if (hasCustomJavaHome) javaHome else null,
        args = args.toList(),
        jvmArgs = jvmArgs.toList(),
        garbageCollector = garbageCollector,
        nucleusOptimization = nucleusOptimization,
        optimization =
            OptimizationConfig(
                serialGc = nucleusOptimizationSettings.serialGc,
                compactHeap = nucleusOptimizationSettings.compactHeap,
                singleJar = nucleusOptimizationSettings.singleJar,
                idleGc = nucleusOptimizationSettings.idleGc,
                lastJdk = nucleusOptimizationSettings.lastJdk,
                partialRedraw = nucleusOptimizationSettings.partialRedraw,
                mallocArenas = nucleusOptimizationSettings.mallocArenas,
            ),
        debug =
            DebugConfig(
                partialRedrawTint = debug.partialRedraw.tint,
                partialRedrawStats = debug.partialRedraw.stats,
                partialRedrawVerify = debug.partialRedraw.verify,
                recompositionOverlay = debug.recomposition.enabled,
                recompositionTop = debug.recomposition.top,
            ),
        nativeDistributions = nativeDistributions.toDistributionsConfig(),
    )

private fun JvmApplicationDistributions.toDistributionsConfig(): DistributionsConfig =
    DistributionsConfig(
        targetFormats = targetFormats.toList(),
        packageName = packageName,
        appName = appName,
        packageVersion = packageVersion,
        description = description,
        copyright = copyright,
        vendor = vendor,
        homepage = homepage,
        licenseFile = licenseFile.orNull?.asFile?.absolutePath,
        artifactName = artifactName,
        compressionLevel = compressionLevel,
        splashImage = splashImage,
        modules = modules.toList(),
        includeAllModules = includeAllModules,
        stripJreFonts = stripJreFonts,
        cleanupNativeLibs = cleanupNativeLibs,
        enableAotCache = enableAotCache,
        macOS = toMacOSConfig(),
        windows = toWindowsConfig(),
        linux = toLinuxConfig(),
    )

private fun JvmApplicationDistributions.toMacOSConfig(): MacOSConfig =
    MacOSConfig(
        packageName = macOS.packageName,
        bundleName = macOS.bundleName,
        bundleID = macOS.bundleID,
        packageVersion = macOS.packageVersion,
        packageBuildVersion = macOS.packageBuildVersion,
        dmgPackageVersion = macOS.dmgPackageVersion,
        dmgPackageBuildVersion = macOS.dmgPackageBuildVersion,
        iconFile = macOS.iconFile.orNull?.asFile?.absolutePath,
    )

private fun JvmApplicationDistributions.toWindowsConfig(): WindowsConfig =
    WindowsConfig(
        packageName = windows.packageName,
        packageVersion = windows.packageVersion,
        msiPackageVersion = windows.msiPackageVersion,
        exePackageVersion = windows.exePackageVersion,
        appx =
            AppXConfig(
                applicationId = windows.appx.applicationId,
                publisher = windows.appx.publisher,
                publisherDisplayName = windows.appx.publisherDisplayName,
                identityName = windows.appx.identityName,
                displayName = windows.appx.displayName,
                addAutoLaunchExtension = windows.appx.addAutoLaunchExtension,
                startupTaskId = windows.appx.startupTaskId,
                setBuildNumber = windows.appx.setBuildNumber,
            ),
        widgets =
            WindowsWidgetsConfig(
                definitions =
                    windows.widgets.definitions.map { widget ->
                        WindowsWidgetDefinitionConfig(
                            id = widget.id,
                            displayName = widget.displayName ?: widget.id,
                            description = widget.description ?: widget.displayName ?: widget.id,
                            sizes = widget.sizes.map { it.name.lowercase() },
                        )
                    },
            ),
    )

private fun JvmApplicationDistributions.toLinuxConfig(): LinuxConfig =
    LinuxConfig(
        packageName = linux.packageName,
        packageVersion = linux.packageVersion,
        debPackageVersion = linux.debPackageVersion,
        rpmPackageVersion = linux.rpmPackageVersion,
        startupWMClass = linux.startupWMClass,
    )
