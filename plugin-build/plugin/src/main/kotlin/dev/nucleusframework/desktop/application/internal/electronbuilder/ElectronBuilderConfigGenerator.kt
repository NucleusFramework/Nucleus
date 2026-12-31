/*
 * Copyright 2020-2022 JetBrains s.r.o. and respective authors and developers.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

package dev.nucleusframework.desktop.application.internal.electronbuilder

import dev.nucleusframework.desktop.application.dsl.AppXSettings
import dev.nucleusframework.desktop.application.dsl.CompressionLevel
import dev.nucleusframework.desktop.application.dsl.DmgContentEntry
import dev.nucleusframework.desktop.application.dsl.DmgSettings
import dev.nucleusframework.desktop.application.dsl.DmgWindowSettings
import dev.nucleusframework.desktop.application.dsl.FileAssociation
import dev.nucleusframework.desktop.application.dsl.FlatpakSettings
import dev.nucleusframework.desktop.application.dsl.JvmApplicationDistributions
import dev.nucleusframework.desktop.application.dsl.JvmMacOSPlatformSettings
import dev.nucleusframework.desktop.application.dsl.NsisSettings
import dev.nucleusframework.desktop.application.dsl.PublishSettings
import dev.nucleusframework.desktop.application.dsl.SnapSettings
import dev.nucleusframework.desktop.application.dsl.TargetFormat
import dev.nucleusframework.desktop.application.internal.MacPkgScripts
import dev.nucleusframework.desktop.application.internal.validation.stripAppleCertificatePrefix
import dev.nucleusframework.internal.utils.Arch
import dev.nucleusframework.internal.utils.OS
import dev.nucleusframework.internal.utils.currentOS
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
 * Generates an electron-builder YAML configuration from the Gradle DSL settings.
 *
 * Maps Nucleus DSL properties to the electron-builder configuration schema,
 * producing a `electron-builder.yml` file consumed by `electron-builder --prepackaged`.
 *
 * Every file the config points at is recorded in [referencedFiles], so the package task can make
 * their content an input. With [redactSecrets], credentials are replaced by a placeholder: the
 * package task fingerprints the config, and a rotated token or password does not change the
 * installer it builds.
 */
@Suppress("TooManyFunctions", "LargeClass")
internal class ElectronBuilderConfigGenerator(
    private val redactSecrets: Boolean = false,
) {
    private val recordedFiles = linkedSetOf<File>()

    /** The files referenced by the configs generated so far. */
    val referencedFiles: Set<File> get() = recordedFiles

    private fun File?.ref(): String? = this?.also { recordedFiles += it }?.absolutePath

    private fun RegularFileProperty.ref(): String? = orNull?.asFile.ref()

    private fun secret(value: String?): String? = if (redactSecrets && value != null) REDACTED else value
    /**
     * Generates the electron-builder config YAML content.
     *
     * @param distributions The JVM application distribution settings from the DSL.
     * @param targetFormat The specific target format being built.
     * @param appImageDir The prepackaged app-image directory from jpackage.
     * @return The YAML configuration content as a string.
     */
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
        msiProjectHook: File? = null,
        macBundleName: String? = null,
        appxManifest: AppXManifestFiles? = null,
    ): String {
        val yaml = StringBuilder()
        // The OS the package is for, not the build host: identical when packaging (each format
        // builds on its own OS only), but it keeps the generated config host-independent.
        val targetOS = targetFormat.targetOS

        // --- Common settings ---
        // On macOS the product name must equal the prepackaged bundle's directory name: the DMG
        // target stages the app as `${productFilename}.app` while the ZIP target archives the
        // directory verbatim, so any mismatch ships two differently named bundles for one release.
        //
        // On Linux, fpm-based targets (deb/rpm/pacman) install the payload under
        // `/opt/${sanitizedProductName}` and electron-builder's sanitizer only strips
        // filesystem-invalid characters and does not remove spaces. So a display-style appName
        // bakes spaces into the path, which then breaks every unquoted
        // path/ExecStart substitution done by afterInstall scripts and systemd unit templates.
        // `executableName` is already resolved from `linux.packageName ?: packageName`  and is
        // the filesystem-safe name so it should be preferred it over appName on Linux so the install directory
        // matched what scripts would expect.
        val resolvedProductName =
            macBundleName?.takeIf { targetOS == OS.MacOS && it.isNotBlank() }
                ?: (if (targetOS == OS.Linux) executableName else null)
                ?: distributions.appName ?: distributions.packageName ?: executableName
                ?: error(
                    "No appName, packageName, or executableName available for electron-builder config",
                )
        yaml.appendLine("productName: \"${resolvedProductName.escapeForYamlDoubleQuotes()}\"")

        // On macOS, appId must match the CFBundleIdentifier from the app's Info.plist,
        // otherwise productbuild will fail to find the component package during PKG creation.
        val appId =
            if (targetOS == OS.MacOS) {
                distributions.macOS.bundleID?.takeIf { it.isNotBlank() }
                    ?: distributions.packageName?.let { "com.app.$it" }
            } else {
                distributions.packageName?.let { "com.app.$it" }
            }
        appendIfNotNull(yaml, "appId", appId)
        appendIfNotNull(yaml, "copyright", distributions.copyright)

        if (distributions.homepage != null) {
            yaml.appendLine("extraMetadata:")
            yaml.appendLine("  homepage: ${distributions.homepage}")
        }

        yaml.appendLine("directories:")
        yaml.appendLine("  output: .")

        appendIfNotNull(yaml, "compression", resolveCompressionLevel(distributions, targetFormat)?.id)
        yaml.appendLine("artifactName: ${withTargetSuffix(distributions.artifactName, targetFormat)}")
        generateFileAssociations(yaml, distributions, targetFormat)

        appendToolsets(yaml, targetFormat)

        // --- Platform-specific config ---
        when (targetOS) {
            OS.MacOS ->
                generateMacConfig(
                    yaml,
                    distributions,
                    targetFormat,
                    targetArch,
                    dmgBackgroundOverride,
                    dmgWindowOverride,
                )
            OS.Windows ->
                generateWindowsConfig(
                    yaml,
                    distributions,
                    targetFormat,
                    targetArch,
                    windowsIconOverride,
                    executableName,
                    nsisInclude,
                    appxManifest,
                    msiProjectHook,
                )
            OS.Linux ->
                generateLinuxConfig(
                    yaml = yaml,
                    distributions = distributions,
                    targetFormat = targetFormat,
                    targetArch = targetArch,
                    startupWMClass = startupWMClass,
                    linuxIconOverride = linuxIconOverride,
                    linuxAfterInstallTemplate = linuxAfterInstallTemplate,
                    linuxAfterRemoveTemplate = linuxAfterRemoveTemplate,
                    executableName = executableName,
                )
        }

        // --- Protocols ---
        if (distributions.protocols.isNotEmpty()) {
            yaml.appendLine("protocols:")
            for (protocol in distributions.protocols) {
                yaml.appendLine("  - name: \"${protocol.name}\"")
                yaml.appendLine("    schemes:")
                for (scheme in protocol.schemes) {
                    yaml.appendLine("      - \"$scheme\"")
                }
            }
        }

        // --- Publishing ---
        generatePublishConfig(yaml, distributions.publish)

        return yaml.toString()
    }

    internal fun generateMacConfig(
        yaml: StringBuilder,
        distributions: JvmApplicationDistributions,
        targetFormat: TargetFormat,
        targetArch: Arch,
        dmgBackgroundOverride: File? = null,
        windowOverride: DmgWindowOverride? = null,
    ) {
        yaml.appendLine("mac:")
        yaml.appendLine("  target:")
        yaml.appendLine("    - target: ${targetFormat.id}")
        yaml.appendLine("      arch: ${targetArch.id}")
        appendIfNotNull(yaml, "  category", distributions.macOS.appCategory)
        appendIfNotNull(
            yaml,
            "  icon",
            distributions.macOS.iconFile.ref(),
        )
        appendIfNotNull(yaml, "  minimumSystemVersion", distributions.macOS.minimumSystemVersion)

        // electron-builder never notarizes the PKG. App Store binaries are not Developer ID, so
        // notarytool would return "Invalid" — and without this it submits the .app anyway whenever
        // APPLE_ID / APPLE_API_KEY / APPLE_KEYCHAIN_PROFILE are in the environment (#650). A
        // Developer ID PKG is notarized and stapled as a whole by the notarizePkg task, which
        // covers the embedded .app.
        if (targetFormat == TargetFormat.Pkg) {
            yaml.appendLine("  notarize: false")
        }

        // When not signing, disable signature-related features
        if (distributions.macOS.signing.sign.orNull != true) {
            yaml.appendLine("  identity: null")
            yaml.appendLine("  hardenedRuntime: false")
            yaml.appendLine("  gatekeeperAssess: false")
        }

        when (targetFormat) {
            TargetFormat.Dmg -> generateDmgConfig(yaml, distributions.macOS.dmg, dmgBackgroundOverride, windowOverride)
            TargetFormat.Pkg -> {
                yaml.appendLine("pkg:")
                appendIfNotNull(yaml, "  installLocation", distributions.macOS.installationPath)
                yaml.appendLine("  isRelocatable: false")
                if (distributions.macOS.signing.sign.orNull != true) {
                    yaml.appendLine("  identity: null")
                } else {
                    appendIfNotNull(yaml, "  identity", resolveInstallerIdentity(distributions.macOS))
                }
                if (distributions.macOS.pkg.hasScripts) {
                    yaml.appendLine("  scripts: \"${MacPkgScripts.SCRIPTS_DIR}\"")
                }
            }
            else -> {}
        }
    }

    private fun generateDmgConfig(
        yaml: StringBuilder,
        dmg: DmgSettings,
        dmgBackgroundOverride: File? = null,
        windowOverride: DmgWindowOverride? = null,
    ) {
        yaml.appendLine("dmg:")
        // Nucleus signs the DMG itself after packaging (dmg.sign, #828)
        yaml.appendLine("  sign: false")
        val backgroundPath =
            dmgBackgroundOverride?.absolutePath
                ?: dmg.background.ref()
        appendIfNotNull(yaml, "  background", backgroundPath)
        appendIfNotNull(yaml, "  backgroundColor", dmg.backgroundColor)
        appendIfNotNull(
            yaml,
            "  badgeIcon",
            dmg.badgeIcon.ref(),
        )
        appendIfNotNull(
            yaml,
            "  icon",
            dmg.icon.ref(),
        )
        dmg.iconSize?.let { yaml.appendLine("  iconSize: $it") }
        dmg.iconTextSize?.let { yaml.appendLine("  iconTextSize: $it") }
        appendIfNotNull(yaml, "  title", dmg.title)
        dmg.format?.let { yaml.appendLine("  format: ${it.id}") }
        appendIfNotNull(yaml, "  size", dmg.size)
        dmg.shrink?.let { yaml.appendLine("  shrink: $it") }

        appendDmgWindow(yaml, dmg.window, windowOverride)
        appendDmgContents(yaml, dmg.contents)
    }

    private fun appendDmgWindow(
        yaml: StringBuilder,
        w: DmgWindowSettings,
        windowOverride: DmgWindowOverride?,
    ) {
        val hasWindowConfig =
            w.x != null || w.y != null || w.width != null || w.height != null || windowOverride != null
        if (hasWindowConfig) {
            yaml.appendLine("  window:")
            w.x?.let { yaml.appendLine("    x: $it") }
            w.y?.let { yaml.appendLine("    y: $it") }
            val overrideWidth = windowOverride?.width ?: w.width
            val overrideHeight = windowOverride?.height ?: w.height
            overrideWidth?.let { yaml.appendLine("    width: $it") }
            overrideHeight?.let { yaml.appendLine("    height: $it") }
        }
    }

    private fun appendDmgContents(
        yaml: StringBuilder,
        contents: List<DmgContentEntry>,
    ) {
        if (contents.isNotEmpty()) {
            yaml.appendLine("  contents:")
            for (entry in contents) {
                yaml.appendLine("    - x: ${entry.x}")
                yaml.appendLine("      y: ${entry.y}")
                entry.type?.let { yaml.appendLine("      type: ${it.id}") }
                entry.name?.let { appendIfNotNull(yaml, "      name", it) }
                entry.path?.let { appendIfNotNull(yaml, "      path", it) }
            }
        }
    }

    data class DmgWindowOverride(
        val width: Int,
        val height: Int,
    )

    // internal (like generateLinuxConfig) so the rendered YAML can be asserted in unit tests
    @Suppress("LongParameterList") // one YAML section from the packaging settings, one call site
    internal fun generateWindowsConfig(
        yaml: StringBuilder,
        distributions: JvmApplicationDistributions,
        targetFormat: TargetFormat,
        targetArch: Arch,
        windowsIconOverride: File?,
        executableName: String?,
        nsisInclude: File?,
        appxManifest: AppXManifestFiles? = null,
        msiProjectHook: File? = null,
    ) {
        yaml.appendLine("win:")
        yaml.appendLine("  target:")
        yaml.appendLine("    - target: ${targetFormat.electronBuilderTarget}")
        yaml.appendLine("      arch: ${targetArch.id}")
        appendIfNotNull(yaml, "  executableName", executableName)
        val windowsIcon =
            distributions.windows.iconFile.orNull
                ?.asFile ?: windowsIconOverride
        appendIfNotNull(
            yaml,
            "  icon",
            windowsIcon.ref(),
        )

        generateWindowsSigningConfig(yaml, distributions)

        when (targetFormat) {
            TargetFormat.Nsis, TargetFormat.Exe -> {
                yaml.appendLine("nsis:")
                generateNsisSettings(
                    yaml,
                    distributions.windows.nsis,
                    "  ",
                    nsisInclude,
                    menuCategoryDefault = distributions.windows.menuGroup,
                )
            }
            TargetFormat.NsisWeb -> {
                yaml.appendLine("nsisWeb:")
                generateNsisSettings(
                    yaml,
                    distributions.windows.nsis,
                    "  ",
                    nsisInclude,
                    menuCategoryDefault = distributions.windows.menuGroup,
                )
            }
            TargetFormat.Msi -> {
                val msi = distributions.windows.msi
                yaml.appendLine("msi:")
                appendIfNotNull(yaml, "  upgradeCode", distributions.windows.upgradeUuid)
                @Suppress("DEPRECATION")
                val perMachine = msi.explicitPerMachine
                    ?: !distributions.windows.perUserInstall
                yaml.appendLine("  perMachine: $perMachine")
                yaml.appendLine("  oneClick: ${msi.oneClick}")
                yaml.appendLine("  runAfterFinish: ${msi.runAfterFinish}")
                yaml.appendLine("  createDesktopShortcut: ${msi.createDesktopShortcut}")
                yaml.appendLine("  createStartMenuShortcut: ${msi.createStartMenuShortcut}")
                // windows.menuGroup is the jpackage-era name for the same concept, so it acts as
                // the default here; without it the shortcut lands in the start menu root.
                appendIfNotNull(yaml, "  menuCategory", msi.menuCategory ?: distributions.windows.menuGroup)
                appendIfNotNull(yaml, "  shortcutName", msi.shortcutName)
                appendIfNotNull(yaml, "msiProjectCreated", msiProjectHook?.absolutePath)
            }
            TargetFormat.AppX -> generateAppXConfig(yaml, distributions.windows.appx, appxManifest)
            TargetFormat.Portable -> {
                // electron-builder only honors top-level `compression` for portable;
                // the block is still required so the target is configured.
                yaml.appendLine("portable: {}")
            }
            else -> {}
        }
    }

    private fun generateWindowsSigningConfig(
        yaml: StringBuilder,
        distributions: JvmApplicationDistributions,
    ) {
        val signing = distributions.windows.signing
        if (!signing.enabled) return

        yaml.appendLine("  signtoolOptions:")
        appendIfNotNull(
            yaml,
            "    certificateFile",
            signing.certificateFile.ref(),
        )
        appendIfNotNull(yaml, "    certificatePassword", secret(signing.certificatePassword))
        appendIfNotNull(yaml, "    certificateSha1", signing.certificateSha1)
        appendIfNotNull(yaml, "    certificateSubjectName", signing.certificateSubjectName)
        appendIfNotNull(yaml, "    rfc3161TimeStampServer", signing.timestampServer)
        yaml.appendLine("    signingHashAlgorithms:")
        yaml.appendLine("      - ${signing.algorithm.id}")

        if (signing.azureTenantId != null) {
            yaml.appendLine("  azureSignOptions:")
            appendIfNotNull(yaml, "    publisherName", signing.publisherName ?: distributions.vendor)
            appendIfNotNull(yaml, "    endpoint", signing.azureEndpoint)
            appendIfNotNull(yaml, "    certificateProfileName", signing.azureCertificateProfileName)
            appendIfNotNull(yaml, "    codeSigningAccountName", signing.azureCodeSigningAccountName)
        }
    }

    private fun generateFileAssociations(
        yaml: StringBuilder,
        distributions: JvmApplicationDistributions,
        targetFormat: TargetFormat,
    ) {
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
        if (associations.isEmpty()) return

        yaml.appendLine("fileAssociations:")
        for (association in associations) {
            // electron-builder uses the extension as the AppX `FileTypeAssociation Name`, which
            // the manifest schema only accepts in lower case (makeappx rejects "PDF")
            appendFileAssociation(yaml, association, lowercase = targetFormat == TargetFormat.AppX)
        }
    }

    private fun appendFileAssociation(
        yaml: StringBuilder,
        association: FileAssociation,
        lowercase: Boolean,
    ) {
        val normalizedExtension =
            association.extension.trim().removePrefix(".").let { if (lowercase) it.lowercase() else it }
        if (normalizedExtension.isBlank()) return

        yaml.appendLine("  - ext: \"$normalizedExtension\"")
        appendIfNotNull(yaml, "    name", association.description)
        appendIfNotNull(yaml, "    description", association.description)
        appendIfNotNull(yaml, "    icon", association.iconFile.ref())
    }

    private fun withTargetSuffix(
        artifactName: String,
        targetFormat: TargetFormat,
    ): String {
        val template = artifactName
        // Only add a format suffix for formats whose id differs from the file extension,
        // to disambiguate formats sharing .exe (nsis, nsis-web, portable)
        val needsSuffix = targetFormat in setOf(TargetFormat.Nsis, TargetFormat.NsisWeb, TargetFormat.Portable)
        if (!needsSuffix) return template
        val marker = ".\${ext}"
        val suffix = "-${targetFormat.id}"
        return if (template.contains(marker)) {
            template.replace(marker, "$suffix$marker")
        } else {
            "$template$suffix"
        }
    }

    private fun generateNsisSettings(
        yaml: StringBuilder,
        nsis: NsisSettings,
        indent: String,
        nsisInclude: File? = null,
        menuCategoryDefault: String? = null,
    ) {
        yaml.appendLine("${indent}oneClick: ${nsis.oneClick}")
        yaml.appendLine("${indent}allowElevation: ${nsis.allowElevation}")
        yaml.appendLine("${indent}perMachine: ${nsis.perMachine}")
        yaml.appendLine("${indent}allowToChangeInstallationDirectory: ${nsis.allowToChangeInstallationDirectory}")
        yaml.appendLine("${indent}createDesktopShortcut: ${nsis.createDesktopShortcut}")
        yaml.appendLine("${indent}createStartMenuShortcut: ${nsis.createStartMenuShortcut}")
        yaml.appendLine("${indent}runAfterFinish: ${nsis.runAfterFinish}")
        // windows.menuGroup is the jpackage-era name for the same concept, so it acts as
        // the default here; without it the shortcut lands in the start menu root.
        appendIfNotNull(yaml, "${indent}menuCategory", nsis.menuCategory ?: menuCategoryDefault)
        appendIfNotNull(yaml, "${indent}shortcutName", nsis.shortcutName)
        yaml.appendLine("${indent}deleteAppDataOnUninstall: ${nsis.deleteAppDataOnUninstall}")
        yaml.appendLine("${indent}warningsAsErrors: false")

        appendNsisFileSettings(yaml, nsis, indent, nsisInclude)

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

    private fun appendNsisFileSettings(
        yaml: StringBuilder,
        nsis: NsisSettings,
        indent: String,
        nsisInclude: File? = null,
    ) {
        appendIfNotNull(
            yaml,
            "${indent}installerIcon",
            nsis.installerIcon.ref(),
        )
        appendIfNotNull(
            yaml,
            "${indent}uninstallerIcon",
            nsis.uninstallerIcon.ref(),
        )
        appendIfNotNull(
            yaml,
            "${indent}license",
            nsis.license.ref(),
        )
        appendIfNotNull(
            yaml,
            "${indent}include",
            // The generated include chains the user's own script, so it wins when present.
            nsisInclude?.absolutePath
                ?: nsis.includeScript.ref(),
        )
        appendIfNotNull(
            yaml,
            "${indent}script",
            nsis.script.ref(),
        )
        appendIfNotNull(
            yaml,
            "${indent}installerHeader",
            nsis.installerHeader.ref(),
        )
        appendIfNotNull(
            yaml,
            "${indent}installerSidebar",
            nsis.installerSidebar.ref(),
        )
    }

    private fun generateAppXConfig(
        yaml: StringBuilder,
        appx: AppXSettings,
        manifest: AppXManifestFiles?,
    ) {
        yaml.appendLine("appx:")
        appendIfNotNull(yaml, "  applicationId", appx.applicationId)
        appendIfNotNull(yaml, "  displayName", appx.displayName)
        appendIfNotNull(yaml, "  identityName", appx.identityName)
        appendIfNotNull(yaml, "  publisher", appx.publisher)
        appendIfNotNull(yaml, "  publisherDisplayName", appx.publisherDisplayName)
        appx.languages?.let { languages ->
            yaml.appendLine("  languages:")
            for (lang in languages) {
                yaml.appendLine("    - \"$lang\"")
            }
        }
        if (appx.addAutoLaunchExtension) {
            yaml.appendLine("  addAutoLaunchExtension: true")
        }
        appendIfNotNull(yaml, "  backgroundColor", appx.backgroundColor)
        if (appx.showNameOnTiles) {
            yaml.appendLine("  showNameOnTiles: true")
        }
        if (appx.setBuildNumber) {
            yaml.appendLine("  setBuildNumber: true")
        }
        appendIfNotNull(yaml, "  minVersion", appx.minVersion)
        appendIfNotNull(yaml, "  maxVersionTested", appx.maxVersionTested)
        appx.capabilities?.takeIf { it.isNotEmpty() }?.let { caps ->
            yaml.appendLine("  capabilities:")
            for (cap in caps) {
                yaml.appendLine("    - \"$cap\"")
            }
        }
        // Widgets need their own template; a user template still wins (it must then declare the
        // com/uap3 namespaces and the Windows App SDK dependency itself). The staged extensions
        // already end with the user's own customExtensions.
        appendIfNotNull(yaml, "  customManifestPath", appx.customManifest.ref() ?: manifest?.template.ref())
        appendIfNotNull(yaml, "  customExtensionsPath", manifest?.extensions.ref() ?: appx.customExtensions.ref())
    }

    // Mirrors generateConfig's inputs one-to-one and is called directly by the unit tests.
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
    ) {
        yaml.appendLine("linux:")
        yaml.appendLine("  target:")
        yaml.appendLine("    - target: ${targetFormat.electronBuilderTarget}")
        yaml.appendLine("      arch: ${targetArch.id}")
        appendIfNotNull(yaml, "  executableName", executableName)
        val linuxIcon =
            linuxIconOverride ?: distributions.linux.iconFile.orNull
                ?.asFile
        appendIfNotNull(
            yaml,
            "  icon",
            linuxIcon.ref(),
        )
        // electron-builder writes the desktop entry's Categories and Comment after merging
        // desktop.entry, from linux.category and linux.description: route explicit entries
        // there so they are not silently overwritten.
        val desktopEntries = distributions.linux.appImage.desktopEntries
        appendIfNotNull(
            yaml,
            "  category",
            desktopEntries.entryValue("Categories")
                ?: distributions.linux.appCategory
                ?: distributions.linux.menuGroup,
        )
        appendIfNotNull(yaml, "  maintainer", distributions.linux.debMaintainer)
        appendIfNotNull(yaml, "  vendor", distributions.vendor)
        appendIfNotNull(yaml, "  description", desktopEntries.entryValue("Comment") ?: distributions.description)
        appendLinuxDesktopEntryConfig(yaml, distributions, startupWMClass)

        when (targetFormat) {
            TargetFormat.Deb -> {
                yaml.appendLine("deb:")
                if (distributions.linux.debDepends.isNotEmpty()) {
                    yaml.appendLine("  depends:")
                    for (dep in distributions.linux.debDepends) {
                        yaml.appendLine("    - \"$dep\"")
                    }
                }
                appendIfNotNull(yaml, "  afterInstall", linuxAfterInstallTemplate?.absolutePath)
                appendIfNotNull(yaml, "  afterRemove", linuxAfterRemoveTemplate?.absolutePath)
                appendFpmArgs(yaml, fpmArgs(distributions, rpmAutoAddDirectories = false))
            }
            TargetFormat.Rpm -> {
                yaml.appendLine("rpm:")
                if (distributions.linux.rpmRequires.isNotEmpty()) {
                    yaml.appendLine("  depends:")
                    for (dep in distributions.linux.rpmRequires) {
                        yaml.appendLine("    - \"$dep\"")
                    }
                }
                appendIfNotNull(yaml, "  afterInstall", linuxAfterInstallTemplate?.absolutePath)
                appendIfNotNull(yaml, "  afterRemove", linuxAfterRemoveTemplate?.absolutePath)
                // fpm-generated RPMs list only files, never %dir entries for the app's own
                // directory tree. The jpackage launcher (libapplauncher.so) discovers the app
                // and runtime dirs by scanning `rpm -ql <pkg>` for paths ending in /app and
                // /runtime; without directory entries those scans find nothing, so the launcher
                // cannot locate its .cfg and dies with `Error opening "<app>.cfg"` on Fedora/RHEL.
                // --rpm-auto-add-directories makes fpm own every payload directory (while still
                // excluding the standard filesystem-package dirs), mirroring what jpackage's own
                // template.spec does via `comm -23` against the filesystem package. See issue #251.
                appendFpmArgs(yaml, fpmArgs(distributions, rpmAutoAddDirectories = true))
            }
            TargetFormat.Pacman -> {
                yaml.appendLine("pacman:")
                if (distributions.linux.pacmanDepends.isNotEmpty()) {
                    yaml.appendLine("  depends:")
                    for (dep in distributions.linux.pacmanDepends) {
                        yaml.appendLine("    - \"$dep\"")
                    }
                }
                appendIfNotNull(yaml, "  afterInstall", linuxAfterInstallTemplate?.absolutePath)
                appendIfNotNull(yaml, "  afterRemove", linuxAfterRemoveTemplate?.absolutePath)
                appendFpmArgs(yaml, fpmArgs(distributions, rpmAutoAddDirectories = false))
            }
            TargetFormat.Snap -> generateSnapConfig(yaml, distributions.linux.snap, distributions.appName)
            TargetFormat.Flatpak -> generateFlatpakConfig(yaml, distributions.linux.flatpak)
            else -> {}
        }
    }

    private fun appendLinuxDesktopEntryConfig(
        yaml: StringBuilder,
        distributions: JvmApplicationDistributions,
        startupWMClass: String?,
    ) {
        val entryOverrides = linkedMapOf<String, String>()
        // Categories and Comment are emitted as linux.category / linux.description instead.
        distributions.linux.appImage.desktopEntries
            .filterKeys { key -> ELECTRON_BUILDER_OWNED_DESKTOP_KEYS.none { it.equals(key, ignoreCase = true) } }
            .let(entryOverrides::putAll)
        // On Linux productName is the filesystem-safe executable name (see generate), and
        // electron-builder derives the desktop entry's Name from it: put the display name back.
        val hasNameOverride = entryOverrides.keys.any { it.equals("Name", ignoreCase = true) }
        if (!hasNameOverride) {
            distributions.appName?.takeIf { it.isNotBlank() }?.let { entryOverrides["Name"] = it }
        }
        val hasStartupWMClassOverride =
            entryOverrides.keys.any { it.equals("StartupWMClass", ignoreCase = true) }
        if (!hasStartupWMClassOverride) {
            startupWMClass?.takeIf { it.isNotBlank() }?.let {
                entryOverrides["StartupWMClass"] = it
            }
        }

        // Auto-inject MimeType from file associations and protocols,
        // mirroring electron-builder's LinuxTargetHelper.computeDesktopEntry behavior.
        val hasMimeTypeOverride =
            entryOverrides.keys.any { it.equals("MimeType", ignoreCase = true) }
        if (!hasMimeTypeOverride) {
            val mimeTypes =
                buildList {
                    for (association in distributions.linux.fileAssociations) {
                        association.mimeType.takeIf { it.isNotBlank() }?.let { add(it) }
                    }
                    for (protocol in distributions.protocols) {
                        for (scheme in protocol.schemes) {
                            add("x-scheme-handler/$scheme")
                        }
                    }
                }
            if (mimeTypes.isNotEmpty()) {
                entryOverrides["MimeType"] = mimeTypes.joinToString(";", postfix = ";")
            }
        }

        if (entryOverrides.isEmpty()) return

        yaml.appendLine("  desktop:")
        yaml.appendLine("    entry:")
        for ((key, value) in entryOverrides) {
            yaml.appendLine("      \"${key.escapeForYamlDoubleQuotes()}\": \"${value.escapeForYamlDoubleQuotes()}\"")
        }
    }

    private fun generateSnapConfig(
        yaml: StringBuilder,
        snap: SnapSettings,
        appName: String?,
    ) {
        yaml.appendLine("snap:")
        yaml.appendLine("  confinement: ${snap.confinement.id}")
        // electron-builder defaults the title to productName, the executable name on Linux.
        appendIfNotNull(yaml, "  title", appName?.takeIf { it.isNotBlank() })
        yaml.appendLine("  grade: ${snap.grade.id}")
        appendIfNotNull(yaml, "  summary", snap.summary)
        appendIfNotNull(yaml, "  base", snap.base)
        if (snap.autoStart) {
            yaml.appendLine("  autoStart: true")
        }
        appendIfNotNull(yaml, "  compression", snap.compression?.id)
        if (snap.plugs.isNotEmpty()) {
            yaml.appendLine("  plugs:")
            for (plug in snap.plugs) {
                yaml.appendLine("    - \"${plug.id}\"")
            }
        }
    }

    private fun generateFlatpakConfig(
        yaml: StringBuilder,
        flatpak: FlatpakSettings,
    ) {
        yaml.appendLine("flatpak:")
        yaml.appendLine("  runtime: ${flatpak.runtime}")
        yaml.appendLine("  runtimeVersion: \"${flatpak.runtimeVersion}\"")
        yaml.appendLine("  sdk: ${flatpak.sdk}")
        yaml.appendLine("  branch: ${flatpak.branch}")
        appendIfNotNull(
            yaml,
            "  license",
            flatpak.license.ref(),
        )
        if (flatpak.finishArgs.isNotEmpty()) {
            yaml.appendLine("  finishArgs:")
            for (arg in flatpak.finishArgs) {
                yaml.appendLine("    - \"$arg\"")
            }
        }
    }

    internal fun generatePublishConfig(
        yaml: StringBuilder,
        publish: PublishSettings,
    ) {
        val github = publish.github
        val s3 = publish.s3
        val generic = publish.generic

        if (!github.enabled && !s3.enabled && !generic.enabled) {
            // Explicitly disable publish to prevent electron-builder from auto-detecting
            // a publish provider via GH_TOKEN/GITHUB_TOKEN env vars and .git/config,
            // which causes a crash in computeChannelNames when resolution fails.
            yaml.appendLine("publish: null")
            return
        }

        yaml.appendLine("publish:")
        if (github.enabled) {
            yaml.appendLine("  - provider: github")
            appendIfNotNull(yaml, "    owner", github.owner)
            appendIfNotNull(yaml, "    repo", github.repo)
            appendIfNotNull(yaml, "    token", secret(github.token))
            yaml.appendLine("    channel: ${github.channel.id}")
            yaml.appendLine("    releaseType: ${github.releaseType.id}")
        }
        if (s3.enabled) {
            yaml.appendLine("  - provider: s3")
            appendIfNotNull(yaml, "    bucket", s3.bucket)
            appendIfNotNull(yaml, "    region", s3.region)
            appendIfNotNull(yaml, "    path", s3.path)
            appendIfNotNull(yaml, "    acl", s3.acl)
            // Several formats (and arches) of the same OS publish to the same `<channel><osSuffix>.yml`
            // S3 key, so they would overwrite each other. Always suppress electron-builder's per-run
            // manifest upload and let the plugin publish a single merged manifest instead (the package
            // artifacts are still uploaded by electron-builder). See AbstractMergeUpdateYmlTask.
            yaml.appendLine("    publishAutoUpdate: false")
        }
        if (generic.enabled) {
            yaml.appendLine("  - provider: generic")
            appendIfNotNull(yaml, "    url", generic.url)
            yaml.appendLine("    channel: ${generic.channel.id}")
            yaml.appendLine("    useMultipleRangeRequest: ${generic.useMultipleRangeRequest}")
        }
    }

    /**
     * Resolves the identity electron-builder hands to `productbuild --sign` for the PKG installer.
     *
     * - App Store PKG: `null`. electron-builder's `pkg.ts` hardcodes `certType = "Developer ID
     *   Installer"`, so it can never match a "3rd Party Mac Developer Installer" certificate; the
     *   package task re-signs the installer with `productsign` after the build instead.
     * - Developer ID PKG: the configured signing identity with any certificate-type prefix stripped.
     *   electron-builder prepends the type itself when it looks the certificate up, and rejects a
     *   qualifier that already carries one.
     */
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

    private fun appendFpmArgs(
        yaml: StringBuilder,
        args: List<String>,
    ) {
        if (args.isEmpty()) return
        yaml.appendLine("  fpm:")
        for (arg in args) {
            yaml.appendLine("    - \"${arg.escapeForYamlDoubleQuotes()}\"")
        }
    }

    private fun appendToolsets(
        yaml: StringBuilder,
        targetFormat: TargetFormat,
    ) {
        val toolsets =
            buildList {
                // Use per-platform winCodeSign archives on Windows to avoid extraction failures
                // caused by macOS symlinks in the legacy combo archive (electron-builder#8149).
                if (currentOS == OS.Windows) add("winCodeSign" to "1.0.0")
                // The legacy (default "0.0.0") AppImage toolset embeds the old runtime, which
                // links the system's libfuse2: absent by default on current distros (Ubuntu
                // 22.04+, Fedora 36+), so the image fails to start there. This one embeds the
                // static type2-runtime, which needs only a `fusermount`/`fusermount3` binary.
                if (targetFormat == TargetFormat.AppImage) add("appimage" to APPIMAGE_TOOLSET_VERSION)
            }
        if (toolsets.isEmpty()) return
        yaml.appendLine("toolsets:")
        toolsets.forEach { (name, version) -> yaml.appendLine("  $name: \"$version\"") }
    }

    private fun Map<String, String>.entryValue(key: String): String? =
        entries.firstOrNull { it.key.equals(key, ignoreCase = true) }?.value?.takeIf { it.isNotBlank() }

    private fun appendIfNotNull(
        yaml: StringBuilder,
        key: String,
        value: String?,
    ) {
        if (value != null) {
            yaml.appendLine("$key: \"${value.escapeForYamlDoubleQuotes()}\"")
        }
    }

    private fun String.escapeForYamlDoubleQuotes(): String =
        replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("\n", "\\n")
            .replace("\r", "\\r")
            .replace("\t", "\\t")

    private companion object {
        const val REDACTED = "<redacted>"

        // Desktop entry keys electron-builder recomputes after merging linux.desktop.entry.
        val ELECTRON_BUILDER_OWNED_DESKTOP_KEYS = listOf("Categories", "Comment")
    }
}

/**
 * electron-builder `toolsets.appimage` version: "1.0.3" is the static type2-runtime (build
 * 20251108) patched for electron-builder#9598. Must be one the pinned electron-builder knows.
 */
internal const val APPIMAGE_TOOLSET_VERSION = "1.0.3"

/**
 * The AppX manifest files the task staged: the widgets template (`WindowsWidgetsPackaging`), and the
 * `<Extensions>` XML of widgets and app links (`AppXAppLinks`) followed by the user's own.
 */
internal class AppXManifestFiles(
    val template: File?,
    val extensions: File?,
)
