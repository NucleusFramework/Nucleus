package dev.nucleusframework.desktop.application.internal.electronbuilder

import dev.nucleusframework.desktop.application.dsl.TargetFormat
import dev.nucleusframework.internal.utils.Arch

/**
 * electron-builder `toolsets.appimage` version: `"1.0.3"` is the static type2-runtime
 * (build 20251108) patched for electron-builder#9598.
 */
internal const val APPIMAGE_TOOLSET_VERSION: String = "1.0.3"

/** Pure file association descriptor for `electron-builder.yml`. */
internal data class EbFileAssociationSpec(
    val extension: String,
    val description: String? = null,
    val mimeType: String? = null,
    val iconPath: String? = null,
)

/** Pure URL protocol descriptor for `electron-builder.yml`. */
internal data class EbProtocolSpec(
    val name: String,
    val schemes: List<String>,
)

/** Pure macOS DMG window coordinates/size descriptor. */
internal data class EbDmgWindowSpec(
    val x: Int? = null,
    val y: Int? = null,
    val width: Int? = null,
    val height: Int? = null,
)

/** Pure macOS DMG icon layout item descriptor. */
internal data class EbDmgContentSpec(
    val x: Int,
    val y: Int,
    val typeId: String? = null,
    val name: String? = null,
    val path: String? = null,
)

/** Pure macOS DMG section specification. */
internal data class EbDmgSpec(
    val backgroundPath: String? = null,
    val backgroundColor: String? = null,
    val badgeIconPath: String? = null,
    val iconPath: String? = null,
    val iconSize: Int? = null,
    val iconTextSize: Int? = null,
    val title: String? = null,
    val formatId: String? = null,
    val size: String? = null,
    val shrink: Boolean? = null,
    val internetEnabled: Boolean? = null,
    val window: EbDmgWindowSpec? = null,
    val contents: List<EbDmgContentSpec> = emptyList(),
)

/** Pure macOS PKG section specification. */
internal data class EbPkgSpec(
    val installLocation: String? = null,
    val signed: Boolean = false,
    val identity: String? = null,
    val scriptsDir: String? = null,
    val allowAnywhere: Boolean? = null,
    val allowCurrentUserHome: Boolean? = null,
    val allowRootDirectory: Boolean? = null,
)

/** Pure macOS platform section specification. */
internal data class EbMacSpec(
    val category: String? = null,
    val iconPath: String? = null,
    val minimumSystemVersion: String? = null,
    val signed: Boolean = false,
    val dmg: EbDmgSpec = EbDmgSpec(),
    val pkg: EbPkgSpec = EbPkgSpec(),
)

/** Pure Windows signing section specification. */
internal data class EbWindowsSigningSpec(
    val enabled: Boolean = false,
    val certificateFile: String? = null,
    val certificatePassword: String? = null,
    val certificateSha1: String? = null,
    val certificateSubjectName: String? = null,
    val timestampServer: String? = null,
    val algorithmId: String = "sha256",
    val azureTenantId: String? = null,
    val publisherName: String? = null,
    val azureEndpoint: String? = null,
    val azureCertificateProfileName: String? = null,
    val azureCodeSigningAccountName: String? = null,
)

/** Pure Windows NSIS / NSIS-Web section specification. */
internal data class EbNsisSpec(
    val oneClick: Boolean = true,
    val allowElevation: Boolean = true,
    val perMachine: Boolean = false,
    val allowToChangeInstallationDirectory: Boolean = false,
    val createDesktopShortcut: Boolean = true,
    val createStartMenuShortcut: Boolean = true,
    val runAfterFinish: Boolean = true,
    val menuCategory: String? = null,
    val shortcutName: String? = null,
    val deleteAppDataOnUninstall: Boolean = false,
    val installerIconPath: String? = null,
    val uninstallerIconPath: String? = null,
    val licensePath: String? = null,
    val includePath: String? = null,
    val scriptPath: String? = null,
    val installerHeaderPath: String? = null,
    val installerSidebarPath: String? = null,
    val multiLanguageInstaller: Boolean = false,
    val installerLanguages: List<String> = emptyList(),
)

/** Pure Windows MSI section specification. */
internal data class EbMsiSpec(
    val upgradeCode: String? = null,
    val perMachine: Boolean = false,
    val oneClick: Boolean = true,
    val runAfterFinish: Boolean = true,
    val createDesktopShortcut: Boolean = true,
    val createStartMenuShortcut: Boolean = true,
    val menuCategory: String? = null,
    val shortcutName: String? = null,
)

/** Pure Windows AppX / MSIX section specification. */
internal data class EbAppXSpec(
    val applicationId: String? = null,
    val displayName: String? = null,
    val identityName: String? = null,
    val publisher: String? = null,
    val publisherDisplayName: String? = null,
    val languages: List<String>? = null,
    val addAutoLaunchExtension: Boolean = false,
    val backgroundColor: String? = null,
    val showNameOnTiles: Boolean = false,
    val setBuildNumber: Boolean = false,
    val minVersion: String? = null,
    val maxVersionTested: String? = null,
    val capabilities: List<String>? = null,
    val customManifestPath: String? = null,
    val customExtensionsPath: String? = null,
)

/** Pure Windows Portable section specification. */
internal data class EbPortableSpec(
    val splashImage: String? = null,
    val unpackDirName: String? = null,
    val requestExecutionLevel: String? = null,
)

/** Pure Windows platform section specification. */
internal data class EbWindowsSpec(
    val executableName: String? = null,
    val iconPath: String? = null,
    val signing: EbWindowsSigningSpec = EbWindowsSigningSpec(),
    val nsis: EbNsisSpec = EbNsisSpec(),
    val msi: EbMsiSpec = EbMsiSpec(),
    val appx: EbAppXSpec = EbAppXSpec(),
    val portable: EbPortableSpec = EbPortableSpec(),
)

/** Pure Linux Snap section specification. */
internal data class EbSnapSpec(
    val confinementId: String = "strict",
    val title: String? = null,
    val gradeId: String = "stable",
    val summary: String? = null,
    val base: String? = null,
    val autoStart: Boolean = false,
    val compressionId: String? = null,
    val plugs: List<String> = emptyList(),
    val stagePackages: List<String> = emptyList(),
)

/** Pure Linux Flatpak section specification. */
internal data class EbFlatpakSpec(
    val runtime: String = "org.freedesktop.Platform",
    val runtimeVersion: String = "24.08",
    val sdk: String = "org.freedesktop.Sdk",
    val branch: String = "master",
    val licensePath: String? = null,
    val finishArgs: List<String> = emptyList(),
)

/** Pure Linux platform section specification. */
internal data class EbLinuxSpec(
    val executableName: String? = null,
    val iconPath: String? = null,
    val category: String? = null,
    val maintainer: String? = null,
    val vendor: String? = null,
    val description: String? = null,
    val synopsis: String? = null,
    val desktopEntries: Map<String, String> = emptyMap(),
    val debDepends: List<String> = emptyList(),
    val debRecommends: List<String> = emptyList(),
    val rpmDepends: List<String> = emptyList(),
    val pacmanDepends: List<String> = emptyList(),
    val afterInstallPath: String? = null,
    val afterRemovePath: String? = null,
    val fpmArgs: List<String> = emptyList(),
    val snap: EbSnapSpec = EbSnapSpec(),
    val flatpak: EbFlatpakSpec = EbFlatpakSpec(),
)

/** Pure GitHub publish provider specification. */
internal data class EbGitHubPublishSpec(
    val enabled: Boolean = false,
    val owner: String? = null,
    val repo: String? = null,
    val token: String? = null,
    val channelId: String = "latest",
    val releaseTypeId: String = "draft",
)

/** Pure S3 publish provider specification. */
internal data class EbS3PublishSpec(
    val enabled: Boolean = false,
    val bucket: String? = null,
    val region: String? = null,
    val path: String? = null,
    val acl: String? = null,
)

/** Pure generic HTTP publish provider specification. */
internal data class EbGenericPublishSpec(
    val enabled: Boolean = false,
    val url: String? = null,
    val channelId: String = "latest",
    val useMultipleRangeRequest: Boolean = true,
)

/** Combined publish providers specification. */
internal data class EbPublishSpec(
    val github: EbGitHubPublishSpec = EbGitHubPublishSpec(),
    val s3: EbS3PublishSpec = EbS3PublishSpec(),
    val generic: EbGenericPublishSpec = EbGenericPublishSpec(),
)

/**
 * Complete build-system-agnostic specification used by [CoreElectronBuilderConfigGenerator]
 * to render an `electron-builder.yml` file.
 */
internal data class ElectronBuilderSpec(
    val targetFormat: TargetFormat,
    val targetArch: Arch,
    val productName: String,
    val appId: String? = null,
    val copyright: String? = null,
    val homepage: String? = null,
    val compressionId: String? = null,
    val artifactName: String,
    val fileAssociations: List<EbFileAssociationSpec> = emptyList(),
    val protocols: List<EbProtocolSpec> = emptyList(),
    val mac: EbMacSpec = EbMacSpec(),
    val windows: EbWindowsSpec = EbWindowsSpec(),
    val linux: EbLinuxSpec = EbLinuxSpec(),
    val publish: EbPublishSpec = EbPublishSpec(),
)
