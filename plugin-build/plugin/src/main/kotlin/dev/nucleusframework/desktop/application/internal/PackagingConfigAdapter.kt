package dev.nucleusframework.desktop.application.internal

import dev.nucleusframework.desktop.application.dsl.FileAssociation
import dev.nucleusframework.desktop.application.dsl.GraalvmSettings
import dev.nucleusframework.desktop.application.dsl.JvmApplicationDistributions
import dev.nucleusframework.desktop.application.dsl.LinuxPlatformSettings
import dev.nucleusframework.packaging.AdditionalLauncherConfig
import dev.nucleusframework.packaging.AotCacheConfig
import dev.nucleusframework.packaging.AppImageConfig
import dev.nucleusframework.packaging.BuildTypesConfig
import dev.nucleusframework.packaging.DebugConfig
import dev.nucleusframework.packaging.DistributionsConfig
import dev.nucleusframework.packaging.FileAssociationConfig
import dev.nucleusframework.packaging.FlathubConfig
import dev.nucleusframework.packaging.FlathubScreenshotConfig
import dev.nucleusframework.packaging.FlatpakConfig
import dev.nucleusframework.packaging.GenericPublishConfig
import dev.nucleusframework.packaging.GithubPublishConfig
import dev.nucleusframework.packaging.GraalvmConfig
import dev.nucleusframework.packaging.GraalvmMacOSConfig
import dev.nucleusframework.packaging.GraalvmMetadataRepoConfig
import dev.nucleusframework.packaging.GraalvmPgoConfig
import dev.nucleusframework.packaging.GraalvmToolchainConfig
import dev.nucleusframework.packaging.GraalvmWindowsConfig
import dev.nucleusframework.packaging.LinuxConfig
import dev.nucleusframework.packaging.LinuxSigningConfig
import dev.nucleusframework.packaging.NodeJsConfig
import dev.nucleusframework.packaging.OptimizationConfig
import dev.nucleusframework.packaging.PackagingConfig
import dev.nucleusframework.packaging.PolkitActionConfig
import dev.nucleusframework.packaging.ProguardConfig
import dev.nucleusframework.packaging.PublishConfig
import dev.nucleusframework.packaging.ReleaseBuildTypeConfig
import dev.nucleusframework.packaging.S3PublishConfig
import dev.nucleusframework.packaging.SandboxingConfig
import dev.nucleusframework.packaging.SnapConfig
import dev.nucleusframework.packaging.UnifiedSigningConfig
import dev.nucleusframework.packaging.UrlProtocolConfig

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
        additionalLaunchers =
            additionalLaunchers.map { launcher ->
                AdditionalLauncherConfig(
                    name = launcher.name,
                    mainClass = launcher.mainClass,
                    args = launcher.args?.toList().orEmpty(),
                    jvmArgs = launcher.jvmArgs?.toList().orEmpty(),
                    iconFile = launcher.icon.orNull?.asFile?.absolutePath,
                    winConsole = launcher.winConsole,
                    appVersion = launcher.appVersion,
                    module = launcher.module,
                    mainJar = launcher.mainJar,
                )
            },
        buildTypes =
            BuildTypesConfig(
                release =
                    ReleaseBuildTypeConfig(
                        proguard =
                            buildTypes.release.proguard.let { p ->
                                ProguardConfig(
                                    isEnabled = p.isEnabled.getOrElse(false),
                                    version = p.version.getOrElse("7.10.0"),
                                    obfuscate = p.obfuscate.getOrElse(false),
                                    optimize = p.optimize.getOrElse(true),
                                    joinOutputJars = p.joinOutputJars.getOrElse(false),
                                    configurationFiles = p.configurationFiles.files.map { it.absolutePath },
                                    consumerRules = p.consumerRules.getOrElse(false),
                                    consumerRulesExclusions = p.consumerRulesExclusions.getOrElse(emptySet()).toList(),
                                    maxHeapSize = p.maxHeapSize.orNull,
                                )
                            },
                    ),
            ),
        nativeDistributions = nativeDistributions.toDistributionsConfig(),
        graalvm = graalvm.toGraalvmConfig(),
    )

internal fun JvmApplicationDistributions.toDistributionsConfig(): DistributionsConfig =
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
        aotCache =
            AotCacheConfig(
                enabled = aotCache.enabled,
                compatibility = aotCache.compatibility,
                extraTrainingJvmArgs = aotCache.extraTrainingJvmArgs.toList(),
            ),
        sandboxing = SandboxingConfig(keepNativeLibsInJar = sandboxing.keepNativeLibsInJars.toList()),
        appLinks = appLinkHosts.toList(),
        urlProtocols = protocols.map { UrlProtocolConfig(it.name, it.schemes.toList()) },
        trustedCertificates = trustedCertificates.files.map { it.absolutePath },
        nodeJs =
            NodeJsConfig(
                autoDownload = nodejs.autoDownload.getOrElse(true),
                version = nodejs.version.getOrElse("22"),
                installDir = nodejs.installDir.orNull?.asFile?.absolutePath,
            ),
        publish =
            PublishConfig(
                publishMode = publish.publishMode,
                github =
                    GithubPublishConfig(
                        enabled = publish.github.enabled,
                        owner = publish.github.owner,
                        repo = publish.github.repo,
                        token = publish.github.token,
                        releaseType = publish.github.releaseType,
                        channel = publish.github.channel,
                    ),
                s3 =
                    S3PublishConfig(
                        enabled = publish.s3.enabled,
                        bucket = publish.s3.bucket,
                        region = publish.s3.region,
                        path = publish.s3.path,
                        acl = publish.s3.acl,
                    ),
                generic =
                    GenericPublishConfig(
                        enabled = publish.generic.enabled,
                        url = publish.generic.url,
                        channel = publish.generic.channel,
                        useMultipleRangeRequest = publish.generic.useMultipleRangeRequest,
                    ),
            ),
        signing =
            UnifiedSigningConfig(
                enabled =
                    macOS.signing.sign.getOrElse(false) ||
                        windows.signing.enabled ||
                        linux.signing.enabled.getOrElse(false),
            ),
        macOS = toMacOSConfig(),
        windows = windows.toWindowsConfig(protocols.map { UrlProtocolConfig(it.name, it.schemes.toList()) }),
        linux = linux.toLinuxConfig(protocols.map { UrlProtocolConfig(it.name, it.schemes.toList()) }),
    )

private fun LinuxPlatformSettings.toLinuxConfig(urlProtocols: List<UrlProtocolConfig>): LinuxConfig =
    LinuxConfig(
        packageName = packageName,
        packageVersion = packageVersion,
        debPackageVersion = debPackageVersion,
        rpmPackageVersion = rpmPackageVersion,
        pacmanPackageVersion = pacmanPackageVersion,
        appCategory = appCategory,
        debMaintainer = debMaintainer,
        menuGroup = menuGroup,
        appRelease = appRelease,
        rpmLicenseType = rpmLicenseType,
        iconFile = iconFile.orNull?.asFile?.absolutePath,
        shortcut = shortcut,
        startupWMClass = startupWMClass,
        afterInstall = afterInstall.orNull?.asFile?.absolutePath,
        afterRemove = afterRemove.orNull?.asFile?.absolutePath,
        beforeInstall = beforeInstall.orNull?.asFile?.absolutePath,
        beforeRemove = beforeRemove.orNull?.asFile?.absolutePath,
        afterUpgrade = afterUpgrade.orNull?.asFile?.absolutePath,
        beforeUpgrade = beforeUpgrade.orNull?.asFile?.absolutePath,
        depends = debDepends.toList(),
        rpmRequires = rpmRequires.toList(),
        pacmanDepends = pacmanDepends.toList(),
        signing =
            LinuxSigningConfig(
                enabled = signing.enabled.getOrElse(false),
                keyId = signing.keyId.orNull,
                privateKeyFile = signing.keyFile.orNull?.asFile?.absolutePath,
                passphrase = signing.passphrase.orNull,
                debMethod = signing.debMethod,
                silentUpdate = signing.silentUpdate.getOrElse(false),
            ),
        appImage =
            AppImageConfig(
                category = appImage.category?.id,
                synopsis = appImage.synopsis,
                compressionLevel = appImage.compressionLevel,
                genericName = appImage.genericName,
                desktopEntries = appImage.desktopEntries.toMap(),
            ),
        flatpak =
            FlatpakConfig(
                runtime = flatpak.runtime,
                runtimeVersion = flatpak.runtimeVersion,
                sdk = flatpak.sdk,
                branch = flatpak.branch,
                finishArgs = flatpak.finishArgs.toList(),
                license = flatpak.license.orNull?.asFile?.absolutePath,
            ),
        flathub = toFlathubConfig(),
        snap =
            SnapConfig(
                summary = snap.summary,
                grade = snap.grade,
                confinement = snap.confinement,
                compression = snap.compression,
                plugs = snap.plugs.map { it.id },
                name = snap.name,
                base = snap.base,
                autoStart = snap.autoStart,
            ),
        polkitActions =
            polkitActions.actions.map { action ->
                PolkitActionConfig(
                    id = action.id,
                    message = action.message.orEmpty(),
                    description = action.description,
                    allowAny = action.allowAny,
                    allowInactive = action.allowInactive,
                    allowActive = action.allowActive,
                )
            },
        fileAssociations = fileAssociations.toFileAssociationConfigs(),
        urlProtocols = urlProtocols,
    )

private fun LinuxPlatformSettings.toFlathubConfig(): FlathubConfig =
    FlathubConfig(
        enabled = flathub.appId != null,
        appId = flathub.appId,
        summary = flathub.summary,
        description = flathub.description,
        projectLicense = flathub.projectLicense,
        developerId = flathub.developerId,
        developerName = flathub.developerName,
        bugtrackerUrl = flathub.bugtrackerUrl,
        vcsBrowserUrl = flathub.vcsBrowserUrl,
        categories = flathub.categories.toList(),
        keywords = flathub.keywords.toList(),
        brandingLight = flathub.brandingLight,
        brandingDark = flathub.brandingDark,
        screenshots = flathub.screenshots.map { FlathubScreenshotConfig(it.url, it.caption) },
        runtime = flathub.runtime,
        runtimeVersion = flathub.runtimeVersion,
        sdk = flathub.sdk,
        finishArgs = flathub.finishArgs.toList(),
        arches = flathub.arches.sortedBy { it.ordinal },
        archiveUrl = flathub.archiveUrl,
        outputDir = flathub.outputDir.orNull?.asFile?.absolutePath,
        version = flathub.releaseVersion,
        executable = flathub.executable,
        iconFile = flathub.iconFile.orNull?.asFile?.absolutePath,
    )

internal fun Iterable<FileAssociation>.toFileAssociationConfigs(): List<FileAssociationConfig> =
    map { assoc ->
        FileAssociationConfig(
            mimeType = assoc.mimeType,
            extension = assoc.extension,
            description = assoc.description,
            iconFile = assoc.iconFile?.absolutePath,
            macOSRole = assoc.macOSRole,
            macOSRank = assoc.macOSRank,
        )
    }

private fun GraalvmSettings.toGraalvmConfig(): GraalvmConfig {
    val exactMeta = exactReachabilityMetadata.get()
    return GraalvmConfig(
        isEnabled = isEnabled.getOrElse(false),
        headless = headless.getOrElse(false),
        javaLanguageVersion = javaLanguageVersion.get(),
        imageName = imageName.orNull,
        march = march.orNull,
        optimization = optimization.orNull,
        allCharsets = allCharsets.getOrElse(false),
        mlProfileInference = mlProfileInference.getOrElse(true),
        autoIncludeResources = autoIncludeResources.getOrElse(true),
        advancedObfuscation = advancedObfuscation.getOrElse(false),
        maxHeapSize = maxHeapSize.orNull,
        maxHeapSizePercent = maxHeapSizePercent.get(),
        garbageCollector = garbageCollector.orNull,
        exactReachabilityMetadata = exactMeta.kind,
        exactReachabilityPackages = exactMeta.packages.toList(),
        detectOrphanProjectClasses = detectOrphanProjectClasses.getOrElse(true),
        reflectionForProjectClasses = reflectionForProjectClasses.getOrElse(false),
        buildArgs = buildArgs.getOrElse(emptyList()),
        toolchain =
            GraalvmToolchainConfig(
                autoDownload = toolchain.autoDownload.getOrElse(true),
                distribution = toolchain.distribution.get(),
                channel = toolchain.channel.get(),
                version = toolchain.version.orNull,
                installDir = toolchain.installDir.orNull?.asFile?.absolutePath,
                macosIntelFallback = toolchain.macosIntelFallback.getOrElse(true),
            ),
        pgo =
            GraalvmPgoConfig(
                enabled = pgo.enabled.getOrElse(true),
                profile = pgo.profile.orNull?.asFile?.absolutePath,
            ),
        metadataRepository =
            GraalvmMetadataRepoConfig(
                enabled = metadataRepository.enabled.getOrElse(true),
                version = metadataRepository.version.get(),
                excludedModules = metadataRepository.excludedModules.getOrElse(emptySet()),
                moduleToConfigVersion = metadataRepository.moduleToConfigVersion.getOrElse(emptyMap()),
            ),
        nativeImageConfigBaseDir = nativeImageConfigBaseDir.orNull?.asFile?.absolutePath,
        macOS =
            GraalvmMacOSConfig(
                cStubsSrc = macOS.cStubsSrc.orNull?.asFile?.absolutePath,
                minimumSystemVersion = macOS.minimumSystemVersion.get(),
                macOsSdkVersion = macOS.macOsSdkVersion.get(),
            ),
        windows =
            GraalvmWindowsConfig(
                bundleCRuntime = windows.bundleCRuntime.getOrElse(true),
                dlls = windows.dlls.getOrElse(MsvcRedistLocator.CPP_RUNTIME_DLLS),
                sourceDir = windows.sourceDir.orNull?.asFile?.absolutePath,
            ),
    )
}
