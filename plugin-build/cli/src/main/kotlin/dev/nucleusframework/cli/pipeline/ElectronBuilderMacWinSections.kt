package dev.nucleusframework.cli.pipeline

import dev.nucleusframework.cli.config.TargetFormat
import dev.nucleusframework.cli.core.FileUtils

/** macOS and Windows section builders for [ElectronBuilderConfigGenerator]. */
internal object ElectronBuilderMacWinSections {
    fun appendMacConfig(
        yaml: StringBuilder,
        ctx: ElectronBuilderConfigContext,
    ) {
        val mac = ctx.dist.macOS
        yaml.appendLine("mac:")
        yaml.appendLine("  target:")
        yaml.appendLine("    - target: ${ctx.targetFormat.id}")
        yaml.appendLine("      arch: ${ctx.targetArch.id}")
        appendYamlIfNotNull(yaml, "  category", mac.appCategory)
        mac.iconFile?.let {
            appendYamlIfNotNull(yaml, "  icon", FileUtils.resolvePath(ctx.baseDir, it).absolutePath)
        }
        appendYamlIfNotNull(yaml, "  minimumSystemVersion", mac.minimumSystemVersion)

        if (ctx.targetFormat == TargetFormat.Pkg) {
            yaml.appendLine("  notarize: false")
        }
        if (!mac.signing.sign) {
            yaml.appendLine("  identity: null")
            yaml.appendLine("  hardenedRuntime: false")
            yaml.appendLine("  gatekeeperAssess: false")
        }

        when (ctx.targetFormat) {
            TargetFormat.Dmg -> appendDmgConfig(yaml, ctx)
            TargetFormat.Pkg -> appendPkgConfig(yaml, ctx)
            else -> Unit
        }
    }

    fun appendWindowsConfig(
        yaml: StringBuilder,
        ctx: ElectronBuilderConfigContext,
    ) {
        val win = ctx.dist.windows
        yaml.appendLine("win:")
        yaml.appendLine("  target:")
        yaml.appendLine("    - target: ${ctx.targetFormat.electronBuilderTarget}")
        yaml.appendLine("      arch: ${ctx.targetArch.id}")
        appendYamlIfNotNull(yaml, "  executableName", ctx.executableName)
        val icon = win.iconFile?.let { FileUtils.resolvePath(ctx.baseDir, it) } ?: ctx.windowsIconOverride
        appendYamlIfNotNull(yaml, "  icon", icon?.absolutePath)

        if (win.signing.enabled) {
            appendWindowsSigning(yaml, ctx)
        }

        when (ctx.targetFormat) {
            TargetFormat.Nsis, TargetFormat.Exe -> appendNsisSection(yaml, "nsis", ctx)
            TargetFormat.NsisWeb -> appendNsisSection(yaml, "nsisWeb", ctx)
            TargetFormat.Msi -> appendMsiSection(yaml, ctx)
            TargetFormat.AppX -> appendAppXSection(yaml, ctx)
            TargetFormat.Portable -> {
                yaml.appendLine("portable:")
                appendYamlIfNotNull(yaml, "  splashImage", win.portable.splashImage)
                appendYamlIfNotNull(yaml, "  unpackDirName", win.portable.unpackDirName)
                appendYamlIfNotNull(yaml, "  requestExecutionLevel", win.portable.requestExecutionLevel)
            }
            else -> Unit
        }
    }

    private fun appendWindowsSigning(
        yaml: StringBuilder,
        ctx: ElectronBuilderConfigContext,
    ) {
        val win = ctx.dist.windows
        yaml.appendLine("  signtoolOptions:")
        win.signing.certificateFile?.let {
            appendYamlIfNotNull(yaml, "    certificateFile", FileUtils.resolvePath(ctx.baseDir, it).absolutePath)
        }
        appendYamlIfNotNull(yaml, "    certificatePassword", win.signing.certificatePassword)
        appendYamlIfNotNull(yaml, "    certificateSha1", win.signing.certificateSha1)
        appendYamlIfNotNull(yaml, "    certificateSubjectName", win.signing.certificateSubjectName)
        appendYamlIfNotNull(yaml, "    rfc3161TimeStampServer", win.signing.timestampServer)
        yaml.appendLine("    signingHashAlgorithms:")
        yaml.appendLine("      - ${win.signing.algorithm.id}")
        if (win.signing.azureTenantId != null) {
            yaml.appendLine("  azureSignOptions:")
            appendYamlIfNotNull(yaml, "    publisherName", ctx.dist.vendor)
            appendYamlIfNotNull(yaml, "    endpoint", win.signing.azureEndpoint)
            appendYamlIfNotNull(yaml, "    certificateProfileName", win.signing.azureCertificateProfileName)
            appendYamlIfNotNull(yaml, "    codeSigningAccountName", win.signing.azureCodeSigningAccountName)
        }
    }

    private fun appendDmgConfig(
        yaml: StringBuilder,
        ctx: ElectronBuilderConfigContext,
    ) {
        val dmg = ctx.dist.macOS.dmg
        yaml.appendLine("dmg:")
        yaml.appendLine("  sign: false")
        dmg.background?.let {
            appendYamlIfNotNull(yaml, "  background", FileUtils.resolvePath(ctx.baseDir, it).absolutePath)
        }
        appendYamlIfNotNull(yaml, "  backgroundColor", dmg.backgroundColor)
        yaml.appendLine("  iconSize: ${dmg.iconSize}")
        yaml.appendLine("  iconTextSize: ${dmg.iconTextSize}")
        appendYamlIfNotNull(yaml, "  title", dmg.title)
        yaml.appendLine("  format: ${dmg.format.id}")
        yaml.appendLine("  internetEnabled: ${dmg.internetEnabled}")
        yaml.appendLine("  window:")
        dmg.window.x?.let { yaml.appendLine("    x: $it") }
        dmg.window.y?.let { yaml.appendLine("    y: $it") }
        yaml.appendLine("    width: ${dmg.window.width}")
        yaml.appendLine("    height: ${dmg.window.height}")
        if (dmg.contents.isNotEmpty()) {
            yaml.appendLine("  contents:")
            for (entry in dmg.contents) {
                yaml.appendLine("    - x: ${entry.x}")
                yaml.appendLine("      y: ${entry.y}")
                yaml.appendLine("      type: ${entry.type.id}")
                appendYamlIfNotNull(yaml, "      name", entry.name)
                appendYamlIfNotNull(yaml, "      path", entry.path)
            }
        }
    }

    private fun appendPkgConfig(
        yaml: StringBuilder,
        ctx: ElectronBuilderConfigContext,
    ) {
        val mac = ctx.dist.macOS
        yaml.appendLine("pkg:")
        appendYamlIfNotNull(yaml, "  installLocation", mac.installationPath ?: mac.pkg.installLocation)
        yaml.appendLine("  isRelocatable: false")
        yaml.appendLine("  allowAnywhere: ${mac.pkg.allowAnywhere}")
        yaml.appendLine("  allowCurrentUserHome: ${mac.pkg.allowCurrentUserHome}")
        yaml.appendLine("  allowRootDirectory: ${mac.pkg.allowRootDirectory}")
        if (!mac.signing.sign || mac.pkg.appStore) {
            yaml.appendLine("  identity: null")
        } else {
            val rawIdentity = mac.pkg.identity ?: mac.signing.identity
            val clean =
                rawIdentity
                    ?.removePrefix("Developer ID Installer: ")
                    ?.removePrefix("Developer ID Application: ")
                    ?.takeIf { it.isNotBlank() }
            appendYamlIfNotNull(yaml, "  identity", clean)
        }
    }

    private fun appendNsisSection(
        yaml: StringBuilder,
        section: String,
        ctx: ElectronBuilderConfigContext,
    ) {
        val nsis = ctx.dist.windows.nsis
        yaml.appendLine("$section:")
        yaml.appendLine("  oneClick: ${nsis.oneClick}")
        yaml.appendLine("  perMachine: ${nsis.perMachine}")
        yaml.appendLine("  allowElevation: ${nsis.allowElevation}")
        yaml.appendLine("  allowToChangeInstallationDirectory: ${nsis.allowToChangeInstallationDirectory}")
        yaml.appendLine("  createDesktopShortcut: ${nsis.createDesktopShortcut}")
        yaml.appendLine("  createStartMenuShortcut: ${nsis.createStartMenuShortcut}")
        appendYamlIfNotNull(yaml, "  shortcutName", nsis.shortcutName)
        appendYamlIfNotNull(yaml, "  menuCategory", nsis.menuCategory ?: ctx.dist.windows.menuGroup)
        yaml.appendLine("  runAfterFinish: ${nsis.runAfterFinish}")
        yaml.appendLine("  deleteAppDataOnUninstall: ${nsis.deleteAppDataOnUninstall}")
        val includePath =
            ctx.nsisInclude?.absolutePath
                ?: nsis.include?.let { FileUtils.resolvePath(ctx.baseDir, it).absolutePath }
        appendYamlIfNotNull(yaml, "  include", includePath)
        nsis.installerIcon?.let {
            appendYamlIfNotNull(yaml, "  installerIcon", FileUtils.resolvePath(ctx.baseDir, it).absolutePath)
        }
        nsis.uninstallerIcon?.let {
            appendYamlIfNotNull(yaml, "  uninstallerIcon", FileUtils.resolvePath(ctx.baseDir, it).absolutePath)
        }
        nsis.license?.let {
            appendYamlIfNotNull(yaml, "  license", FileUtils.resolvePath(ctx.baseDir, it).absolutePath)
        }
    }

    private fun appendMsiSection(
        yaml: StringBuilder,
        ctx: ElectronBuilderConfigContext,
    ) {
        val msi = ctx.dist.windows.msi
        yaml.appendLine("msi:")
        appendYamlIfNotNull(yaml, "  upgradeCode", msi.upgradeCode ?: ctx.dist.windows.upgradeUuid)
        yaml.appendLine("  perMachine: ${msi.perMachine}")
        yaml.appendLine("  oneClick: ${msi.oneClick}")
        yaml.appendLine("  runAfterFinish: ${msi.runAfterFinish}")
        yaml.appendLine("  createDesktopShortcut: ${msi.createDesktopShortcut}")
        yaml.appendLine("  createStartMenuShortcut: ${msi.createStartMenuShortcut}")
        appendYamlIfNotNull(yaml, "  menuCategory", msi.menuCategory ?: ctx.dist.windows.menuGroup)
        appendYamlIfNotNull(yaml, "  shortcutName", msi.shortcutName)
    }

    private fun appendAppXSection(
        yaml: StringBuilder,
        ctx: ElectronBuilderConfigContext,
    ) {
        val appx = ctx.dist.windows.appx
        yaml.appendLine("appx:")
        appendYamlIfNotNull(yaml, "  applicationId", appx.applicationId)
        appendYamlIfNotNull(yaml, "  publisher", appx.publisher)
        appendYamlIfNotNull(yaml, "  publisherDisplayName", appx.publisherDisplayName ?: ctx.dist.vendor)
        appendYamlIfNotNull(yaml, "  identityName", appx.identityName)
        appendYamlIfNotNull(yaml, "  displayName", appx.displayName ?: ctx.dist.appName)
        appendYamlIfNotNull(yaml, "  backgroundColor", appx.backgroundColor)
        yaml.appendLine("  addAutoLaunchExtension: ${appx.addAutoLaunchExtension}")
        yaml.appendLine("  setBuildNumber: ${appx.setBuildNumber}")
        if (appx.languages.isNotEmpty()) {
            yaml.appendLine("  languages:")
            appx.languages.forEach { yaml.appendLine("    - \"$it\"") }
        }
        ctx.appxManifestTemplate?.let {
            appendYamlIfNotNull(yaml, "  customExtensionsPath", it.absolutePath)
        }
    }
}
