package dev.nucleusframework.desktop.application.internal.electronbuilder

import dev.nucleusframework.desktop.application.dsl.TargetFormat
import dev.nucleusframework.internal.utils.OS
import dev.nucleusframework.internal.utils.currentOS

/**
 * Renders `electron-builder.yml` from a build-system-agnostic [ElectronBuilderSpec].
 *
 * Shared between `:plugin` (Gradle DSL) and `:cli` (TOML/YAML config) so both produce
 * identical electron-builder configurations.
 */
public object CoreElectronBuilderConfigGenerator {
    /** Desktop entry keys that electron-builder recomputes after merging `linux.desktop.entry`. */
    public val ELECTRON_BUILDER_OWNED_DESKTOP_KEYS: List<String> = listOf("Categories", "Comment")

    /** Renders the complete `electron-builder.yml` text for [spec]. */
    public fun generate(spec: ElectronBuilderSpec): String {
        val yaml = StringBuilder()
        val targetOS = spec.targetFormat.targetOS

        yaml.appendLine("productName: \"${spec.productName.escapeForYamlDoubleQuotes()}\"")
        appendYamlIfNotNull(yaml, "appId", spec.appId)
        appendYamlIfNotNull(yaml, "copyright", spec.copyright)

        if (spec.homepage != null) {
            yaml.appendLine("extraMetadata:")
            yaml.appendLine("  homepage: ${spec.homepage}")
        }

        yaml.appendLine("directories:")
        yaml.appendLine("  output: .")

        appendYamlIfNotNull(yaml, "compression", spec.compressionId)
        yaml.appendLine("artifactName: ${withTargetSuffix(spec.artifactName, spec.targetFormat)}")
        appendFileAssociations(yaml, spec.fileAssociations, spec.targetFormat)
        appendToolsets(yaml, spec.targetFormat)

        when (targetOS) {
            OS.MacOS -> appendMacSection(yaml, spec.mac, spec.targetFormat, spec.targetArch)
            OS.Windows -> appendWindowsSection(yaml, spec.windows, spec.targetFormat, spec.targetArch)
            OS.Linux -> appendLinuxSection(yaml, spec.linux, spec.targetFormat, spec.targetArch)
        }

        appendProtocols(yaml, spec.protocols)
        appendPublishSection(yaml, spec.publish)
        return yaml.toString()
    }

    /** Renders only the `mac:` + `dmg:`/`pkg:` sections (for modular testing and reuse). */
    public fun renderMacSection(
        yaml: StringBuilder,
        mac: EbMacSpec,
        targetFormat: TargetFormat,
        targetArch: dev.nucleusframework.internal.utils.Arch,
    ): Unit = appendMacSection(yaml, mac, targetFormat, targetArch)

    /** Renders only the `win:` + format-specific Windows sections. */
    public fun renderWindowsSection(
        yaml: StringBuilder,
        windows: EbWindowsSpec,
        targetFormat: TargetFormat,
        targetArch: dev.nucleusframework.internal.utils.Arch,
    ): Unit = appendWindowsSection(yaml, windows, targetFormat, targetArch)

    /** Renders only the `linux:` + format-specific Linux sections. */
    public fun renderLinuxSection(
        yaml: StringBuilder,
        linux: EbLinuxSpec,
        targetFormat: TargetFormat,
        targetArch: dev.nucleusframework.internal.utils.Arch,
    ): Unit = appendLinuxSection(yaml, linux, targetFormat, targetArch)

    /** Renders only the `publish:` section. */
    public fun renderPublishSection(
        yaml: StringBuilder,
        publish: EbPublishSpec,
    ): Unit = appendPublishSection(yaml, publish)

    /**
     * Appends a format disambiguation suffix (`-nsis`, `-nsis-web`, `-portable`) to [artifactName]
     * for Windows `.exe`-producing formats whose target id differs from their file extension.
     */
    public fun withTargetSuffix(
        artifactName: String,
        targetFormat: TargetFormat,
    ): String {
        val needsSuffix = targetFormat in setOf(TargetFormat.Nsis, TargetFormat.NsisWeb, TargetFormat.Portable)
        if (!needsSuffix) return artifactName
        val marker = ".\${ext}"
        val suffix = "-${targetFormat.id}"
        return if (artifactName.contains(marker)) {
            artifactName.replace(marker, "$suffix$marker")
        } else {
            "$artifactName$suffix"
        }
    }

    /**
     * Computes Linux `desktop.entry` map from explicit overrides, display [appName],
     * [startupWMClass], [fileAssociationMimeTypes], and [protocolSchemes].
     */
    public fun buildLinuxDesktopEntries(
        explicitEntries: Map<String, String>,
        appName: String?,
        startupWMClass: String?,
        fileAssociationMimeTypes: List<String>,
        protocolSchemes: List<String>,
    ): Map<String, String> {
        val entryOverrides = linkedMapOf<String, String>()
        explicitEntries
            .filterKeys { key -> ELECTRON_BUILDER_OWNED_DESKTOP_KEYS.none { it.equals(key, ignoreCase = true) } }
            .let(entryOverrides::putAll)
        if (entryOverrides.keys.none { it.equals("Name", ignoreCase = true) }) {
            appName?.takeIf { it.isNotBlank() }?.let { entryOverrides["Name"] = it }
        }
        if (entryOverrides.keys.none { it.equals("StartupWMClass", ignoreCase = true) }) {
            startupWMClass?.takeIf { it.isNotBlank() }?.let { entryOverrides["StartupWMClass"] = it }
        }
        if (entryOverrides.keys.none { it.equals("MimeType", ignoreCase = true) }) {
            val mimeTypes =
                buildList {
                    fileAssociationMimeTypes.filter { it.isNotBlank() }.forEach(::add)
                    protocolSchemes.filter { it.isNotBlank() }.forEach { add("x-scheme-handler/$it") }
                }
            if (mimeTypes.isNotEmpty()) {
                entryOverrides["MimeType"] = mimeTypes.joinToString(";", postfix = ";")
            }
        }
        return entryOverrides
    }

    private fun appendFileAssociations(
        yaml: StringBuilder,
        associations: List<EbFileAssociationSpec>,
        targetFormat: TargetFormat,
    ) {
        if (associations.isEmpty()) return
        val lowercase = targetFormat == TargetFormat.AppX
        yaml.appendLine("fileAssociations:")
        for (association in associations) {
            val normalizedExtension =
                association.extension.trim().removePrefix(".").let { if (lowercase) it.lowercase() else it }
            if (normalizedExtension.isBlank()) continue
            yaml.appendLine("  - ext: \"$normalizedExtension\"")
            appendYamlIfNotNull(yaml, "    name", association.description)
            appendYamlIfNotNull(yaml, "    description", association.description)
            appendYamlIfNotNull(yaml, "    mimeType", association.mimeType)
            appendYamlIfNotNull(yaml, "    icon", association.iconPath)
        }
    }

    private fun appendToolsets(
        yaml: StringBuilder,
        targetFormat: TargetFormat,
    ) {
        val toolsets =
            buildList {
                if (currentOS == OS.Windows) add("winCodeSign" to "1.0.0")
                if (targetFormat == TargetFormat.AppImage) add("appimage" to APPIMAGE_TOOLSET_VERSION)
            }
        if (toolsets.isEmpty()) return
        yaml.appendLine("toolsets:")
        toolsets.forEach { (name, version) -> yaml.appendLine("  $name: \"$version\"") }
    }

    private fun appendProtocols(
        yaml: StringBuilder,
        protocols: List<EbProtocolSpec>,
    ) {
        if (protocols.isEmpty()) return
        yaml.appendLine("protocols:")
        for (protocol in protocols) {
            yaml.appendLine("  - name: \"${protocol.name.escapeForYamlDoubleQuotes()}\"")
            yaml.appendLine("    schemes:")
            for (scheme in protocol.schemes) {
                yaml.appendLine("      - \"${scheme.escapeForYamlDoubleQuotes()}\"")
            }
        }
    }
}
