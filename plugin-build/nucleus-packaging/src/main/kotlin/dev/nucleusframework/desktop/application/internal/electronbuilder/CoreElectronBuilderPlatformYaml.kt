package dev.nucleusframework.desktop.application.internal.electronbuilder

import dev.nucleusframework.desktop.application.dsl.TargetFormat
import dev.nucleusframework.internal.utils.Arch

internal fun appendMacSection(
    yaml: StringBuilder,
    mac: EbMacSpec,
    targetFormat: TargetFormat,
    targetArch: Arch,
) {
    yaml.appendLine("mac:")
    yaml.appendLine("  target:")
    yaml.appendLine("    - target: ${targetFormat.id}")
    yaml.appendLine("      arch: ${targetArch.id}")
    appendYamlIfNotNull(yaml, "  category", mac.category)
    appendYamlIfNotNull(yaml, "  icon", mac.iconPath)
    appendYamlIfNotNull(yaml, "  minimumSystemVersion", mac.minimumSystemVersion)

    if (targetFormat == TargetFormat.Pkg) {
        yaml.appendLine("  notarize: false")
    }
    if (!mac.signed) {
        yaml.appendLine("  identity: null")
        yaml.appendLine("  hardenedRuntime: false")
        yaml.appendLine("  gatekeeperAssess: false")
    }

    when (targetFormat) {
        TargetFormat.Dmg -> appendDmgSection(yaml, mac.dmg)
        TargetFormat.Pkg -> appendPkgSection(yaml, mac.pkg)
        else -> Unit
    }
}

private fun appendDmgSection(
    yaml: StringBuilder,
    dmg: EbDmgSpec,
) {
    yaml.appendLine("dmg:")
    yaml.appendLine("  sign: false")
    appendYamlIfNotNull(yaml, "  background", dmg.backgroundPath)
    appendYamlIfNotNull(yaml, "  backgroundColor", dmg.backgroundColor)
    appendYamlIfNotNull(yaml, "  badgeIcon", dmg.badgeIconPath)
    appendYamlIfNotNull(yaml, "  icon", dmg.iconPath)
    dmg.iconSize?.let { yaml.appendLine("  iconSize: $it") }
    dmg.iconTextSize?.let { yaml.appendLine("  iconTextSize: $it") }
    appendYamlIfNotNull(yaml, "  title", dmg.title)
    dmg.formatId?.let { yaml.appendLine("  format: $it") }
    appendYamlIfNotNull(yaml, "  size", dmg.size)
    dmg.shrink?.let { yaml.appendLine("  shrink: $it") }
    dmg.internetEnabled?.let { yaml.appendLine("  internetEnabled: $it") }

    dmg.window?.let { w ->
        if (w.x != null || w.y != null || w.width != null || w.height != null) {
            yaml.appendLine("  window:")
            w.x?.let { yaml.appendLine("    x: $it") }
            w.y?.let { yaml.appendLine("    y: $it") }
            w.width?.let { yaml.appendLine("    width: $it") }
            w.height?.let { yaml.appendLine("    height: $it") }
        }
    }
    if (dmg.contents.isNotEmpty()) {
        yaml.appendLine("  contents:")
        for (entry in dmg.contents) {
            yaml.appendLine("    - x: ${entry.x}")
            yaml.appendLine("      y: ${entry.y}")
            entry.typeId?.let { yaml.appendLine("      type: $it") }
            entry.name?.let { appendYamlIfNotNull(yaml, "      name", it) }
            entry.path?.let { appendYamlIfNotNull(yaml, "      path", it) }
        }
    }
}

private fun appendPkgSection(
    yaml: StringBuilder,
    pkg: EbPkgSpec,
) {
    yaml.appendLine("pkg:")
    appendYamlIfNotNull(yaml, "  installLocation", pkg.installLocation)
    yaml.appendLine("  isRelocatable: false")
    pkg.allowAnywhere?.let { yaml.appendLine("  allowAnywhere: $it") }
    pkg.allowCurrentUserHome?.let { yaml.appendLine("  allowCurrentUserHome: $it") }
    pkg.allowRootDirectory?.let { yaml.appendLine("  allowRootDirectory: $it") }
    if (!pkg.signed) {
        yaml.appendLine("  identity: null")
    } else {
        appendYamlIfNotNull(yaml, "  identity", pkg.identity)
    }
    if (pkg.scriptsDir != null) {
        yaml.appendLine("  scripts: \"${pkg.scriptsDir.escapeForYamlDoubleQuotes()}\"")
    }
}

internal fun appendWindowsSection(
    yaml: StringBuilder,
    win: EbWindowsSpec,
    targetFormat: TargetFormat,
    targetArch: Arch,
) {
    yaml.appendLine("win:")
    yaml.appendLine("  target:")
    yaml.appendLine("    - target: ${targetFormat.electronBuilderTarget}")
    yaml.appendLine("      arch: ${targetArch.id}")
    appendYamlIfNotNull(yaml, "  executableName", win.executableName)
    appendYamlIfNotNull(yaml, "  icon", win.iconPath)

    appendWindowsSigningSection(yaml, win.signing)

    when (targetFormat) {
        TargetFormat.Nsis, TargetFormat.Exe -> {
            yaml.appendLine("nsis:")
            appendNsisSection(yaml, win.nsis, "  ")
        }
        TargetFormat.NsisWeb -> {
            yaml.appendLine("nsisWeb:")
            appendNsisSection(yaml, win.nsis, "  ")
        }
        TargetFormat.Msi -> appendMsiSection(yaml, win.msi)
        TargetFormat.AppX -> appendAppXSection(yaml, win.appx)
        TargetFormat.Portable -> appendPortableSection(yaml, win.portable)
        else -> Unit
    }
}

private fun appendWindowsSigningSection(
    yaml: StringBuilder,
    signing: EbWindowsSigningSpec,
) {
    if (!signing.enabled) return
    yaml.appendLine("  signtoolOptions:")
    appendYamlIfNotNull(yaml, "    certificateFile", signing.certificateFile)
    appendYamlIfNotNull(yaml, "    certificatePassword", signing.certificatePassword)
    appendYamlIfNotNull(yaml, "    certificateSha1", signing.certificateSha1)
    appendYamlIfNotNull(yaml, "    certificateSubjectName", signing.certificateSubjectName)
    appendYamlIfNotNull(yaml, "    rfc3161TimeStampServer", signing.timestampServer)
    yaml.appendLine("    signingHashAlgorithms:")
    yaml.appendLine("      - ${signing.algorithmId}")

    if (signing.azureTenantId != null) {
        yaml.appendLine("  azureSignOptions:")
        appendYamlIfNotNull(yaml, "    publisherName", signing.publisherName)
        appendYamlIfNotNull(yaml, "    endpoint", signing.azureEndpoint)
        appendYamlIfNotNull(yaml, "    certificateProfileName", signing.azureCertificateProfileName)
        appendYamlIfNotNull(yaml, "    codeSigningAccountName", signing.azureCodeSigningAccountName)
    }
}

private fun appendNsisSection(
    yaml: StringBuilder,
    nsis: EbNsisSpec,
    indent: String,
) {
    yaml.appendLine("${indent}oneClick: ${nsis.oneClick}")
    yaml.appendLine("${indent}allowElevation: ${nsis.allowElevation}")
    yaml.appendLine("${indent}perMachine: ${nsis.perMachine}")
    yaml.appendLine("${indent}allowToChangeInstallationDirectory: ${nsis.allowToChangeInstallationDirectory}")
    yaml.appendLine("${indent}createDesktopShortcut: ${nsis.createDesktopShortcut}")
    yaml.appendLine("${indent}createStartMenuShortcut: ${nsis.createStartMenuShortcut}")
    yaml.appendLine("${indent}runAfterFinish: ${nsis.runAfterFinish}")
    appendYamlIfNotNull(yaml, "${indent}menuCategory", nsis.menuCategory)
    appendYamlIfNotNull(yaml, "${indent}shortcutName", nsis.shortcutName)
    yaml.appendLine("${indent}deleteAppDataOnUninstall: ${nsis.deleteAppDataOnUninstall}")
    yaml.appendLine("${indent}warningsAsErrors: false")
    appendYamlIfNotNull(yaml, "${indent}installerIcon", nsis.installerIconPath)
    appendYamlIfNotNull(yaml, "${indent}uninstallerIcon", nsis.uninstallerIconPath)
    appendYamlIfNotNull(yaml, "${indent}license", nsis.licensePath)
    appendYamlIfNotNull(yaml, "${indent}include", nsis.includePath)
    appendYamlIfNotNull(yaml, "${indent}script", nsis.scriptPath)
    appendYamlIfNotNull(yaml, "${indent}installerHeader", nsis.installerHeaderPath)
    appendYamlIfNotNull(yaml, "${indent}installerSidebar", nsis.installerSidebarPath)
    if (nsis.multiLanguageInstaller) {
        yaml.appendLine("${indent}multiLanguageInstaller: true")
    }
    if (nsis.installerLanguages.isNotEmpty()) {
        yaml.appendLine("${indent}installerLanguages:")
        for (lang in nsis.installerLanguages) {
            yaml.appendLine("$indent  - \"$lang\"")
        }
    }
}

private fun appendMsiSection(
    yaml: StringBuilder,
    msi: EbMsiSpec,
) {
    yaml.appendLine("msi:")
    appendYamlIfNotNull(yaml, "  upgradeCode", msi.upgradeCode)
    yaml.appendLine("  perMachine: ${msi.perMachine}")
    yaml.appendLine("  oneClick: ${msi.oneClick}")
    yaml.appendLine("  runAfterFinish: ${msi.runAfterFinish}")
    yaml.appendLine("  createDesktopShortcut: ${msi.createDesktopShortcut}")
    yaml.appendLine("  createStartMenuShortcut: ${msi.createStartMenuShortcut}")
    appendYamlIfNotNull(yaml, "  menuCategory", msi.menuCategory)
    appendYamlIfNotNull(yaml, "  shortcutName", msi.shortcutName)
}

private fun appendAppXSection(
    yaml: StringBuilder,
    appx: EbAppXSpec,
) {
    yaml.appendLine("appx:")
    appendYamlIfNotNull(yaml, "  applicationId", appx.applicationId)
    appendYamlIfNotNull(yaml, "  displayName", appx.displayName)
    appendYamlIfNotNull(yaml, "  identityName", appx.identityName)
    appendYamlIfNotNull(yaml, "  publisher", appx.publisher)
    appendYamlIfNotNull(yaml, "  publisherDisplayName", appx.publisherDisplayName)
    appx.languages?.let { languages ->
        yaml.appendLine("  languages:")
        for (lang in languages) {
            yaml.appendLine("    - \"$lang\"")
        }
    }
    if (appx.addAutoLaunchExtension) {
        yaml.appendLine("  addAutoLaunchExtension: true")
    }
    appendYamlIfNotNull(yaml, "  backgroundColor", appx.backgroundColor)
    if (appx.showNameOnTiles) {
        yaml.appendLine("  showNameOnTiles: true")
    }
    if (appx.setBuildNumber) {
        yaml.appendLine("  setBuildNumber: true")
    }
    appendYamlIfNotNull(yaml, "  minVersion", appx.minVersion)
    appendYamlIfNotNull(yaml, "  maxVersionTested", appx.maxVersionTested)
    appx.capabilities?.takeIf { it.isNotEmpty() }?.let { caps ->
        yaml.appendLine("  capabilities:")
        for (cap in caps) {
            yaml.appendLine("    - \"$cap\"")
        }
    }
    appendYamlIfNotNull(yaml, "  customManifestPath", appx.customManifestPath)
    appendYamlIfNotNull(yaml, "  customExtensionsPath", appx.customExtensionsPath)
}

private fun appendPortableSection(
    yaml: StringBuilder,
    portable: EbPortableSpec,
) {
    val hasOptions =
        portable.splashImage != null || portable.unpackDirName != null || portable.requestExecutionLevel != null
    if (!hasOptions) {
        yaml.appendLine("portable: {}")
        return
    }
    yaml.appendLine("portable:")
    appendYamlIfNotNull(yaml, "  splashImage", portable.splashImage)
    appendYamlIfNotNull(yaml, "  unpackDirName", portable.unpackDirName)
    appendYamlIfNotNull(yaml, "  requestExecutionLevel", portable.requestExecutionLevel)
}

internal fun appendPublishSection(
    yaml: StringBuilder,
    publish: EbPublishSpec,
) {
    val github = publish.github
    val s3 = publish.s3
    val generic = publish.generic

    if (!github.enabled && !s3.enabled && !generic.enabled) {
        yaml.appendLine("publish: null")
        return
    }

    yaml.appendLine("publish:")
    if (github.enabled) {
        yaml.appendLine("  - provider: github")
        appendYamlIfNotNull(yaml, "    owner", github.owner)
        appendYamlIfNotNull(yaml, "    repo", github.repo)
        appendYamlIfNotNull(yaml, "    token", github.token)
        yaml.appendLine("    channel: ${github.channelId}")
        yaml.appendLine("    releaseType: ${github.releaseTypeId}")
    }
    if (s3.enabled) {
        yaml.appendLine("  - provider: s3")
        appendYamlIfNotNull(yaml, "    bucket", s3.bucket)
        appendYamlIfNotNull(yaml, "    region", s3.region)
        appendYamlIfNotNull(yaml, "    path", s3.path)
        appendYamlIfNotNull(yaml, "    acl", s3.acl)
        yaml.appendLine("    publishAutoUpdate: false")
    }
    if (generic.enabled) {
        yaml.appendLine("  - provider: generic")
        appendYamlIfNotNull(yaml, "    url", generic.url)
        yaml.appendLine("    channel: ${generic.channelId}")
        yaml.appendLine("    useMultipleRangeRequest: ${generic.useMultipleRangeRequest}")
    }
}
