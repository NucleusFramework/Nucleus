package dev.nucleusframework.cli.pipeline

import dev.nucleusframework.cli.config.CompressionLevel
import dev.nucleusframework.cli.config.DistributionsConfig
import dev.nucleusframework.cli.config.PublishConfig
import dev.nucleusframework.cli.config.TargetFormat
import dev.nucleusframework.cli.core.CoreBridge
import dev.nucleusframework.cli.core.FileUtils
import dev.nucleusframework.cli.core.HostArch
import dev.nucleusframework.cli.core.HostOs
import dev.nucleusframework.cli.core.OsUtils
import dev.nucleusframework.desktop.application.internal.electronbuilder.CoreElectronBuilderConfigGenerator
import dev.nucleusframework.desktop.application.internal.electronbuilder.EbAppXSpec
import dev.nucleusframework.desktop.application.internal.electronbuilder.EbDmgContentSpec
import dev.nucleusframework.desktop.application.internal.electronbuilder.EbDmgSpec
import dev.nucleusframework.desktop.application.internal.electronbuilder.EbDmgWindowSpec
import dev.nucleusframework.desktop.application.internal.electronbuilder.EbFileAssociationSpec
import dev.nucleusframework.desktop.application.internal.electronbuilder.EbFlatpakSpec
import dev.nucleusframework.desktop.application.internal.electronbuilder.EbGenericPublishSpec
import dev.nucleusframework.desktop.application.internal.electronbuilder.EbGitHubPublishSpec
import dev.nucleusframework.desktop.application.internal.electronbuilder.EbLinuxSpec
import dev.nucleusframework.desktop.application.internal.electronbuilder.EbMacSpec
import dev.nucleusframework.desktop.application.internal.electronbuilder.EbMsiSpec
import dev.nucleusframework.desktop.application.internal.electronbuilder.EbNsisSpec
import dev.nucleusframework.desktop.application.internal.electronbuilder.EbPkgSpec
import dev.nucleusframework.desktop.application.internal.electronbuilder.EbPortableSpec
import dev.nucleusframework.desktop.application.internal.electronbuilder.EbProtocolSpec
import dev.nucleusframework.desktop.application.internal.electronbuilder.EbPublishSpec
import dev.nucleusframework.desktop.application.internal.electronbuilder.EbS3PublishSpec
import dev.nucleusframework.desktop.application.internal.electronbuilder.EbSnapSpec
import dev.nucleusframework.desktop.application.internal.electronbuilder.EbWindowsSigningSpec
import dev.nucleusframework.desktop.application.internal.electronbuilder.EbWindowsSpec
import dev.nucleusframework.desktop.application.internal.electronbuilder.ElectronBuilderSpec
import java.io.File

private const val DEFAULT_ARTIFACT_TEMPLATE = "\${productName}-\${version}-\${arch}.\${ext}"

/** Parameters handed to [ElectronBuilderConfigGenerator.generate]. */
internal data class ElectronBuilderConfigContext(
    val dist: DistributionsConfig,
    val baseDir: File,
    val targetFormat: TargetFormat,
    val targetArch: HostArch = OsUtils.currentArch,
    val executableName: String,
    val macBundleName: String? = null,
    val startupWMClass: String? = null,
    val linuxIconOverride: File? = null,
    val windowsIconOverride: File? = null,
    val linuxAfterInstall: File? = null,
    val linuxAfterRemove: File? = null,
    val nsisInclude: File? = null,
    val appxManifestTemplate: File? = null,
)

/**
 * Maps CLI [ElectronBuilderConfigContext] into `:core`'s [ElectronBuilderSpec] and delegates
 * `electron-builder.yml` generation to [CoreElectronBuilderConfigGenerator].
 */
internal object ElectronBuilderConfigGenerator {
    /** Renders the complete electron-builder YAML configuration for [ctx]. */
    fun generate(ctx: ElectronBuilderConfigContext): String {
        val dist = ctx.dist
        val targetOs = ctx.targetFormat.targetOs
        val productName =
            ctx.macBundleName?.takeIf { targetOs == HostOs.MacOS && it.isNotBlank() }
                ?: (if (targetOs == HostOs.Linux) ctx.executableName else null)
                ?: dist.appName
                ?: dist.packageName
                ?: ctx.executableName

        val appId =
            when {
                targetOs == HostOs.MacOS && !dist.macOS.bundleID.isNullOrBlank() -> dist.macOS.bundleID
                !dist.linux.flathub.appId.isNullOrBlank() && targetOs == HostOs.Linux -> dist.linux.flathub.appId
                else -> "com.app.${FileUtils.sanitizeFileName(dist.packageName ?: ctx.executableName)}"
            }

        val spec =
            ElectronBuilderSpec(
                targetFormat = CoreBridge.toCoreTargetFormat(ctx.targetFormat),
                targetArch = CoreBridge.toCoreArch(ctx.targetArch),
                productName = productName,
                appId = appId,
                copyright = dist.copyright?.takeIf { it.isNotBlank() },
                homepage = dist.homepage?.takeIf { it.isNotBlank() },
                compressionId = resolveCompression(dist, ctx.targetFormat)?.id,
                artifactName = dist.artifactName?.takeIf { it.isNotBlank() } ?: DEFAULT_ARTIFACT_TEMPLATE,
                fileAssociations = toFileAssociations(dist, ctx.targetFormat, ctx.baseDir),
                protocols = toProtocols(dist, targetOs),
                mac = if (targetOs == HostOs.MacOS) toMacSpec(ctx) else EbMacSpec(),
                windows = if (targetOs == HostOs.Windows) toWindowsSpec(ctx) else EbWindowsSpec(),
                linux = if (targetOs == HostOs.Linux) toLinuxSpec(ctx) else EbLinuxSpec(),
                publish = toPublishSpec(dist.publish),
            )
        return CoreElectronBuilderConfigGenerator.generate(spec)
    }
}

private fun resolveCompression(
    dist: DistributionsConfig,
    format: TargetFormat,
): CompressionLevel? =
    when (format) {
        TargetFormat.AppImage -> dist.linux.appImage.compressionLevel ?: dist.compressionLevel
        TargetFormat.Portable -> dist.windows.portable.compressionLevel ?: dist.compressionLevel
        else -> dist.compressionLevel
    }

private fun toFileAssociations(
    dist: DistributionsConfig,
    format: TargetFormat,
    baseDir: File,
): List<EbFileAssociationSpec> {
    val platformSpecific =
        when (format.targetOs) {
            HostOs.MacOS -> dist.macOS.fileAssociations
            HostOs.Windows -> dist.windows.fileAssociations
            HostOs.Linux -> dist.linux.fileAssociations
        }
    return (dist.fileAssociations + platformSpecific)
        .distinctBy { "${it.extension}:${it.mimeType}" }
        .map { assoc ->
            EbFileAssociationSpec(
                extension = assoc.extension,
                description = assoc.description.takeIf { it.isNotBlank() },
                mimeType = assoc.mimeType.takeIf { it.isNotBlank() },
                iconPath = assoc.iconFile?.let { FileUtils.resolvePath(baseDir, it).absolutePath },
            )
        }
}

private fun toProtocols(
    dist: DistributionsConfig,
    targetOs: HostOs,
): List<EbProtocolSpec> {
    val platformSpecific =
        when (targetOs) {
            HostOs.MacOS -> dist.macOS.urlProtocols
            HostOs.Windows -> dist.windows.urlProtocols
            HostOs.Linux -> dist.linux.urlProtocols
        }
    return (dist.urlProtocols + platformSpecific)
        .distinctBy { it.name }
        .map { EbProtocolSpec(it.name, it.schemes) }
}

private fun toMacSpec(ctx: ElectronBuilderConfigContext): EbMacSpec {
    val mac = ctx.dist.macOS
    val dmg = mac.dmg
    val pkg = mac.pkg
    val iconPath = mac.iconFile?.let { FileUtils.resolvePath(ctx.baseDir, it).absolutePath }
    return EbMacSpec(
        category = mac.appCategory?.takeIf { it.isNotBlank() },
        iconPath = iconPath,
        minimumSystemVersion = mac.minimumSystemVersion?.takeIf { it.isNotBlank() },
        signed = mac.signing.sign,
        dmg =
            EbDmgSpec(
                backgroundPath = dmg.background?.let { FileUtils.resolvePath(ctx.baseDir, it).absolutePath },
                backgroundColor = dmg.backgroundColor?.takeIf { it.isNotBlank() },
                iconSize = dmg.iconSize,
                iconTextSize = dmg.iconTextSize,
                title = dmg.title?.takeIf { it.isNotBlank() },
                formatId = dmg.format.id,
                internetEnabled = dmg.internetEnabled,
                window = EbDmgWindowSpec(dmg.window.x, dmg.window.y, dmg.window.width, dmg.window.height),
                contents =
                    dmg.contents.map { entry ->
                        EbDmgContentSpec(
                            x = entry.x,
                            y = entry.y,
                            typeId = entry.type.id,
                            name = entry.name?.takeIf { it.isNotBlank() },
                            path = entry.path?.takeIf { it.isNotBlank() },
                        )
                    },
            ),
        pkg =
            EbPkgSpec(
                installLocation = pkg.installLocation.takeIf { it.isNotBlank() },
                signed = mac.signing.sign,
                identity = pkg.identity?.takeIf { it.isNotBlank() },
                allowAnywhere = pkg.allowAnywhere,
                allowCurrentUserHome = pkg.allowCurrentUserHome,
                allowRootDirectory = pkg.allowRootDirectory,
            ),
    )
}

private fun toWindowsSpec(ctx: ElectronBuilderConfigContext): EbWindowsSpec {
    val dist = ctx.dist
    val win = dist.windows
    val iconFile =
        ctx.windowsIconOverride ?: win.iconFile?.let { FileUtils.resolvePath(ctx.baseDir, it) }
    val signing = win.signing
    val nsis = win.nsis
    val appx = win.appx
    val includePath =
        ctx.nsisInclude?.absolutePath
            ?: nsis.include?.let { FileUtils.resolvePath(ctx.baseDir, it).absolutePath }
    return EbWindowsSpec(
        executableName = ctx.executableName,
        iconPath = iconFile?.absolutePath,
        signing =
            if (signing.enabled) {
                EbWindowsSigningSpec(
                    enabled = true,
                    certificateFile =
                        signing.certificateFile?.let { FileUtils.resolvePath(ctx.baseDir, it).absolutePath },
                    certificatePassword = signing.certificatePassword?.takeIf { it.isNotBlank() },
                    certificateSha1 = signing.certificateSha1?.takeIf { it.isNotBlank() },
                    certificateSubjectName = signing.certificateSubjectName?.takeIf { it.isNotBlank() },
                    timestampServer = signing.timestampServer.takeIf { it.isNotBlank() },
                    algorithmId = signing.algorithm.id,
                    azureTenantId = signing.azureTenantId?.takeIf { it.isNotBlank() },
                    publisherName = dist.vendor?.takeIf { it.isNotBlank() },
                    azureEndpoint = signing.azureEndpoint?.takeIf { it.isNotBlank() },
                    azureCertificateProfileName = signing.azureCertificateProfileName?.takeIf { it.isNotBlank() },
                    azureCodeSigningAccountName = signing.azureCodeSigningAccountName?.takeIf { it.isNotBlank() },
                )
            } else {
                EbWindowsSigningSpec()
            },
        nsis =
            EbNsisSpec(
                oneClick = nsis.oneClick,
                allowElevation = nsis.allowElevation,
                perMachine = nsis.perMachine,
                allowToChangeInstallationDirectory = nsis.allowToChangeInstallationDirectory,
                createDesktopShortcut = nsis.createDesktopShortcut,
                createStartMenuShortcut = nsis.createStartMenuShortcut,
                runAfterFinish = nsis.runAfterFinish,
                menuCategory = (nsis.menuCategory ?: win.menuGroup)?.takeIf { it.isNotBlank() },
                shortcutName = nsis.shortcutName?.takeIf { it.isNotBlank() },
                deleteAppDataOnUninstall = nsis.deleteAppDataOnUninstall,
                installerIconPath = nsis.installerIcon?.let { FileUtils.resolvePath(ctx.baseDir, it).absolutePath },
                uninstallerIconPath =
                    nsis.uninstallerIcon?.let { FileUtils.resolvePath(ctx.baseDir, it).absolutePath },
                licensePath = nsis.license?.let { FileUtils.resolvePath(ctx.baseDir, it).absolutePath },
                includePath = includePath,
                installerHeaderPath =
                    nsis.installerHeaderIcon?.let { FileUtils.resolvePath(ctx.baseDir, it).absolutePath },
                installerSidebarPath =
                    nsis.installerSidebar?.let { FileUtils.resolvePath(ctx.baseDir, it).absolutePath },
            ),
        msi =
            EbMsiSpec(
                upgradeCode = (win.msi.upgradeCode ?: win.upgradeUuid)?.takeIf { it.isNotBlank() },
                perMachine = win.msi.perMachine,
                oneClick = win.msi.oneClick,
                runAfterFinish = win.msi.runAfterFinish,
                createDesktopShortcut = win.msi.createDesktopShortcut,
                createStartMenuShortcut = win.msi.createStartMenuShortcut,
                menuCategory = (win.msi.menuCategory ?: win.menuGroup)?.takeIf { it.isNotBlank() },
                shortcutName = win.msi.shortcutName?.takeIf { it.isNotBlank() },
            ),
        appx =
            EbAppXSpec(
                applicationId = appx.applicationId?.takeIf { it.isNotBlank() },
                displayName = appx.displayName?.takeIf { it.isNotBlank() },
                identityName = appx.identityName?.takeIf { it.isNotBlank() },
                publisher = appx.publisher?.takeIf { it.isNotBlank() },
                publisherDisplayName = appx.publisherDisplayName?.takeIf { it.isNotBlank() },
                languages = appx.languages.takeIf { it.isNotEmpty() },
                addAutoLaunchExtension = appx.addAutoLaunchExtension,
                backgroundColor = appx.backgroundColor.takeIf { it.isNotBlank() },
                setBuildNumber = appx.setBuildNumber,
                customManifestPath = ctx.appxManifestTemplate?.absolutePath,
            ),
        portable =
            EbPortableSpec(
                splashImage =
                    win.portable.splashImage?.let { FileUtils.resolvePath(ctx.baseDir, it).absolutePath },
                unpackDirName = win.portable.unpackDirName?.takeIf { it.isNotBlank() },
                requestExecutionLevel = win.portable.requestExecutionLevel.takeIf { it.isNotBlank() },
            ),
    )
}

private fun toLinuxSpec(ctx: ElectronBuilderConfigContext): EbLinuxSpec {
    val dist = ctx.dist
    val linux = dist.linux
    val iconPath =
        ctx.linuxIconOverride?.absolutePath
            ?: linux.iconFile?.let { FileUtils.resolvePath(ctx.baseDir, it).absolutePath }
    val desktopEntries =
        CoreElectronBuilderConfigGenerator.buildLinuxDesktopEntries(
            explicitEntries = emptyMap(),
            appName = linux.desktopEntryName ?: dist.appName,
            startupWMClass = ctx.startupWMClass ?: linux.startupWMClass,
            fileAssociationMimeTypes = (dist.fileAssociations + linux.fileAssociations).map { it.mimeType },
            protocolSchemes = (dist.urlProtocols + linux.urlProtocols).flatMap { it.schemes },
        )
    val fpmArgs =
        buildList {
            if (ctx.targetFormat == TargetFormat.Rpm) add("--rpm-auto-add-directories")
            linux.beforeInstall?.let {
                val f = FileUtils.resolvePath(ctx.baseDir, it)
                if (f.isFile) {
                    add("--before-install")
                    add(f.absolutePath)
                }
            }
            linux.beforeRemove?.let {
                val f = FileUtils.resolvePath(ctx.baseDir, it)
                if (f.isFile) {
                    add("--before-remove")
                    add(f.absolutePath)
                }
            }
        }
    return EbLinuxSpec(
        executableName = ctx.executableName,
        iconPath = iconPath,
        category = (linux.appImage.category ?: linux.appCategory).takeIf { it.isNotBlank() },
        maintainer = linux.debMaintainer?.takeIf { it.isNotBlank() },
        vendor = dist.vendor?.takeIf { it.isNotBlank() },
        description = dist.description?.takeIf { it.isNotBlank() },
        synopsis = linux.appImage.synopsis?.takeIf { it.isNotBlank() },
        desktopEntries = desktopEntries,
        debDepends = linux.depends,
        debRecommends = linux.recommends,
        rpmDepends = linux.depends,
        pacmanDepends = linux.depends,
        afterInstallPath = ctx.linuxAfterInstall?.absolutePath,
        afterRemovePath = ctx.linuxAfterRemove?.absolutePath,
        fpmArgs = fpmArgs,
        snap =
            EbSnapSpec(
                confinementId = linux.snap.confinement.id,
                title = dist.appName?.takeIf { it.isNotBlank() },
                gradeId = linux.snap.grade.id,
                summary = linux.snap.summary?.takeIf { it.isNotBlank() },
                compressionId = linux.snap.compression?.id,
                plugs = linux.snap.plugs,
                stagePackages = linux.snap.stagePackages,
            ),
        flatpak =
            EbFlatpakSpec(
                runtime = linux.flatpak.runtime,
                runtimeVersion = linux.flatpak.runtimeVersion,
                sdk = linux.flatpak.sdk,
                branch = linux.flatpak.branch,
                licensePath = linux.flatpak.license?.let { FileUtils.resolvePath(ctx.baseDir, it).absolutePath },
                finishArgs = linux.flatpak.finishArgs,
            ),
    )
}

private fun toPublishSpec(publish: PublishConfig): EbPublishSpec =
    EbPublishSpec(
        github =
            EbGitHubPublishSpec(
                enabled = publish.github.enabled,
                owner = publish.github.owner?.takeIf { it.isNotBlank() },
                repo = publish.github.repo?.takeIf { it.isNotBlank() },
                token = publish.github.token?.takeIf { it.isNotBlank() },
                channelId = publish.github.channel.id,
                releaseTypeId = publish.github.releaseType.id,
            ),
        s3 =
            EbS3PublishSpec(
                enabled = publish.s3.enabled,
                bucket = publish.s3.bucket?.takeIf { it.isNotBlank() },
                region = publish.s3.region?.takeIf { it.isNotBlank() },
                path = publish.s3.path?.takeIf { it.isNotBlank() },
                acl = publish.s3.acl?.takeIf { it.isNotBlank() },
            ),
        generic =
            EbGenericPublishSpec(
                enabled = publish.generic.enabled,
                url = publish.generic.url?.takeIf { it.isNotBlank() },
                channelId = publish.generic.channel.id,
            ),
    )
