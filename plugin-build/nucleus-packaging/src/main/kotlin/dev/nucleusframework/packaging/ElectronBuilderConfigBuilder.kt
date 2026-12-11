package dev.nucleusframework.packaging

import dev.nucleusframework.desktop.application.dsl.CompressionLevel
import dev.nucleusframework.desktop.application.dsl.TargetFormat
import dev.nucleusframework.desktop.application.internal.MacPkgScripts
import dev.nucleusframework.desktop.application.internal.electronbuilder.CoreElectronBuilderConfigGenerator
import dev.nucleusframework.desktop.application.internal.electronbuilder.CoreElectronBuilderPackaging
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
import dev.nucleusframework.desktop.application.internal.files.resolvePath
import dev.nucleusframework.desktop.application.internal.validation.stripAppleCertificatePrefix
import dev.nucleusframework.internal.utils.OS
import java.io.File

private const val DEFAULT_ARTIFACT_TEMPLATE = "\${productName}-\${version}-\${arch}.\${ext}"
private const val REDACTED_SECRET = "<redacted>"
private val NSIS_FORMATS = setOf(TargetFormat.Nsis, TargetFormat.Exe, TargetFormat.NsisWeb)
private val FPM_FORMATS = setOf(TargetFormat.Deb, TargetFormat.Rpm, TargetFormat.Pacman)
private val WINDOWS_FILE_ASSOC_FORMATS =
    setOf(TargetFormat.Exe, TargetFormat.Nsis, TargetFormat.NsisWeb, TargetFormat.Msi, TargetFormat.AppX)

@OptIn(ExperimentalNucleusPackagingApi::class)
internal data class ElectronBuilderConfigContext(
    val dist: DistributionsConfig,
    val projectDir: File?,
    val targetFormat: TargetFormat,
    val targetArch: TargetArch,
    val executableName: String,
    val macBundleName: String? = null,
    val startupWMClass: String? = null,
    val linuxIconOverride: File? = null,
    val windowsIconOverride: File? = null,
    val linuxAfterInstall: File? = null,
    val linuxAfterRemove: File? = null,
    val dmgBackgroundOverride: File? = null,
    val dmgWindowWidthOverride: Int? = null,
    val dmgWindowHeightOverride: Int? = null,
    val nsisInclude: File? = null,
    val appxManifestTemplate: File? = null,
    val appxManifestExtensions: File? = null,
    val redactSecrets: Boolean = false,
)

@OptIn(ExperimentalNucleusPackagingApi::class)
internal class ElectronBuilderConfigBuilder(
    private val redactSecrets: Boolean = false,
) {
    private val recordedFiles = linkedSetOf<File>()

    val referencedFiles: Set<File>
        get() = recordedFiles

    private fun String.refPath(projectDir: File?): String =
        resolveRel(projectDir, this).also { recordedFiles += it }.absolutePath

    private fun File.record(): File = also { recordedFiles += it }

    private fun secret(value: String?): String? =
        if (redactSecrets && value != null) REDACTED_SECRET else value

    fun generate(ctx: ElectronBuilderConfigContext): String {
        val dist = ctx.dist
        val targetOs = ctx.targetFormat.targetOS
        val productName =
            CoreElectronBuilderPackaging.resolveProductName(
                targetOS = targetOs,
                macBundleName = ctx.macBundleName,
                executableName = ctx.executableName,
                appName = dist.appName,
                packageName = dist.packageName,
            ) ?: ctx.executableName
        val appId =
            CoreElectronBuilderPackaging.resolveAppId(
                targetOS = targetOs,
                macBundleId = dist.macOS.bundleID,
                linuxAppId = dist.linux.flatpak.appId,
                // The raw packageName, like the Gradle plugin always used: electron-builder derives the
                // NSIS uninstall GUID, the MSI upgrade code and the shortcut AUMID from appId, so any
                // rewrite here orphans existing installs. No packageName = electron-builder's default.
                fallbackPackageName = dist.packageName,
            )

        val spec =
            ElectronBuilderSpec(
                targetFormat = ctx.targetFormat,
                targetArch = ctx.targetArch.toInternalArch(),
                productName = productName,
                appId = appId,
                copyright = dist.copyright?.takeIf { it.isNotBlank() },
                homepage = dist.homepage?.takeIf { it.isNotBlank() },
                compressionId = resolveCompressionLevel(dist, ctx.targetFormat)?.id,
                artifactName = dist.artifactName?.takeIf { it.isNotBlank() } ?: DEFAULT_ARTIFACT_TEMPLATE,
                fileAssociations = toFileAssociations(dist, ctx.targetFormat, ctx.projectDir),
                protocols = toProtocols(dist, targetOs),
                mac = if (targetOs == OS.MacOS) toMacSpec(ctx) else EbMacSpec(),
                windows = if (targetOs == OS.Windows) toWindowsSpec(ctx) else EbWindowsSpec(),
                linux = if (targetOs == OS.Linux) toLinuxSpec(ctx) else EbLinuxSpec(),
                publish = toPublishSpec(dist.publish),
            )
        return CoreElectronBuilderConfigGenerator.generate(spec)
    }

    fun renderMacDmgSection(
        yaml: StringBuilder,
        ctx: ElectronBuilderConfigContext,
    ) {
        val dmgCtx = ctx.copy(targetFormat = TargetFormat.Dmg)
        CoreElectronBuilderConfigGenerator.renderMacSection(
            yaml,
            toMacSpec(dmgCtx),
            TargetFormat.Dmg,
            ctx.targetArch.toInternalArch(),
        )
    }

    private fun toFileAssociations(
        dist: DistributionsConfig,
        format: TargetFormat,
        projectDir: File?,
    ): List<EbFileAssociationSpec> {
        val configs =
            when {
                format in WINDOWS_FILE_ASSOC_FORMATS ->
                    (dist.fileAssociations + dist.windows.fileAssociations)
                        .distinctBy { "${it.extension}:${it.mimeType}" }
                format == TargetFormat.Dmg || format == TargetFormat.Pkg ->
                    (dist.fileAssociations + dist.macOS.fileAssociations)
                        .distinctBy { "${it.extension}:${it.mimeType}" }
                else -> emptyList()
            }
        return configs.map { assoc ->
            EbFileAssociationSpec(
                extension = assoc.extension,
                description = assoc.description.takeIf { it.isNotBlank() },
                mimeType = null,
                iconPath = assoc.iconFile?.takeIf { it.isNotBlank() }?.refPath(projectDir),
            )
        }
    }

    private fun toProtocols(
        dist: DistributionsConfig,
        targetOs: OS,
    ): List<EbProtocolSpec> {
        val platformSpecific =
            when (targetOs) {
                OS.MacOS -> dist.macOS.urlProtocols
                OS.Windows -> dist.windows.urlProtocols
                OS.Linux -> dist.linux.urlProtocols
            }
        return (dist.urlProtocols + platformSpecific)
            .distinctBy { it.name }
            .map { EbProtocolSpec(it.name, it.schemes) }
    }

    private fun toMacSpec(ctx: ElectronBuilderConfigContext): EbMacSpec {
        val mac = ctx.dist.macOS
        val pkg = mac.pkg
        val iconPath = mac.iconFile?.takeIf { it.isNotBlank() }?.refPath(ctx.projectDir)
        val hasPkgScripts = !pkg.preInstallScript.isNullOrBlank() || !pkg.postInstallScript.isNullOrBlank()
        val pkgIdentity =
            if (mac.signing.sign && !pkg.appStore) {
                (pkg.identity ?: mac.signing.identity)
                    ?.takeIf { it.isNotBlank() }
                    ?.stripAppleCertificatePrefix()
            } else {
                null
            }
        return EbMacSpec(
            category = mac.appCategory?.takeIf { it.isNotBlank() },
            iconPath = iconPath,
            minimumSystemVersion = mac.minimumSystemVersion?.takeIf { it.isNotBlank() },
            signed = mac.signing.sign,
            dmg = if (ctx.targetFormat == TargetFormat.Dmg) toDmgSpec(ctx) else EbDmgSpec(),
            pkg =
                EbPkgSpec(
                    installLocation = (pkg.installLocation ?: mac.installationPath)?.takeIf { it.isNotBlank() },
                    signed = mac.signing.sign,
                    identity = pkgIdentity,
                    scriptsDir = if (hasPkgScripts) MacPkgScripts.SCRIPTS_DIR else null,
                    allowAnywhere = pkg.allowAnywhere,
                    allowCurrentUserHome = pkg.allowCurrentUserHome,
                    allowRootDirectory = pkg.allowRootDirectory,
                ),
        )
    }

    private fun toDmgSpec(ctx: ElectronBuilderConfigContext): EbDmgSpec {
        val dmg = ctx.dist.macOS.dmg
        val w = dmg.window
        val hasWindow =
            w.x != null ||
                w.y != null ||
                w.width != null ||
                w.height != null ||
                ctx.dmgWindowWidthOverride != null ||
                ctx.dmgWindowHeightOverride != null
        return EbDmgSpec(
            backgroundPath =
                ctx.dmgBackgroundOverride?.absolutePath
                    ?: dmg.background?.takeIf { it.isNotBlank() }?.refPath(ctx.projectDir),
            backgroundColor = dmg.backgroundColor?.takeIf { it.isNotBlank() },
            badgeIconPath = dmg.badgeIcon?.takeIf { it.isNotBlank() }?.refPath(ctx.projectDir),
            iconPath = dmg.icon?.takeIf { it.isNotBlank() }?.refPath(ctx.projectDir),
            iconSize = dmg.iconSize,
            iconTextSize = dmg.iconTextSize,
            title = dmg.title?.takeIf { it.isNotBlank() },
            formatId = dmg.format?.id,
            size = dmg.size?.takeIf { it.isNotBlank() },
            shrink = dmg.shrink,
            internetEnabled = dmg.internetEnabled,
            window =
                if (hasWindow) {
                    EbDmgWindowSpec(
                        x = w.x,
                        y = w.y,
                        width = ctx.dmgWindowWidthOverride ?: w.width,
                        height = ctx.dmgWindowHeightOverride ?: w.height,
                    )
                } else {
                    null
                },
            contents =
                dmg.contents.map { entry ->
                    EbDmgContentSpec(
                        x = entry.x,
                        y = entry.y,
                        typeId = entry.type?.id,
                        name = entry.name?.takeIf { it.isNotBlank() },
                        path = entry.path?.takeIf { it.isNotBlank() },
                    )
                },
        )
    }

    private fun toWindowsSpec(ctx: ElectronBuilderConfigContext): EbWindowsSpec {
        val dist = ctx.dist
        val win = dist.windows
        val iconPath =
            win.iconFile?.takeIf { it.isNotBlank() }?.refPath(ctx.projectDir)
                ?: ctx.windowsIconOverride?.record()?.absolutePath
        return EbWindowsSpec(
            executableName = ctx.executableName,
            iconPath = iconPath,
            signing = toWindowsSigningSpec(ctx),
            nsis = if (ctx.targetFormat in NSIS_FORMATS) toNsisSpec(ctx) else EbNsisSpec(),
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
            appx = if (ctx.targetFormat == TargetFormat.AppX) toAppXSpec(ctx) else EbAppXSpec(),
            portable =
                EbPortableSpec(
                    splashImage = win.portable.splashImage?.takeIf { it.isNotBlank() }?.refPath(ctx.projectDir),
                    unpackDirName = win.portable.unpackDirName?.takeIf { it.isNotBlank() },
                    requestExecutionLevel = win.portable.requestExecutionLevel?.takeIf { it.isNotBlank() },
                ),
        )
    }

    private fun toWindowsSigningSpec(ctx: ElectronBuilderConfigContext): EbWindowsSigningSpec {
        val signing = ctx.dist.windows.signing
        if (!signing.enabled) return EbWindowsSigningSpec()
        return EbWindowsSigningSpec(
            enabled = true,
            certificateFile = signing.certificateFile?.takeIf { it.isNotBlank() }?.refPath(ctx.projectDir),
            certificatePassword = secret(signing.certificatePassword?.takeIf { it.isNotBlank() }),
            certificateSha1 = signing.certificateSha1?.takeIf { it.isNotBlank() },
            certificateSubjectName = signing.certificateSubjectName?.takeIf { it.isNotBlank() },
            timestampServer = signing.timestampServer?.takeIf { it.isNotBlank() },
            algorithmId = signing.algorithm.id,
            azureTenantId = signing.azureTenantId?.takeIf { it.isNotBlank() },
            publisherName = (signing.publisherName ?: ctx.dist.vendor)?.takeIf { it.isNotBlank() },
            azureEndpoint = signing.azureEndpoint?.takeIf { it.isNotBlank() },
            azureCertificateProfileName = signing.azureCertificateProfileName?.takeIf { it.isNotBlank() },
            azureCodeSigningAccountName = signing.azureCodeSigningAccountName?.takeIf { it.isNotBlank() },
        )
    }

    private fun toNsisSpec(ctx: ElectronBuilderConfigContext): EbNsisSpec {
        val win = ctx.dist.windows
        val nsis = win.nsis
        return EbNsisSpec(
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
            installerIconPath = nsis.installerIcon?.takeIf { it.isNotBlank() }?.refPath(ctx.projectDir),
            uninstallerIconPath = nsis.uninstallerIcon?.takeIf { it.isNotBlank() }?.refPath(ctx.projectDir),
            licensePath = nsis.license?.takeIf { it.isNotBlank() }?.refPath(ctx.projectDir),
            includePath =
                ctx.nsisInclude?.absolutePath
                    ?: nsis.include?.takeIf { it.isNotBlank() }?.refPath(ctx.projectDir),
            scriptPath = nsis.script?.takeIf { it.isNotBlank() }?.refPath(ctx.projectDir),
            installerHeaderPath =
                nsis.installerHeaderIcon?.takeIf { it.isNotBlank() }?.refPath(ctx.projectDir),
            installerSidebarPath =
                nsis.installerSidebar?.takeIf { it.isNotBlank() }?.refPath(ctx.projectDir),
            multiLanguageInstaller = nsis.multiLanguageInstaller,
            installerLanguages = nsis.installerLanguages,
        )
    }

    private fun toAppXSpec(ctx: ElectronBuilderConfigContext): EbAppXSpec {
        val appx = ctx.dist.windows.appx
        return EbAppXSpec(
            applicationId = appx.applicationId?.takeIf { it.isNotBlank() },
            displayName = appx.displayName?.takeIf { it.isNotBlank() },
            identityName = appx.identityName?.takeIf { it.isNotBlank() },
            publisher = appx.publisher?.takeIf { it.isNotBlank() },
            publisherDisplayName = appx.publisherDisplayName?.takeIf { it.isNotBlank() },
            languages = appx.languages.takeIf { it.isNotEmpty() },
            addAutoLaunchExtension = appx.addAutoLaunchExtension,
            backgroundColor = appx.backgroundColor?.takeIf { it.isNotBlank() },
            showNameOnTiles = appx.showNameOnTiles,
            setBuildNumber = appx.setBuildNumber,
            minVersion = appx.minVersion?.takeIf { it.isNotBlank() },
            maxVersionTested = appx.maxVersionTested?.takeIf { it.isNotBlank() },
            capabilities = appx.capabilities,
            customManifestPath =
                appx.customManifest?.takeIf { it.isNotBlank() }?.refPath(ctx.projectDir)
                    ?: ctx.appxManifestTemplate?.record()?.absolutePath,
            customExtensionsPath =
                ctx.appxManifestExtensions?.record()?.absolutePath
                    ?: appx.customExtensions?.takeIf { it.isNotBlank() }?.refPath(ctx.projectDir),
        )
    }

    private fun toLinuxSpec(ctx: ElectronBuilderConfigContext): EbLinuxSpec {
        val dist = ctx.dist
        val linux = dist.linux
        val iconPath =
            ctx.linuxIconOverride?.absolutePath
                ?: linux.iconFile?.takeIf { it.isNotBlank() }?.refPath(ctx.projectDir)
        val explicitEntries = linux.appImage.desktopEntries
        val desktopEntries =
            CoreElectronBuilderConfigGenerator.buildLinuxDesktopEntries(
                explicitEntries = explicitEntries,
                appName = linux.desktopEntryName ?: dist.appName,
                startupWMClass = ctx.startupWMClass ?: linux.startupWMClass,
                fileAssociationMimeTypes =
                    (dist.fileAssociations + linux.fileAssociations)
                        .distinctBy { "${it.extension}:${it.mimeType}" }
                        .map { it.mimeType },
                protocolSchemes =
                    (dist.urlProtocols + linux.urlProtocols)
                        .distinctBy { it.name }
                        .flatMap { it.schemes },
            )
        val fpmArgs =
            if (ctx.targetFormat in FPM_FORMATS) {
                buildList {
                    if (ctx.targetFormat == TargetFormat.Rpm) add("--rpm-auto-add-directories")
                    fun addScriptArg(
                        flag: String,
                        path: String?,
                    ) {
                        val file = path?.takeIf { it.isNotBlank() }?.let { resolveRel(ctx.projectDir, it) }
                        if (file != null && file.isFile) {
                            file.record()
                            add(flag)
                            add(file.absolutePath)
                        }
                    }
                    addScriptArg("--before-install", linux.beforeInstall)
                    addScriptArg("--before-remove", linux.beforeRemove)
                    addScriptArg("--after-upgrade", linux.afterUpgrade)
                    addScriptArg("--before-upgrade", linux.beforeUpgrade)
                }
            } else {
                emptyList()
            }
        return EbLinuxSpec(
            executableName = ctx.executableName,
            iconPath = iconPath,
            category =
                entryValue(explicitEntries, "Categories")
                    ?: linux.appCategory?.takeIf { it.isNotBlank() }
                    ?: linux.menuGroup?.takeIf { it.isNotBlank() },
            maintainer = linux.debMaintainer?.takeIf { it.isNotBlank() },
            vendor = dist.vendor?.takeIf { it.isNotBlank() },
            description =
                entryValue(explicitEntries, "Comment")
                    ?: dist.description?.takeIf { it.isNotBlank() },
            synopsis = linux.appImage.synopsis?.takeIf { it.isNotBlank() },
            desktopEntries = desktopEntries,
            debDepends = linux.depends,
            debRecommends = linux.recommends,
            rpmDepends = linux.rpmRequires,
            pacmanDepends = linux.pacmanDepends,
            afterInstallPath = ctx.linuxAfterInstall?.absolutePath,
            afterRemovePath = ctx.linuxAfterRemove?.absolutePath,
            fpmArgs = fpmArgs,
            snap =
                EbSnapSpec(
                    confinementId = linux.snap.confinement.id,
                    title = dist.appName?.takeIf { it.isNotBlank() },
                    gradeId = linux.snap.grade.id,
                    summary = linux.snap.summary?.takeIf { it.isNotBlank() },
                    base = linux.snap.base?.takeIf { it.isNotBlank() },
                    autoStart = linux.snap.autoStart,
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
                    licensePath =
                        if (ctx.targetFormat == TargetFormat.Flatpak) {
                            linux.flatpak.license?.takeIf { it.isNotBlank() }?.refPath(ctx.projectDir)
                        } else {
                            null
                        },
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
                    token = secret(publish.github.token?.takeIf { it.isNotBlank() }),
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
                    useMultipleRangeRequest = publish.generic.useMultipleRangeRequest,
                ),
        )

    internal companion object {
        fun resolveCompressionLevel(
            dist: DistributionsConfig,
            format: TargetFormat,
        ): CompressionLevel? =
            when (format) {
                TargetFormat.AppImage -> dist.linux.appImage.compressionLevel ?: dist.compressionLevel
                TargetFormat.Portable -> dist.windows.portable.compressionLevel ?: dist.compressionLevel
                else -> dist.compressionLevel
            }

        private fun entryValue(
            entries: Map<String, String>,
            key: String,
        ): String? =
            entries.entries
                .firstOrNull { it.key.equals(key, ignoreCase = true) }
                ?.value
                ?.takeIf { it.isNotBlank() }

        private fun resolveRel(
            projectDir: File?,
            path: String,
        ): File = if (projectDir != null) resolvePath(projectDir, path) else File(path)
    }
}
