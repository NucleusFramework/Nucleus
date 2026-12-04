package dev.nucleusframework.desktop.application.internal

import dev.nucleusframework.desktop.application.internal.files.resolvePath
import dev.nucleusframework.packaging.DistributionsConfig
import dev.nucleusframework.packaging.ExperimentalNucleusPackagingApi
import dev.nucleusframework.packaging.WindowsWidgetDefinitionConfig
import dev.nucleusframework.packaging.WindowsWidgetsConfig
import java.io.File
import java.util.UUID
import javax.imageio.ImageIO

/**
 * Turns `windows { widgets { } }` into what the AppX needs for the Windows 11 widgets board: the
 * images, the manifest template and the `<Extensions>` XML.
 */
@OptIn(ExperimentalNucleusPackagingApi::class)
@Suppress("TooManyFunctions")
internal object WindowsWidgetsPackaging {
    /** Package-relative folder the images are staged in, under the app image's root (`app\`). */
    private const val IMAGES_DIR = "widgets"
    private const val PREVIEW_WIDTH = 300
    private const val PREVIEW_HEIGHT = 304

    // The widget provider API arrived in the Windows App SDK 1.2.
    private const val MIN_WIDGETS_MINOR = 2

    /** The identity the CLSID derives from: the AppX identity, else the package or app name. */
    fun identity(distributions: DistributionsConfig): String =
        distributions.windows.appx.identityName?.takeIf { it.isNotBlank() }
            ?: distributions.packageName?.takeIf { it.isNotBlank() }
            ?: distributions.appName?.takeIf { it.isNotBlank() }
            ?: "app"

    /** The provider name the widget picker lists: the AppX display name, else the app name. */
    fun displayName(distributions: DistributionsConfig): String =
        distributions.windows.appx.displayName?.takeIf { it.isNotBlank() }
            ?: distributions.appName?.takeIf { it.isNotBlank() }
            ?: distributions.packageName?.takeIf { it.isNotBlank() }
            ?: "Widgets"

    /** The COM CLSID of the app's widget provider: stable for a package identity, distinct across apps. */
    fun clsid(identity: String): UUID = windowsWidgetsClsid(identity)

    /** The files the electron-builder config points at. */
    class Staged(
        val manifestTemplate: File,
        val extensions: File,
    )

    /**
     * Copies the widget images into [appImageDir] and writes the manifest template and the
     * extensions XML (followed by [extraExtensions]: app links, the user's own `customExtensions`) into [workDir].
     */
    @Suppress("LongParameterList")
    fun stage(
        widgets: WindowsWidgetsConfig,
        identity: String,
        displayName: String,
        executableName: String,
        appImageDir: File,
        workDir: File,
        extraExtensions: String,
        projectDir: File? = null,
        warn: (String) -> Unit,
    ): Staged {
        val definitions = widgets.definitions
        val imagesDir = appImageDir.resolve(IMAGES_DIR).apply { deleteRecursively() }
        val paths =
            definitions.associate { widget ->
                widget.id to stageImages(widget, imagesDir.resolve(widget.id), projectDir, warn)
            }

        workDir.mkdirs()
        val runtime = windowsAppRuntime(widgets.windowsAppSdkVersion)
        val template =
            workDir.resolve("AppxManifest.xml").apply {
                writeText(
                    NucleusBundledResources
                        .readText(NucleusBundledResources.APPX_WIDGETS_MANIFEST)
                        .replace("@WINDOWS_APP_RUNTIME_NAME@", runtime.name)
                        .replace("@WINDOWS_APP_RUNTIME_MIN_VERSION@", runtime.minVersion),
                )
            }
        val extensions =
            workDir.resolve("widget-extensions.xml").apply {
                writeText(
                    extensionsXml(clsid(identity), displayName, "app\\$executableName.exe", definitions, paths) +
                        extraExtensions,
                )
            }
        return Staged(template, extensions)
    }

    /** The framework package of a Windows App SDK release, as an AppX `PackageDependency` names it. */
    data class WindowsAppRuntime(
        val name: String,
        val minVersion: String,
    )

    /**
     * Maps a Windows App SDK `major.minor` to its runtime package.
     */
    fun windowsAppRuntime(version: String): WindowsAppRuntime {
        val parts = version.trim().split('.')
        val major = parts.getOrNull(0)?.toIntOrNull()
        val minor = parts.getOrNull(1)?.toIntOrNull()
        check(parts.size == 2 && major != null && minor != null) {
            "windowsAppSdkVersion must be major.minor (\"1.8\", \"2.6\"), was \"$version\""
        }
        check(major >= 1 && (major > 1 || minor >= MIN_WIDGETS_MINOR)) {
            "Windows widgets need the Windows App SDK 1.$MIN_WIDGETS_MINOR or later, was $version"
        }
        return if (major == 1) {
            WindowsAppRuntime("Microsoft.WindowsAppRuntime.1.$minor", "${minor}000.0.0.0")
        } else {
            WindowsAppRuntime("Microsoft.WindowsAppRuntime.$major", "$major.$minor.0.0")
        }
    }

    /** One widget's images, as package-relative paths. */
    class Images(
        val icon: String,
        val preview: String,
        val previewDark: String?,
        val previewLight: String?,
    )

    private fun stageImages(
        widget: WindowsWidgetDefinitionConfig,
        dir: File,
        projectDir: File?,
        warn: (String) -> Unit,
    ): Images {
        fun stage(
            file: File,
            name: String,
        ): String {
            check(file.isFile) { "Windows widget '${widget.id}': $name not found: $file" }
            dir.mkdirs()
            file.copyTo(dir.resolve("$name.${file.extension}"), overwrite = true)
            return "app\\$IMAGES_DIR\\${widget.id}\\$name.${file.extension}"
        }

        fun required(
            file: File?,
            name: String,
        ): String = stage(file ?: error("Windows widget '${widget.id}' needs its $name image"), name)

        val iconFile = widget.iconPath?.let { resolveRel(projectDir, it) }
        val previewFile = widget.screenshotPath?.let { resolveRel(projectDir, it) }
        val previewDarkFile = widget.previewDarkPath?.let { resolveRel(projectDir, it) }
        val previewLightFile = widget.previewLightPath?.let { resolveRel(projectDir, it) }

        listOfNotNull(previewFile, previewDarkFile, previewLightFile).forEach { file ->
            checkPreviewSize(widget.id, file, warn)
        }
        return Images(
            icon = required(iconFile, "icon"),
            preview = required(previewFile, "preview"),
            previewDark = previewDarkFile?.let { stage(it, "preview-dark") },
            previewLight = previewLightFile?.let { stage(it, "preview-light") },
        )
    }

    private fun resolveRel(
        projectDir: File?,
        path: String,
    ): File = if (projectDir != null) resolvePath(projectDir, path) else File(path)

    private fun checkPreviewSize(
        id: String,
        file: File,
        warn: (String) -> Unit,
    ) {
        val image = runCatching { ImageIO.read(file) }.getOrNull() ?: return
        if (image.width != PREVIEW_WIDTH || image.height != PREVIEW_HEIGHT) {
            warn(
                "Windows widget '$id': ${file.name} is ${image.width}x${image.height}; the widgets board " +
                    "expects a ${PREVIEW_WIDTH}x$PREVIEW_HEIGHT preview of the medium widget.",
            )
        }
    }

    @Suppress("MagicNumber")
    internal fun extensionsXml(
        clsid: UUID,
        displayName: String,
        executable: String,
        definitions: List<WindowsWidgetDefinitionConfig>,
        images: Map<String, Images>,
    ): String {
        val id = clsid.toString().uppercase()
        val providerIcon = images.getValue(definitions.first().id).icon
        return buildString {
            line(8, "<!-- Windows 11 widget provider, generated by the Nucleus plugin (windows { widgets { } }). -->")
            line(8, "<com:Extension Category=\"windows.comServer\">")
            line(10, "<com:ComServer>")
            line(
                12,
                "<com:ExeServer Executable=\"${xml(executable)}\" Arguments=\"-RegisterProcessAsComServer\" " +
                    "DisplayName=\"Widget provider\">",
            )
            line(14, "<com:Class Id=\"$id\" DisplayName=\"Widget provider\" />")
            line(12, "</com:ExeServer>")
            line(10, "</com:ComServer>")
            line(8, "</com:Extension>")
            line(8, "<uap3:Extension Category=\"windows.appExtension\">")
            line(
                10,
                "<uap3:AppExtension Name=\"com.microsoft.windows.widgets\" DisplayName=\"${xml(displayName)}\" " +
                    "Id=\"NucleusWidgets\" PublicFolder=\"assets\">",
            )
            line(12, "<uap3:Properties>")
            line(14, "<WidgetProvider>")
            line(16, "<ProviderIcons><Icon Path=\"${xml(providerIcon)}\" /></ProviderIcons>")
            line(16, "<Activation><CreateInstance ClassId=\"$id\" /></Activation>")
            line(16, "<Definitions>")
            for (widget in definitions) appendDefinition(widget, images.getValue(widget.id))
            line(16, "</Definitions>")
            line(14, "</WidgetProvider>")
            line(12, "</uap3:Properties>")
            line(10, "</uap3:AppExtension>")
            line(8, "</uap3:Extension>")
        }
    }

    private fun StringBuilder.line(
        indent: Int,
        text: String,
    ) {
        append(" ".repeat(indent)).appendLine(text)
    }

    @Suppress("MagicNumber")
    private fun StringBuilder.appendDefinition(
        widget: WindowsWidgetDefinitionConfig,
        images: Images,
    ) {
        val name = xml(widget.displayName.ifBlank { widget.id })
        val description = xml(widget.description.ifBlank { name })
        val attributes =
            buildList {
                add("Id=\"${widget.id}\"")
                add("DisplayName=\"$name\"")
                add("Description=\"$description\"")
                add("AllowMultiple=\"${widget.allowMultiple}\"")
                add("IsCustomizable=\"${widget.customizable}\"")
                widget.webRequestFilter?.let { add("WebRequestFilter=\"${xml(it)}\"") }
            }
        line(18, "<Definition ${attributes.joinToString(" ")}>")
        line(20, "<Capabilities>")
        for (size in widget.sizes.distinct()) {
            line(22, "<Capability><Size Name=\"${size.lowercase()}\" /></Capability>")
        }
        line(20, "</Capabilities>")
        line(20, "<ThemeResources>")
        line(22, "<Icons><Icon Path=\"${xml(images.icon)}\" /></Icons>")
        line(22, "<Screenshots>${screenshot(images.preview, name)}</Screenshots>")
        images.previewDark?.let { line(22, themed("DarkMode", screenshot(it, name))) }
        images.previewLight?.let { line(22, themed("LightMode", screenshot(it, name))) }
        line(20, "</ThemeResources>")
        line(18, "</Definition>")
    }

    private fun themed(
        mode: String,
        screenshot: String,
    ) = "<$mode><Screenshots>$screenshot</Screenshots></$mode>"

    private fun screenshot(
        path: String,
        altText: String,
    ) = "<Screenshot Path=\"${xml(path)}\" DisplayAltText=\"$altText\" />"

    /** What the package task fingerprints: every setting the generated XML is built from. */
    fun describe(widgets: WindowsWidgetsConfig): String =
        buildString {
            appendLine("windowsAppSdkVersion=${widgets.windowsAppSdkVersion}")
            for (widget in widgets.definitions) {
                appendLine(
                    "widget ${widget.id}: name=${widget.displayName} description=${widget.description} " +
                        "sizes=${widget.sizes} customizable=${widget.customizable} " +
                        "allowMultiple=${widget.allowMultiple} webRequestFilter=${widget.webRequestFilter}",
                )
            }
        }

    /** The image files, for the package task's input files. */
    fun files(
        widgets: WindowsWidgetsConfig,
        projectDir: File? = null,
    ): List<File> =
        widgets.definitions.flatMap { widget ->
            listOfNotNull(widget.iconPath, widget.screenshotPath, widget.previewDarkPath, widget.previewLightPath)
                .map { resolveRel(projectDir, it) }
        }

    private fun xml(value: String): String =
        value
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
}
