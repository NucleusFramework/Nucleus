@file:UseSerializers(
    CompressionLevelSerializer::class,
    SigningAlgorithmSerializer::class,
    DmgFormatSerializer::class,
    DmgContentTypeSerializer::class,
    SnapConfinementSerializer::class,
    SnapGradeSerializer::class,
    SnapCompressionSerializer::class,
    FlathubArchSerializer::class,
    PolkitAuthorizationSerializer::class,
)

package dev.nucleusframework.packaging

import dev.nucleusframework.desktop.application.dsl.CompressionLevel
import dev.nucleusframework.desktop.application.dsl.DmgContentType
import dev.nucleusframework.desktop.application.dsl.DmgFormat
import dev.nucleusframework.desktop.application.dsl.FlathubArch
import dev.nucleusframework.desktop.application.dsl.PolkitAuthorization
import dev.nucleusframework.desktop.application.dsl.SigningAlgorithm
import dev.nucleusframework.desktop.application.dsl.SnapCompression
import dev.nucleusframework.desktop.application.dsl.SnapConfinement
import dev.nucleusframework.desktop.application.dsl.SnapGrade
import kotlinx.serialization.Serializable
import kotlinx.serialization.UseSerializers

/** File type association registered by installers across platforms. */
@ExperimentalNucleusPackagingApi
@Serializable
public data class FileAssociationConfig(
    val mimeType: String,
    val extension: String,
    val description: String = "",
    val iconFile: String? = null,
)

/** Custom URL scheme registered by installers (e.g. `myapp://`). */
@ExperimentalNucleusPackagingApi
@Serializable
public data class UrlProtocolConfig(
    val name: String,
    val schemes: List<String>,
)

/** macOS code signing configuration. */
@ExperimentalNucleusPackagingApi
@Serializable
public data class MacOSSigningConfig(
    val sign: Boolean = false,
    val identity: String? = null,
    val keychain: String? = null,
    val prefix: String? = null,
    val teamId: String? = null,
)

/** macOS notarization credentials for `xcrun notarytool`. */
@ExperimentalNucleusPackagingApi
@Serializable
public data class MacOSNotarizationConfig(
    val appleID: String? = null,
    val password: String? = null,
    val teamID: String? = null,
    val apiKeyFile: String? = null,
    val apiKeyId: String? = null,
    val apiIssuer: String? = null,
    val keychainProfile: String? = null,
    val keychainPath: String? = null,
)

/** macOS DMG content item placement. */
@ExperimentalNucleusPackagingApi
@Serializable
public data class DmgContentEntryConfig(
    val x: Int,
    val y: Int,
    val type: DmgContentType = DmgContentType.File,
    val path: String? = null,
    val name: String? = null,
)

/** macOS DMG window size and position. */
@ExperimentalNucleusPackagingApi
@Serializable
public data class DmgWindowConfig(
    val x: Int? = null,
    val y: Int? = null,
    val width: Int = 540,
    val height: Int = 380,
)

/** macOS DMG packaging settings. */
@ExperimentalNucleusPackagingApi
@Serializable
public data class DmgConfig(
    val title: String? = null,
    val background: String? = null,
    val backgroundColor: String? = null,
    val iconSize: Int = 80,
    val iconTextSize: Int = 12,
    val format: DmgFormat = DmgFormat.UDZO,
    val internetEnabled: Boolean = false,
    val sign: Boolean = false,
    val window: DmgWindowConfig = DmgWindowConfig(),
    val contents: List<DmgContentEntryConfig> = emptyList(),
)

/** macOS PKG installer settings (App Store sandboxed vs Developer ID). */
@ExperimentalNucleusPackagingApi
@Serializable
public data class PkgConfig(
    val appStore: Boolean = true,
    val identity: String? = null,
    val installLocation: String = "/Applications",
    val allowAnywhere: Boolean = false,
    val allowCurrentUserHome: Boolean = false,
    val allowRootDirectory: Boolean = true,
    val preInstallScript: String? = null,
    val postInstallScript: String? = null,
)

/** macOS LaunchAgent plist entry embedded in `Contents/Library/LaunchAgents/`. */
@ExperimentalNucleusPackagingApi
@Serializable
public data class LaunchAgentConfig(
    val label: String,
    val programArguments: List<String> = emptyList(),
    val runAtLoad: Boolean = false,
    val keepAlive: Boolean = false,
    val startInterval: Int? = null,
    val environmentVariables: Map<String, String> = emptyMap(),
)

/** macOS App Extension (`.appex`) embedded in `Contents/PlugIns/`. */
@ExperimentalNucleusPackagingApi
@Serializable
public data class MacAppExtensionConfig(
    val path: String,
    val entitlementsFile: String? = null,
    val provisioningProfile: String? = null,
)

/** macOS WidgetKit extension configuration. */
@ExperimentalNucleusPackagingApi
@Serializable
public data class MacWidgetsConfig(
    val enabled: Boolean = false,
    val bundleIdSuffix: String = "widgets",
    val appGroupId: String? = null,
    val entitlementsFile: String? = null,
    val provisioningProfile: String? = null,
)

/** Complete macOS platform settings. */
@ExperimentalNucleusPackagingApi
@Serializable
public data class MacOSConfig(
    val packageName: String? = null,
    val bundleName: String? = null,
    val bundleID: String? = null,
    val packageVersion: String? = null,
    val packageBuildVersion: String? = null,
    val dmgPackageVersion: String? = null,
    val dmgPackageBuildVersion: String? = null,
    val appCategory: String? = null,
    val minimumSystemVersion: String? = null,
    val installationPath: String? = null,
    val dockName: String? = null,
    val iconFile: String? = null,
    val layeredIconDir: String? = null,
    val entitlementsFile: String? = null,
    val runtimeEntitlementsFile: String? = null,
    val provisioningProfile: String? = null,
    val runtimeProvisioningProfile: String? = null,
    val extraPlistKeysRawXml: String? = null,
    val infoPlistLocalizationsDir: String? = null,
    val infoPlistLocalizedStrings: Map<String, String> = emptyMap(),
    val macOsSdkVersion: String? = "26.0",
    val storeKitConfiguration: String? = null,
    val signing: MacOSSigningConfig = MacOSSigningConfig(),
    val notarization: MacOSNotarizationConfig = MacOSNotarizationConfig(),
    val dmg: DmgConfig = DmgConfig(),
    val pkg: PkgConfig = PkgConfig(),
    val launchAgents: List<LaunchAgentConfig> = emptyList(),
    val appExtensions: List<MacAppExtensionConfig> = emptyList(),
    val widgets: MacWidgetsConfig = MacWidgetsConfig(),
    val fileAssociations: List<FileAssociationConfig> = emptyList(),
    val urlProtocols: List<UrlProtocolConfig> = emptyList(),
)

/** Windows Authenticode & Azure Artifact Signing settings. */
@ExperimentalNucleusPackagingApi
@Serializable
public data class WindowsSigningConfig(
    val enabled: Boolean = false,
    val certificateFile: String? = null,
    val certificatePassword: String? = null,
    val certificateSha1: String? = null,
    val certificateSubjectName: String? = null,
    val timestampServer: String = "http://timestamp.digicert.com",
    val algorithm: SigningAlgorithm = SigningAlgorithm.Sha256,
    val signNativeLibraries: Boolean = true,
    val azureEndpoint: String? = null,
    val azureCodeSigningAccountName: String? = null,
    val azureCertificateProfileName: String? = null,
    val azureTenantId: String? = null,
)

/** Windows NSIS installer configuration. */
@ExperimentalNucleusPackagingApi
@Serializable
public data class NsisConfig(
    val oneClick: Boolean = true,
    val perMachine: Boolean = false,
    val allowElevation: Boolean = true,
    val allowToChangeInstallationDirectory: Boolean = false,
    val createDesktopShortcut: Boolean = true,
    val createStartMenuShortcut: Boolean = true,
    val shortcutName: String? = null,
    val menuCategory: String? = null,
    val runAfterFinish: Boolean = true,
    val deleteAppDataOnUninstall: Boolean = false,
    val include: String? = null,
    val installerIcon: String? = null,
    val uninstallerIcon: String? = null,
    val installerHeaderIcon: String? = null,
    val installerSidebar: String? = null,
    val license: String? = null,
    val hotUpdate: Boolean = true,
)

/** Windows MSI installer configuration. */
@ExperimentalNucleusPackagingApi
@Serializable
public data class MsiConfig(
    val oneClick: Boolean = true,
    val perMachine: Boolean = false,
    val createDesktopShortcut: Boolean = true,
    val createStartMenuShortcut: Boolean = true,
    val shortcutName: String? = null,
    val menuCategory: String? = null,
    val runAfterFinish: Boolean = true,
    val upgradeCode: String? = null,
)

/** Windows AppX / MSIX Microsoft Store packaging configuration. */
@ExperimentalNucleusPackagingApi
@Serializable
public data class AppXConfig(
    val applicationId: String? = null,
    val publisher: String? = null,
    val publisherDisplayName: String? = null,
    val identityName: String? = null,
    val displayName: String? = null,
    val backgroundColor: String = "transparent",
    val languages: List<String> = emptyList(),
    val addAutoLaunchExtension: Boolean = false,
    val startupTaskId: String? = null,
    val setBuildNumber: Boolean = false,
    val storeLogo: String? = null,
    val square44x44Logo: String? = null,
    val square150x150Logo: String? = null,
    val wide310x150Logo: String? = null,
)

/** Windows Portable executable configuration. */
@ExperimentalNucleusPackagingApi
@Serializable
public data class PortableConfig(
    val splashImage: String? = null,
    val unpackDirName: String? = null,
    val requestExecutionLevel: String = "user",
    val compressionLevel: CompressionLevel? = null,
)

/** Windows 11 Widgets Board COM provider configuration. */
@ExperimentalNucleusPackagingApi
@Serializable
public data class WindowsWidgetsConfig(
    val enabled: Boolean = false,
    val clsid: String? = null,
    val providerName: String? = null,
    val definitions: List<WindowsWidgetDefinitionConfig> = emptyList(),
)

/** Single Windows widget declaration inside [WindowsWidgetsConfig]. */
@ExperimentalNucleusPackagingApi
@Serializable
public data class WindowsWidgetDefinitionConfig(
    val id: String,
    val displayName: String,
    val description: String = "",
    val screenshotPath: String? = null,
    val sizes: List<String> = listOf("medium"),
)

/** Complete Windows platform settings. */
@ExperimentalNucleusPackagingApi
@Serializable
public data class WindowsConfig(
    val packageName: String? = null,
    val packageVersion: String? = null,
    val msiPackageVersion: String? = null,
    val exePackageVersion: String? = null,
    val iconFile: String? = null,
    val console: Boolean = false,
    val dirChooser: Boolean = true,
    val perUserInstall: Boolean = true,
    val menu: Boolean = false,
    val menuGroup: String? = null,
    val shortcut: Boolean = false,
    val desktopShortcut: Boolean = true,
    val upgradeUuid: String? = null,
    val cRuntimeDlls: List<String> = emptyList(),
    val signing: WindowsSigningConfig = WindowsSigningConfig(),
    val nsis: NsisConfig = NsisConfig(),
    val msi: MsiConfig = MsiConfig(),
    val appx: AppXConfig = AppXConfig(),
    val portable: PortableConfig = PortableConfig(),
    val widgets: WindowsWidgetsConfig = WindowsWidgetsConfig(),
    val fileAssociations: List<FileAssociationConfig> = emptyList(),
    val urlProtocols: List<UrlProtocolConfig> = emptyList(),
)

/** Linux GPG / package signing configuration. */
@ExperimentalNucleusPackagingApi
@Serializable
public data class LinuxSigningConfig(
    val enabled: Boolean = false,
    val keyId: String? = null,
    val privateKeyFile: String? = null,
    val passphrase: String? = null,
    val signDeb: Boolean = true,
    val signRpm: Boolean = true,
    val signAppImage: Boolean = true,
)

/** Linux AppImage packaging settings. */
@ExperimentalNucleusPackagingApi
@Serializable
public data class AppImageConfig(
    val category: String? = null,
    val synopsis: String? = null,
    val compressionLevel: CompressionLevel? = null,
)

/** Linux Flatpak packaging settings. */
@ExperimentalNucleusPackagingApi
@Serializable
public data class FlatpakConfig(
    val runtime: String = "org.freedesktop.Platform",
    val runtimeVersion: String = "24.08",
    val sdk: String = "org.freedesktop.Sdk",
    val base: String? = null,
    val baseVersion: String? = null,
    val branch: String = "master",
    val finishArgs: List<String> =
        listOf(
            "--share=ipc",
            "--socket=x11",
            "--socket=wayland",
            "--device=dri",
            "--share=network",
        ),
    val license: String? = null,
    val appId: String? = null,
)

/** Flathub screenshot metadata entry. */
@ExperimentalNucleusPackagingApi
@Serializable
public data class FlathubScreenshotConfig(
    val url: String,
    val caption: String? = null,
    val default: Boolean = false,
)

/** Flathub repository generation settings (`linux.flathub`). */
@ExperimentalNucleusPackagingApi
@Serializable
public data class FlathubConfig(
    val enabled: Boolean = false,
    val appId: String? = null,
    val summary: String? = null,
    val description: String? = null,
    val projectLicense: String? = null,
    val developerId: String? = null,
    val developerName: String? = null,
    val homepage: String? = null,
    val bugtrackerUrl: String? = null,
    val vcsBrowserUrl: String? = null,
    val categories: List<String> = emptyList(),
    val keywords: List<String> = emptyList(),
    val brandingLight: String? = null,
    val brandingDark: String? = null,
    val screenshots: List<FlathubScreenshotConfig> = emptyList(),
    val runtime: String = "org.freedesktop.Platform",
    val runtimeVersion: String = "24.08",
    val sdk: String = "org.freedesktop.Sdk",
    val finishArgs: List<String> =
        listOf(
            "--share=ipc",
            "--socket=fallback-x11",
            "--socket=wayland",
            "--device=dri",
            "--share=network",
        ),
    val arches: List<FlathubArch> = listOf(FlathubArch.X86_64, FlathubArch.AARCH64),
    val archiveUrl: String? = null,
    val outputDir: String? = null,
    val releaseDate: String? = null,
    val version: String? = null,
)

/** Linux Snap packaging settings. */
@ExperimentalNucleusPackagingApi
@Serializable
public data class SnapConfig(
    val summary: String? = null,
    val grade: SnapGrade = SnapGrade.Stable,
    val confinement: SnapConfinement = SnapConfinement.Strict,
    val compression: SnapCompression? = null,
    val plugs: List<String> = listOf("desktop", "desktop-legacy", "home", "x11", "wayland", "network", "opengl"),
    val stagePackages: List<String> = emptyList(),
)

/** Linux Polkit action definition (`linux.polkitActions`). */
@ExperimentalNucleusPackagingApi
@Serializable
public data class PolkitActionConfig(
    val id: String,
    val message: String,
    val description: String? = null,
    val allowAny: PolkitAuthorization = PolkitAuthorization.No,
    val allowInactive: PolkitAuthorization = PolkitAuthorization.No,
    val allowActive: PolkitAuthorization = PolkitAuthorization.AuthSelfKeep,
)

/** Complete Linux platform settings. */
@ExperimentalNucleusPackagingApi
@Serializable
public data class LinuxConfig(
    val packageName: String? = null,
    val packageVersion: String? = null,
    val debPackageVersion: String? = null,
    val rpmPackageVersion: String? = null,
    val appCategory: String = "Utility",
    val debMaintainer: String? = null,
    val menuGroup: String? = null,
    val appRelease: String? = null,
    val iconFile: String? = null,
    val shortcut: Boolean = true,
    val startupWMClass: String? = null,
    val desktopEntryName: String? = null,
    val afterInstall: String? = null,
    val afterRemove: String? = null,
    val beforeInstall: String? = null,
    val beforeRemove: String? = null,
    val depends: List<String> = emptyList(),
    val recommends: List<String> = emptyList(),
    val signing: LinuxSigningConfig = LinuxSigningConfig(),
    val appImage: AppImageConfig = AppImageConfig(),
    val flatpak: FlatpakConfig = FlatpakConfig(),
    val flathub: FlathubConfig = FlathubConfig(),
    val snap: SnapConfig = SnapConfig(),
    val polkitActions: List<PolkitActionConfig> = emptyList(),
    val fileAssociations: List<FileAssociationConfig> = emptyList(),
    val urlProtocols: List<UrlProtocolConfig> = emptyList(),
)
