/*
 * Copyright 2020-2022 JetBrains s.r.o. and respective authors and developers.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

package dev.nucleusframework.desktop.application.internal.electronbuilder

import dev.nucleusframework.desktop.application.dsl.AppXSettings
import dev.nucleusframework.desktop.application.dsl.CompressionLevel
import dev.nucleusframework.desktop.application.dsl.DmgSettings
import dev.nucleusframework.desktop.application.dsl.JvmApplicationDistributions
import dev.nucleusframework.desktop.application.dsl.JvmMacOSPlatformSettings
import dev.nucleusframework.desktop.application.dsl.NsisSettings
import dev.nucleusframework.desktop.application.dsl.PublishSettings
import dev.nucleusframework.desktop.application.dsl.TargetFormat
import dev.nucleusframework.desktop.application.internal.MacPkgScripts
import dev.nucleusframework.desktop.application.internal.validation.stripAppleCertificatePrefix
import dev.nucleusframework.internal.utils.Arch
import dev.nucleusframework.internal.utils.OS
import org.gradle.api.file.RegularFileProperty
import java.io.File

/**
 * Effective electron-builder compression for [targetFormat].
 *
 * Format-local overrides ([AppImageSettings.compressionLevel], [PortableSettings.compressionLevel])
 * win over the root [JvmApplicationDistributions.compressionLevel].
 */
internal fun resolveCompressionLevel(
    distributions: JvmApplicationDistributions,
    targetFormat: TargetFormat,
): CompressionLevel? =
    when (targetFormat) {
        TargetFormat.AppImage ->
            distributions.linux.appImage.compressionLevel ?: distributions.compressionLevel
        TargetFormat.Portable ->
            distributions.windows.portable.compressionLevel ?: distributions.compressionLevel
        else -> distributions.compressionLevel
    }

/**
 * Generates an electron-builder YAML configuration from the Gradle DSL settings by mapping
 * [JvmApplicationDistributions] into `:core`'s [ElectronBuilderSpec] and delegating rendering
 * to [CoreElectronBuilderConfigGenerator].
 *
 * Every file the config points at is recorded in [referencedFiles], so the package task can make
 * their content an input. With [redactSecrets], credentials are replaced by a placeholder.
 */
@Suppress("TooManyFunctions")
internal class ElectronBuilderConfigGenerator(
    private val redactSecrets: Boolean = false,
) {
    private val recordedFiles = linkedSetOf<File>()

    /** The files referenced by the configs generated so far. */
    val referencedFiles: Set<File> get() = recordedFiles

    private fun File?.ref(): String? = this?.also { recordedFiles += it }?.absolutePath

    private fun RegularFileProperty.ref(): String? = orNull?.asFile.ref()

    private fun secret(value: String?): String? = if (redactSecrets && value != null) REDACTED else value

    /** Generates the electron-builder config YAML content. */
    @Suppress("LongParameterList")
    fun generateConfig(
        distributions: JvmApplicationDistributions,
        targetFormat: TargetFormat,
        @Suppress("unused") appImageDir: File,
        targetArch: Arch,
        startupWMClass: String? = null,
        linuxIconOverride: File? = null,
        windowsIconOverride: File? = null,
        linuxAfterInstallTemplate: File? = null,
        linuxAfterRemoveTemplate: File? = null,
        executableName: String? = null,
        dmgBackgroundOverride: File? = null,
        dmgWindowOverride: DmgWindowOverride? = null,
        nsisInclude: File? = null,
        macBundleName: String? = null,
        appxManifest: AppXManifestFiles? = null,
    ): String {
        val targetOS = targetFormat.targetOS
        val resolvedProductName =
            macBundleName?.takeIf { targetOS == OS.MacOS && it.isNotBlank() }
                ?: (if (targetOS == OS.Linux) executableName else null)
                ?: distributions.appName ?: distributions.packageName ?: executableName
                ?: error(
                    "No appName, packageName, or executableName available for electron-builder config",
                )
        val appId =
            if (targetOS == OS.MacOS) {
                distributions.macOS.bundleID?.takeIf { it.isNotBlank() }
                    ?: distributions.packageName?.let { "com.app.$it" }
            } else {
                distributions.packageName?.let { "com.app.$it" }
            }

        val spec =
            ElectronBuilderSpec(
                targetFormat = targetFormat,
                targetArch = targetArch,
                productName = resolvedProductName,
                appId = appId,
                copyright = distributions.copyright,
                homepage = distributions.homepage,
                compressionId = resolveCompressionLevel(distributions, targetFormat)?.id,
                artifactName = distributions.artifactName,
                fileAssociations = toFileAssociationSpecs(distributions, targetFormat),
                protocols = distributions.protocols.map { EbProtocolSpec(it.name, it.schemes.toList()) },
                mac =
                    if (targetOS == OS.MacOS) {
                        toMacSpec(distributions, targetFormat, dmgBackgroundOverride, dmgWindowOverride)
                    } else {
                        EbMacSpec()
                    },
                windows =
                    if (targetOS == OS.Windows) {
                        toWindowsSpec(
                            distributions,
                            targetFormat,
                            windowsIconOverride,
                            executableName,
                            nsisInclude,
                            appxManifest,
                        )
                    } else {
                        EbWindowsSpec()
                    },
                linux =
                    if (targetOS == OS.Linux) {
                        toLinuxSpec(
                            distributions,
                            targetFormat,
                            startupWMClass,
                            linuxIconOverride,
                            linuxAfterInstallTemplate,
                            linuxAfterRemoveTemplate,
                            executableName,
                        )
                    } else {
                        EbLinuxSpec()
                    },
                publish = toPublishSpec(distributions.publish),
            )
        return CoreElectronBuilderConfigGenerator.generate(spec)
    }

    internal fun generateMacConfig(
        yaml: StringBuilder,
        distributions: JvmApplicationDistributions,
        targetFormat: TargetFormat,
        targetArch: Arch,
        dmgBackgroundOverride: File? = null,
        windowOverride: DmgWindowOverride? = null,
    ) = CoreElectronBuilderConfigGenerator.renderMacSection(
        yaml,
        toMacSpec(distributions, targetFormat, dmgBackgroundOverride, windowOverride),
        targetFormat,
        targetArch,
    )

    data class DmgWindowOverride(
        val width: Int,
        val height: Int,
    )

    @Suppress("LongParameterList")
    internal fun generateWindowsConfig(
        yaml: StringBuilder,
        distributions: JvmApplicationDistributions,
        targetFormat: TargetFormat,
        targetArch: Arch,
        windowsIconOverride: File?,
        executableName: String?,
        nsisInclude: File?,
        appxManifest: AppXManifestFiles? = null,
    ) = CoreElectronBuilderConfigGenerator.renderWindowsSection(
        yaml,
        toWindowsSpec(
            distributions,
            targetFormat,
            windowsIconOverride,
            executableName,
            nsisInclude,
            appxManifest,
        ),
        targetFormat,
        targetArch,
    )

    @Suppress("LongParameterList")
    internal fun generateLinuxConfig(
        yaml: StringBuilder,
        distributions: JvmApplicationDistributions,
        targetFormat: TargetFormat,
        targetArch: Arch,
        startupWMClass: String?,
        linuxIconOverride: File?,
        linuxAfterInstallTemplate: File?,
        linuxAfterRemoveTemplate: File?,
        executableName: String?,
    ) = CoreElectronBuilderConfigGenerator.renderLinuxSection(
        yaml,
        toLinuxSpec(
            distributions,
            targetFormat,
            startupWMClass,
            linuxIconOverride,
            linuxAfterInstallTemplate,
            linuxAfterRemoveTemplate,
            executableName,
        ),
        targetFormat,
        targetArch,
    )

    internal fun generatePublishConfig(
        yaml: StringBuilder,
        publish: PublishSettings,
    ) = CoreElectronBuilderConfigGenerator.renderPublishSection(yaml, toPublishSpec(publish))

    private fun toFileAssociationSpecs(
        distributions: JvmApplicationDistributions,
        targetFormat: TargetFormat,
    ): List<EbFileAssociationSpec> {
        val associations =
            when (targetFormat) {
                TargetFormat.Exe,
                TargetFormat.Nsis,
                TargetFormat.NsisWeb,
                TargetFormat.Msi,
                TargetFormat.AppX,
                -> distributions.windows.fileAssociations
                TargetFormat.Dmg,
                TargetFormat.Pkg,
                -> distributions.macOS.fileAssociations
                else -> emptySet()
            }
        return associations.map { association ->
            EbFileAssociationSpec(
                extension = association.extension,
                description = association.description,
                iconPath = association.iconFile.ref(),
            )
        }
    }

    private fun toMacSpec(
        distributions: JvmApplicationDistributions,
        targetFormat: TargetFormat,
        dmgBackgroundOverride: File?,
        windowOverride: DmgWindowOverride?,
    ): EbMacSpec {
        val mac = distributions.macOS
        val signed = mac.signing.sign.orNull == true
        return EbMacSpec(
            category = mac.appCategory,
            iconPath = mac.iconFile.ref(),
            minimumSystemVersion = mac.minimumSystemVersion,
            signed = signed,
            dmg =
                if (targetFormat == TargetFormat.Dmg) {
                    toDmgSpec(mac.dmg, dmgBackgroundOverride, windowOverride)
                } else {
                    EbDmgSpec()
                },
            pkg =
                EbPkgSpec(
                    installLocation = mac.installationPath,
                    signed = signed,
                    identity = if (signed) resolveInstallerIdentity(mac) else null,
                    scriptsDir = if (mac.pkg.hasScripts) MacPkgScripts.SCRIPTS_DIR else null,
                ),
        )
    }

    private fun toDmgSpec(
        dmg: DmgSettings,
        dmgBackgroundOverride: File?,
        windowOverride: DmgWindowOverride?,
    ): EbDmgSpec {
        val w = dmg.window
        val hasWindow = w.x != null || w.y != null || w.width != null || w.height != null || windowOverride != null
        return EbDmgSpec(
            backgroundPath = dmgBackgroundOverride?.absolutePath ?: dmg.background.ref(),
            backgroundColor = dmg.backgroundColor,
            badgeIconPath = dmg.badgeIcon.ref(),
            iconPath = dmg.icon.ref(),
            iconSize = dmg.iconSize,
            iconTextSize = dmg.iconTextSize,
            title = dmg.title,
            formatId = dmg.format?.id,
            size = dmg.size,
            shrink = dmg.shrink,
            window =
                if (hasWindow) {
                    EbDmgWindowSpec(
                        x = w.x,
                        y = w.y,
                        width = windowOverride?.width ?: w.width,
                        height = windowOverride?.height ?: w.height,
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
                        name = entry.name,
                        path = entry.path,
                    )
                },
        )
    }

    @Suppress("LongParameterList")
    private fun toWindowsSpec(
        distributions: JvmApplicationDistributions,
        targetFormat: TargetFormat,
        windowsIconOverride: File?,
        executableName: String?,
        nsisInclude: File?,
        appxManifest: AppXManifestFiles?,
    ): EbWindowsSpec {
        val win = distributions.windows
        val windowsIcon = win.iconFile.orNull?.asFile ?: windowsIconOverride
        val signing = win.signing
        @Suppress("DEPRECATION")
        val msiPerMachine = win.msi.explicitPerMachine ?: !win.perUserInstall
        return EbWindowsSpec(
            executableName = executableName,
            iconPath = windowsIcon.ref(),
            signing =
                if (signing.enabled) {
                    EbWindowsSigningSpec(
                        enabled = true,
                        certificateFile = signing.certificateFile.ref(),
                        certificatePassword = secret(signing.certificatePassword),
                        certificateSha1 = signing.certificateSha1,
                        certificateSubjectName = signing.certificateSubjectName,
                        timestampServer = signing.timestampServer,
                        algorithmId = signing.algorithm.id,
                        azureTenantId = signing.azureTenantId,
                        publisherName = signing.publisherName ?: distributions.vendor,
                        azureEndpoint = signing.azureEndpoint,
                        azureCertificateProfileName = signing.azureCertificateProfileName,
                        azureCodeSigningAccountName = signing.azureCodeSigningAccountName,
                    )
                } else {
                    EbWindowsSigningSpec()
                },
            nsis =
                if (targetFormat in setOf(TargetFormat.Nsis, TargetFormat.Exe, TargetFormat.NsisWeb)) {
                    toNsisSpec(win.nsis, nsisInclude, win.menuGroup)
                } else {
                    EbNsisSpec()
                },
            msi =
                EbMsiSpec(
                    upgradeCode = win.upgradeUuid,
                    perMachine = msiPerMachine,
                    oneClick = win.msi.oneClick,
                    runAfterFinish = win.msi.runAfterFinish,
                    createDesktopShortcut = win.msi.createDesktopShortcut,
                    createStartMenuShortcut = win.msi.createStartMenuShortcut,
                    menuCategory = win.msi.menuCategory ?: win.menuGroup,
                    shortcutName = win.msi.shortcutName,
                ),
            appx =
                if (targetFormat == TargetFormat.AppX) {
                    toAppXSpec(win.appx, appxManifest)
                } else {
                    EbAppXSpec()
                },
        )
    }

    private fun toNsisSpec(
        nsis: NsisSettings,
        nsisInclude: File?,
        menuCategoryDefault: String?,
    ): EbNsisSpec =
        EbNsisSpec(
            oneClick = nsis.oneClick,
            allowElevation = nsis.allowElevation,
            perMachine = nsis.perMachine,
            allowToChangeInstallationDirectory = nsis.allowToChangeInstallationDirectory,
            createDesktopShortcut = nsis.createDesktopShortcut,
            createStartMenuShortcut = nsis.createStartMenuShortcut,
            runAfterFinish = nsis.runAfterFinish,
            menuCategory = nsis.menuCategory ?: menuCategoryDefault,
            shortcutName = nsis.shortcutName,
            deleteAppDataOnUninstall = nsis.deleteAppDataOnUninstall,
            installerIconPath = nsis.installerIcon.ref(),
            uninstallerIconPath = nsis.uninstallerIcon.ref(),
            licensePath = nsis.license.ref(),
            includePath = nsisInclude?.absolutePath ?: nsis.includeScript.ref(),
            scriptPath = nsis.script.ref(),
            installerHeaderPath = nsis.installerHeader.ref(),
            installerSidebarPath = nsis.installerSidebar.ref(),
            multiLanguageInstaller = nsis.multiLanguageInstaller,
            installerLanguages = nsis.installerLanguages.toList(),
        )

    private fun toAppXSpec(
        appx: AppXSettings,
        manifest: AppXManifestFiles?,
    ): EbAppXSpec =
        EbAppXSpec(
            applicationId = appx.applicationId,
            displayName = appx.displayName,
            identityName = appx.identityName,
            publisher = appx.publisher,
            publisherDisplayName = appx.publisherDisplayName,
            languages = appx.languages,
            addAutoLaunchExtension = appx.addAutoLaunchExtension,
            backgroundColor = appx.backgroundColor,
            showNameOnTiles = appx.showNameOnTiles,
            setBuildNumber = appx.setBuildNumber,
            minVersion = appx.minVersion,
            maxVersionTested = appx.maxVersionTested,
            capabilities = appx.capabilities,
            customManifestPath = appx.customManifest.ref() ?: manifest?.template.ref(),
            customExtensionsPath = manifest?.extensions.ref() ?: appx.customExtensions.ref(),
        )

    @Suppress("LongParameterList")
    private fun toLinuxSpec(
        distributions: JvmApplicationDistributions,
        targetFormat: TargetFormat,
        startupWMClass: String?,
        linuxIconOverride: File?,
        linuxAfterInstallTemplate: File?,
        linuxAfterRemoveTemplate: File?,
        executableName: String?,
    ): EbLinuxSpec {
        val linux = distributions.linux
        val linuxIcon = linuxIconOverride ?: linux.iconFile.orNull?.asFile
        val desktopEntries = linux.appImage.desktopEntries
        val resolvedEntries =
            CoreElectronBuilderConfigGenerator.buildLinuxDesktopEntries(
                explicitEntries = desktopEntries,
                appName = distributions.appName,
                startupWMClass = startupWMClass,
                fileAssociationMimeTypes = linux.fileAssociations.map { it.mimeType },
                protocolSchemes = distributions.protocols.flatMap { it.schemes },
            )
        val fpmTargets = setOf(TargetFormat.Deb, TargetFormat.Rpm, TargetFormat.Pacman)
        return EbLinuxSpec(
            executableName = executableName,
            iconPath = linuxIcon.ref(),
            category =
                desktopEntries.entryValue("Categories")
                    ?: linux.appCategory
                    ?: linux.menuGroup,
            maintainer = linux.debMaintainer,
            vendor = distributions.vendor,
            description = desktopEntries.entryValue("Comment") ?: distributions.description,
            desktopEntries = resolvedEntries,
            debDepends = linux.debDepends.toList(),
            rpmDepends = linux.rpmRequires.toList(),
            pacmanDepends = linux.pacmanDepends.toList(),
            afterInstallPath = linuxAfterInstallTemplate?.absolutePath,
            afterRemovePath = linuxAfterRemoveTemplate?.absolutePath,
            fpmArgs =
                if (targetFormat in fpmTargets) {
                    fpmArgs(distributions, rpmAutoAddDirectories = targetFormat == TargetFormat.Rpm)
                } else {
                    emptyList()
                },
            snap =
                EbSnapSpec(
                    confinementId = linux.snap.confinement.id,
                    title = distributions.appName?.takeIf { it.isNotBlank() },
                    gradeId = linux.snap.grade.id,
                    summary = linux.snap.summary,
                    base = linux.snap.base,
                    autoStart = linux.snap.autoStart,
                    compressionId = linux.snap.compression?.id,
                    plugs = linux.snap.plugs.map { it.id },
                ),
            flatpak =
                EbFlatpakSpec(
                    runtime = linux.flatpak.runtime,
                    runtimeVersion = linux.flatpak.runtimeVersion,
                    sdk = linux.flatpak.sdk,
                    branch = linux.flatpak.branch,
                    licensePath =
                        if (targetFormat == TargetFormat.Flatpak) linux.flatpak.license.ref() else null,
                    finishArgs = linux.flatpak.finishArgs.toList(),
                ),
        )
    }

    private fun toPublishSpec(publish: PublishSettings): EbPublishSpec =
        EbPublishSpec(
            github =
                EbGitHubPublishSpec(
                    enabled = publish.github.enabled,
                    owner = publish.github.owner,
                    repo = publish.github.repo,
                    token = secret(publish.github.token),
                    channelId = publish.github.channel.id,
                    releaseTypeId = publish.github.releaseType.id,
                ),
            s3 =
                EbS3PublishSpec(
                    enabled = publish.s3.enabled,
                    bucket = publish.s3.bucket,
                    region = publish.s3.region,
                    path = publish.s3.path,
                    acl = publish.s3.acl,
                ),
            generic =
                EbGenericPublishSpec(
                    enabled = publish.generic.enabled,
                    url = publish.generic.url,
                    channelId = publish.generic.channel.id,
                    useMultipleRangeRequest = publish.generic.useMultipleRangeRequest,
                ),
        )

    private fun resolveInstallerIdentity(macOS: JvmMacOSPlatformSettings): String? {
        if (macOS.pkg.appStore) return null
        return macOS.signing.identity.orNull
            ?.takeIf { it.isNotBlank() }
            ?.stripAppleCertificatePrefix()
    }

    private fun fpmArgs(
        distributions: JvmApplicationDistributions,
        rpmAutoAddDirectories: Boolean,
    ): List<String> {
        val args = mutableListOf<String>()
        if (rpmAutoAddDirectories) {
            args += "--rpm-auto-add-directories"
        }
        distributions.linux.beforeInstall.orNull
            ?.asFile
            ?.takeIf { it.isFile }
            ?.ref()
            ?.let {
                args += "--before-install"
                args += it
            }
        distributions.linux.beforeRemove.orNull
            ?.asFile
            ?.takeIf { it.isFile }
            ?.ref()
            ?.let {
                args += "--before-remove"
                args += it
            }
        distributions.linux.afterUpgrade.orNull
            ?.asFile
            ?.takeIf { it.isFile }
            ?.ref()
            ?.let {
                args += "--after-upgrade"
                args += it
            }
        distributions.linux.beforeUpgrade.orNull
            ?.asFile
            ?.takeIf { it.isFile }
            ?.ref()
            ?.let {
                args += "--before-upgrade"
                args += it
            }
        return args
    }

    private fun Map<String, String>.entryValue(key: String): String? =
        entries.firstOrNull { it.key.equals(key, ignoreCase = true) }?.value?.takeIf { it.isNotBlank() }

    private companion object {
        const val REDACTED = "<redacted>"
    }
}

/**
 * The AppX manifest files the task staged: the widgets template (`WindowsWidgetsPackaging`), and the
 * `<Extensions>` XML of widgets and app links (`AppXAppLinks`) followed by the user's own.
 */
internal class AppXManifestFiles(
    val template: File?,
    val extensions: File?,
)
