package dev.nucleusframework.desktop.application.internal

import dev.nucleusframework.desktop.application.dsl.DmgContentEntry
import dev.nucleusframework.desktop.application.dsl.JvmApplicationDistributions
import dev.nucleusframework.desktop.application.dsl.LaunchAgentDefinition
import dev.nucleusframework.desktop.application.dsl.WindowsPlatformSettings
import dev.nucleusframework.desktop.application.dsl.WindowsSigningSettings
import dev.nucleusframework.packaging.AppXConfig
import dev.nucleusframework.packaging.CalendarIntervalConfig
import dev.nucleusframework.packaging.DmgConfig
import dev.nucleusframework.packaging.DmgContentEntryConfig
import dev.nucleusframework.packaging.DmgWindowConfig
import dev.nucleusframework.packaging.LaunchAgentConfig
import dev.nucleusframework.packaging.MacAppExtensionConfig
import dev.nucleusframework.packaging.MacOSConfig
import dev.nucleusframework.packaging.MacOSNotarizationConfig
import dev.nucleusframework.packaging.MacOSSigningConfig
import dev.nucleusframework.packaging.MacWidgetDefinitionConfig
import dev.nucleusframework.packaging.MacWidgetsConfig
import dev.nucleusframework.packaging.MsiConfig
import dev.nucleusframework.packaging.NsisConfig
import dev.nucleusframework.packaging.PkgConfig
import dev.nucleusframework.packaging.PortableConfig
import dev.nucleusframework.packaging.UrlProtocolConfig
import dev.nucleusframework.packaging.WindowsConfig
import dev.nucleusframework.packaging.WindowsSigningConfig
import dev.nucleusframework.packaging.WindowsWidgetDefinitionConfig
import dev.nucleusframework.packaging.WindowsWidgetsConfig

internal fun JvmApplicationDistributions.toMacOSConfig(): MacOSConfig =
    MacOSConfig(
        packageName = macOS.packageName,
        bundleName = macOS.bundleName,
        bundleID = macOS.bundleID,
        packageVersion = macOS.packageVersion,
        packageBuildVersion = macOS.packageBuildVersion,
        dmgPackageVersion = macOS.dmgPackageVersion,
        dmgPackageBuildVersion = macOS.dmgPackageBuildVersion,
        pkgPackageVersion = macOS.pkgPackageVersion,
        pkgPackageBuildVersion = macOS.pkgPackageBuildVersion,
        appCategory = macOS.appCategory,
        minimumSystemVersion = macOS.minimumSystemVersion,
        installationPath = macOS.installationPath,
        dockName = macOS.dockName,
        setDockNameSameAsPackageName = macOS.setDockNameSameAsPackageName,
        iconFile = macOS.iconFile.orNull?.asFile?.absolutePath,
        layeredIconDir = macOS.layeredIconDir.orNull?.asFile?.absolutePath,
        entitlementsFile = macOS.entitlementsFile.orNull?.asFile?.absolutePath,
        runtimeEntitlementsFile = macOS.runtimeEntitlementsFile.orNull?.asFile?.absolutePath,
        provisioningProfile = macOS.provisioningProfile.orNull?.asFile?.absolutePath,
        runtimeProvisioningProfile = macOS.runtimeProvisioningProfile.orNull?.asFile?.absolutePath,
        extraPlistKeysRawXml = macOS.infoPlistSettings.extraKeysRawXml,
        infoPlistLocalizationsDir = macOS.infoPlistSettings.localizationsDir?.absolutePath,
        infoPlistLocalizedStrings = renderInfoPlistLocalizations(macOS.infoPlistSettings.localizedStrings),
        macOsSdkVersion = macOS.macOsSdkVersion,
        storeKitConfiguration = macOS.storeKitConfiguration.orNull?.asFile?.absolutePath,
        signing =
            MacOSSigningConfig(
                sign = macOS.signing.sign.getOrElse(false),
                identity = macOS.signing.identity.orNull,
                keychain = macOS.signing.keychain.orNull,
                prefix = macOS.signing.prefix.orNull,
            ),
        notarization =
            MacOSNotarizationConfig(
                appleID = macOS.notarization.appleID.orNull,
                password = macOS.notarization.password.orNull,
                teamID = macOS.notarization.teamID.orNull,
                apiKeyFile = macOS.notarization.apiKey.orNull,
                apiKeyId = macOS.notarization.apiKeyId.orNull,
                apiIssuer = macOS.notarization.apiIssuer.orNull,
                keychainProfile = macOS.notarization.keychainProfile.orNull,
                keychainPath = macOS.notarization.keychainPath.orNull,
            ),
        dmg = toDmgConfig(),
        pkg =
            PkgConfig(
                appStore = macOS.pkg.appStore,
                installLocation = macOS.installationPath,
                preInstallScript = macOS.pkg.preInstall.orNull?.asFile?.absolutePath,
                postInstallScript = macOS.pkg.postInstall.orNull?.asFile?.absolutePath,
            ),
        launchAgents = macOS.launchAgents.agents.map(LaunchAgentDefinition::toConfig),
        appExtensions = toMacAppExtensionConfigs(),
        widgets = toMacWidgetsConfig(),
        fileAssociations = macOS.fileAssociations.toFileAssociationConfigs(),
        urlProtocols = protocols.map { UrlProtocolConfig(it.name, it.schemes.toList()) },
    )

private fun JvmApplicationDistributions.toDmgConfig(): DmgConfig =
    DmgConfig(
        title = macOS.dmg.title,
        background = macOS.dmg.background.orNull?.asFile?.absolutePath,
        backgroundColor = macOS.dmg.backgroundColor,
        iconSize = macOS.dmg.iconSize,
        iconTextSize = macOS.dmg.iconTextSize,
        format = macOS.dmg.format,
        sign = macOS.dmg.sign,
        window =
            DmgWindowConfig(
                x = macOS.dmg.window.x,
                y = macOS.dmg.window.y,
                width = macOS.dmg.window.width,
                height = macOS.dmg.window.height,
            ),
        contents = macOS.dmg.contents.map(DmgContentEntry::toConfig),
        icon = macOS.dmg.icon.orNull?.asFile?.absolutePath,
        badgeIcon = macOS.dmg.badgeIcon.orNull?.asFile?.absolutePath,
        shrink = macOS.dmg.shrink,
        size = macOS.dmg.size,
    )

private fun JvmApplicationDistributions.toMacAppExtensionConfigs(): List<MacAppExtensionConfig> =
    macOS.appExtensions.extensions.mapNotNull { ext ->
        ext.appex?.let { appex ->
            MacAppExtensionConfig(
                path = appex.absolutePath,
                entitlementsFile = ext.entitlements?.absolutePath,
                provisioningProfile = ext.provisioningProfile?.absolutePath,
                name = ext.name,
            )
        }
    }

private fun JvmApplicationDistributions.toMacWidgetsConfig(): MacWidgetsConfig =
    MacWidgetsConfig(
        enabled = macOS.widgets.definitions.isNotEmpty(),
        appGroupId = macOS.widgets.appGroup,
        definitions =
            macOS.widgets.definitions.map { w ->
                MacWidgetDefinitionConfig(
                    kind = w.kind,
                    displayName = w.displayName,
                    description = w.description,
                    families = w.families.map { it.rawValue },
                )
            },
    )

private fun LaunchAgentDefinition.toConfig(): LaunchAgentConfig =
    LaunchAgentConfig(
        label = label,
        programArguments = programArguments.toList(),
        runAtLoad = runAtLoad,
        keepAlive = keepAlive,
        startInterval = startInterval,
        bundleProgram = bundleProgram,
        processType = processType,
        calendarIntervals =
            calendarIntervals.map { interval ->
                CalendarIntervalConfig(
                    month = interval.month,
                    day = interval.day,
                    weekday = interval.weekday,
                    hour = interval.hour,
                    minute = interval.minute,
                )
            },
    )

@Suppress("DEPRECATION")
internal fun WindowsPlatformSettings.toWindowsConfig(urlProtocols: List<UrlProtocolConfig>): WindowsConfig =
    WindowsConfig(
        packageName = packageName,
        packageVersion = packageVersion,
        msiPackageVersion = msiPackageVersion,
        exePackageVersion = exePackageVersion,
        iconFile = iconFile.orNull?.asFile?.absolutePath,
        console = console,
        dirChooser = dirChooser,
        perUserInstall = perUserInstall,
        menu = menu,
        menuGroup = menuGroup,
        shortcut = shortcut,
        upgradeUuid = upgradeUuid,
        bundleCRuntime = bundleCRuntime,
        cRuntimeDlls = if (bundleCRuntime) MsvcRedistLocator.CPP_RUNTIME_DLLS else emptyList(),
        signing = signing.toConfig(),
        nsis = toNsisConfig(),
        msi =
            MsiConfig(
                oneClick = msi.oneClick,
                perMachine = msi.explicitPerMachine ?: !perUserInstall,
                createDesktopShortcut = msi.createDesktopShortcut,
                createStartMenuShortcut = msi.createStartMenuShortcut,
                shortcutName = msi.shortcutName,
                menuCategory = msi.menuCategory,
                runAfterFinish = msi.runAfterFinish,
                upgradeCode = upgradeUuid,
            ),
        appx = toAppXConfig(),
        portable = PortableConfig(compressionLevel = portable.compressionLevel),
        widgets = toWindowsWidgetsConfig(),
        fileAssociations = fileAssociations.toFileAssociationConfigs(),
        urlProtocols = urlProtocols,
    )

@Suppress("DEPRECATION")
internal fun WindowsSigningSettings.toConfig(): WindowsSigningConfig =
    WindowsSigningConfig(
        enabled = enabled,
        certificateFile = certificateFile.orNull?.asFile?.absolutePath,
        certificatePassword = certificatePassword,
        certificateSha1 = certificateSha1,
        certificateSubjectName = certificateSubjectName,
        timestampServer = timestampServer,
        algorithm = algorithm,
        signNativeLibraries = signNativeLibraries,
        azureEndpoint = azureEndpoint,
        azureCodeSigningAccountName = azureCodeSigningAccountName,
        azureCertificateProfileName = azureCertificateProfileName,
        azureTenantId = azureTenantId,
        publisherName = publisherName,
    )

internal fun DmgContentEntry.toConfig(): DmgContentEntryConfig =
    DmgContentEntryConfig(
        x = x,
        y = y,
        type = type,
        path = path,
        name = name,
    )

private fun WindowsPlatformSettings.toNsisConfig(): NsisConfig =
    NsisConfig(
        oneClick = nsis.oneClick,
        perMachine = nsis.perMachine,
        allowElevation = nsis.allowElevation,
        allowToChangeInstallationDirectory = nsis.allowToChangeInstallationDirectory,
        createDesktopShortcut = nsis.createDesktopShortcut,
        createStartMenuShortcut = nsis.createStartMenuShortcut,
        shortcutName = nsis.shortcutName,
        menuCategory = nsis.menuCategory,
        runAfterFinish = nsis.runAfterFinish,
        deleteAppDataOnUninstall = nsis.deleteAppDataOnUninstall,
        include = nsis.includeScript.orNull?.asFile?.absolutePath,
        installerIcon = nsis.installerIcon.orNull?.asFile?.absolutePath,
        uninstallerIcon = nsis.uninstallerIcon.orNull?.asFile?.absolutePath,
        installerHeaderIcon = nsis.installerHeader.orNull?.asFile?.absolutePath,
        installerSidebar = nsis.installerSidebar.orNull?.asFile?.absolutePath,
        license = nsis.license.orNull?.asFile?.absolutePath,
        multiLanguageInstaller = nsis.multiLanguageInstaller,
        installerLanguages = nsis.installerLanguages.toList(),
        script = nsis.script.orNull?.asFile?.absolutePath,
    )

private fun WindowsPlatformSettings.toAppXConfig(): AppXConfig =
    AppXConfig(
        applicationId = appx.applicationId,
        publisher = appx.publisher,
        publisherDisplayName = appx.publisherDisplayName,
        identityName = appx.identityName,
        displayName = appx.displayName,
        backgroundColor = appx.backgroundColor ?: "transparent",
        languages = appx.languages.orEmpty(),
        addAutoLaunchExtension = appx.addAutoLaunchExtension,
        startupTaskId = appx.startupTaskId,
        setBuildNumber = appx.setBuildNumber,
        storeLogo = appx.storeLogo.orNull?.asFile?.absolutePath,
        square44x44Logo = appx.square44x44Logo.orNull?.asFile?.absolutePath,
        square150x150Logo = appx.square150x150Logo.orNull?.asFile?.absolutePath,
        wide310x150Logo = appx.wide310x150Logo.orNull?.asFile?.absolutePath,
        showNameOnTiles = appx.showNameOnTiles,
        minVersion = appx.minVersion,
        maxVersionTested = appx.maxVersionTested,
        capabilities = appx.capabilities,
        customManifest = appx.customManifest.orNull?.asFile?.absolutePath,
        customExtensions = appx.customExtensions.orNull?.asFile?.absolutePath,
    )

private fun WindowsPlatformSettings.toWindowsWidgetsConfig(): WindowsWidgetsConfig =
    WindowsWidgetsConfig(
        enabled = widgets.definitions.isNotEmpty(),
        windowsAppSdkVersion = widgets.windowsAppSdkVersion,
        definitions =
            widgets.definitions.map { widget ->
                WindowsWidgetDefinitionConfig(
                    id = widget.id,
                    displayName = widget.displayName ?: widget.id,
                    description = widget.description ?: widget.displayName ?: widget.id,
                    screenshotPath = widget.preview.orNull?.asFile?.absolutePath,
                    sizes = widget.sizes.map { it.name.lowercase() },
                    customizable = widget.customizable,
                    allowMultiple = widget.allowMultiple,
                    webRequestFilter = widget.webRequestFilter,
                    iconPath = widget.icon.orNull?.asFile?.absolutePath,
                    previewDarkPath = widget.previewDark.orNull?.asFile?.absolutePath,
                    previewLightPath = widget.previewLight.orNull?.asFile?.absolutePath,
                )
            },
    )
