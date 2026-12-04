package dev.nucleusframework.desktop.application.internal.electronbuilder

import dev.nucleusframework.desktop.application.internal.CoreJson
import dev.nucleusframework.packaging.NucleusLogger
import dev.nucleusframework.packaging.ProcessExecutor
import dev.nucleusframework.desktop.application.dsl.CompressionLevel
import dev.nucleusframework.desktop.application.dsl.PolkitActionDefinition
import dev.nucleusframework.desktop.application.dsl.ReleaseChannel
import dev.nucleusframework.desktop.application.dsl.TargetFormat
import dev.nucleusframework.desktop.application.internal.LinuxUpdateHelper
import dev.nucleusframework.desktop.application.internal.UpdateYmlChecksums
import dev.nucleusframework.desktop.application.internal.UpdateYmlGenerator
import dev.nucleusframework.desktop.application.internal.files.deleteRecursivelySafe
import dev.nucleusframework.desktop.application.internal.files.normalizeSlashes
import dev.nucleusframework.internal.utils.Arch
import dev.nucleusframework.internal.utils.OS
import dev.nucleusframework.internal.utils.currentArch
import dev.nucleusframework.internal.utils.currentOS
import dev.nucleusframework.internal.utils.findExecutableInPath
import net.coobird.thumbnailator.Thumbnails
import java.awt.image.BufferedImage
import java.io.File
import java.util.Locale
import javax.imageio.ImageIO

/**
 * Shared electron-builder staging, packaging, icon/script preparation, DEB XZ recompression,
 * and auto-update manifest generation helpers shared by `:plugin` and `:cli`.
 */
@Suppress("TooManyFunctions")
internal object CoreElectronBuilderPackaging {
    /** Directory name under `outputDir` holding the provisioned electron-builder npm toolchain. */
    const val ELECTRON_BUILDER_TOOL_DIR_NAME: String = ".electron-builder-tool"
    private val POLKIT_FORMATS = setOf(TargetFormat.Deb, TargetFormat.Rpm, TargetFormat.Pacman)
    @Suppress("MagicNumber")
    private val LINUX_ICON_SIZES = listOf(16, 32, 48, 64, 128, 256, 512)
    private const val PERCENT = 100.0

    /**
     * Resolves the concrete app directory inside [appImageRoot] (checking direct app-image
     * markers first, then `<macBundleName>.app` / `<packageName>.app` / `<packageName>`, then
     * falling back to a single child directory). Returns `null` when none matches.
     */
    fun resolveAppImageDir(
        appImageRoot: File,
        packageName: String,
        macBundleName: String?,
        allowDirectRoot: Boolean = true,
    ): File? {
        if (!appImageRoot.isDirectory) return null
        val isDirectRoot =
            appImageRoot.resolve("bin").isDirectory || appImageRoot.resolve("Contents").isDirectory
        if (allowDirectRoot && isDirectRoot) {
            return appImageRoot
        }
        val bundleName = macBundleName?.takeIf { it.isNotBlank() }
        return when {
            currentOS == OS.MacOS && bundleName != null && appImageRoot.resolve("$bundleName.app").isDirectory ->
                appImageRoot.resolve("$bundleName.app")
            currentOS == OS.MacOS && appImageRoot.resolve("$packageName.app").isDirectory ->
                appImageRoot.resolve("$packageName.app")
            appImageRoot.resolve(packageName).isDirectory -> appImageRoot.resolve(packageName)
            else -> appImageRoot.listFiles()?.singleOrNull { it.isDirectory }
        }
    }

    /**
     * Name the task-private copy of [source] must carry under `.app-image/` (on macOS uses
     * `<macBundleName>.app` when configured).
     */
    fun resolveWorkingAppDirName(
        source: File,
        macBundleName: String?,
    ): String {
        if (currentOS != OS.MacOS) return source.name
        val bundleName = macBundleName?.takeIf { it.isNotBlank() } ?: return source.name
        return "$bundleName.app"
    }

    /**
     * Resolves the electron-builder `productName`: macOS bundle name wins on macOS, Linux
     * executable name wins on Linux, then [appName], [packageName], and [executableName].
     */
    fun resolveProductName(
        targetOS: OS,
        macBundleName: String?,
        executableName: String?,
        appName: String?,
        packageName: String?,
    ): String? =
        macBundleName?.takeIf { targetOS == OS.MacOS && it.isNotBlank() }
            ?: (if (targetOS == OS.Linux) executableName?.takeIf { it.isNotBlank() } else null)
            ?: appName?.takeIf { it.isNotBlank() }
            ?: packageName?.takeIf { it.isNotBlank() }
            ?: executableName?.takeIf { it.isNotBlank() }

    /**
     * Resolves the electron-builder / Flathub `appId` for [targetOS], preferring [macBundleId] on
     * macOS and [linuxAppId] on Linux before falling back to `com.app.<fallbackPackageName>`.
     */
    fun resolveAppId(
        targetOS: OS,
        macBundleId: String? = null,
        linuxAppId: String? = null,
        fallbackPackageName: String?,
    ): String? =
        when (targetOS) {
            OS.MacOS ->
                macBundleId?.takeIf { it.isNotBlank() }
                    ?: fallbackPackageName?.takeIf { it.isNotBlank() }?.let { "com.app.$it" }
            OS.Linux ->
                linuxAppId?.takeIf { it.isNotBlank() }
                    ?: fallbackPackageName?.takeIf { it.isNotBlank() }?.let { "com.app.$it" }
            OS.Windows -> fallbackPackageName?.takeIf { it.isNotBlank() }?.let { "com.app.$it" }
        }

    /**
     * Resolves the Linux `executableName` handed to electron-builder.
     * For [TargetFormat.Snap], a non-blank [snapName] overrides [executableName].
     */
    fun resolveLinuxExecutableName(
        targetFormat: TargetFormat,
        snapName: String?,
        executableName: String?,
    ): String? =
        if (targetFormat == TargetFormat.Snap && !snapName.isNullOrBlank()) snapName else executableName

    /** Normalizes [name] into a valid npm package name for `package.json`. */
    fun toNpmPackageName(name: String): String =
        name
            .lowercase(Locale.ROOT)
            .replace(Regex("[^a-z0-9._-]"), "-")
            .trim('-')
            .ifBlank { "app" }

    /** Metadata written into `package.json` for `electron-builder --project`. */
    data class PackageJsonMetadata(
        val rawName: String,
        val version: String?,
        val description: String?,
        val vendor: String?,
        val homepage: String? = null,
        val githubOwner: String? = null,
        val githubRepo: String? = null,
    )

    /**
     * Writes `package.json` inside [outputDir] for electron-builder (`--project`).
     * Always rewritten so stale `name` values from earlier builds do not stick.
     */
    fun writePackageJson(
        outputDir: File,
        metadata: PackageJsonMetadata,
    ): File {
        val packageJson = File(outputDir, "package.json")
        val payload =
            linkedMapOf<String, Any?>(
                "name" to toNpmPackageName(metadata.rawName),
                "version" to (metadata.version?.takeIf { it.isNotBlank() } ?: "1.0.0"),
                "description" to (metadata.description?.takeIf { it.isNotBlank() } ?: "Packaged desktop application"),
                "author" to (metadata.vendor?.takeIf { it.isNotBlank() } ?: "Unknown"),
                "private" to true,
            )
        metadata.homepage?.takeIf { it.isNotBlank() }?.let { payload["homepage"] = it }
        if (!metadata.githubOwner.isNullOrBlank() && !metadata.githubRepo.isNullOrBlank()) {
            payload["repository"] = "https://github.com/${metadata.githubOwner}/${metadata.githubRepo}.git"
        }
        packageJson.writeText(CoreJson.toPrettyJson(payload) + "\n")
        return packageJson
    }

    /** Builds the electron-builder CLI platform/target (and optional arch) flags. */
    fun buildElectronBuilderTargets(
        targetFormat: TargetFormat,
        includeArchFlag: Boolean = false,
        targetArch: Arch = currentArch,
    ): List<String> {
        val platformFlag =
            when (currentOS) {
                OS.Linux -> "--linux"
                OS.Windows -> "--win"
                OS.MacOS -> "--mac"
            }
        return buildList {
            add(platformFlag)
            add(targetFormat.electronBuilderTarget)
            if (includeArchFlag) {
                add(if (targetArch == Arch.Arm64) "--arm64" else "--x64")
            }
        }
    }

    /**
     * Creates a POSIX wrapper script named [executableName] (or npm-normalized [packageName]) at the
     * root of [appDir] on Linux that strips Chromium's `--no-sandbox` flag injected by AppRun.
     */
    fun createLinuxExecutableAlias(
        appDir: File,
        packageName: String,
        executableName: String?,
        logger: NucleusLogger,
    ) {
        if (currentOS != OS.Linux) return
        val jpackageLauncher = appDir.resolve("bin").resolve(packageName).takeIf { it.isFile }
        val graalLauncher =
            if (jpackageLauncher == null) {
                appDir.listFiles()?.firstOrNull { it.isFile && it.canExecute() && !it.name.endsWith(".so") }
            } else {
                null
            }
        val launcher = jpackageLauncher ?: graalLauncher
        if (launcher == null) {
            logger.warn(
                "Expected launcher not found in ${appDir.absolutePath}. Skipping Linux executable alias creation.",
            )
            return
        }

        val relPath = normalizeSlashes(launcher.relativeTo(appDir).path)
        val aliasName = executableName?.takeIf { it.isNotBlank() } ?: toNpmPackageName(packageName)
        val aliasFile = appDir.resolve(aliasName)
        if (aliasFile.exists()) return

        val script =
            $$"""
            #!/usr/bin/env sh
            SCRIPT="$0"
            while [ -L "$SCRIPT" ]; do
              TARGET="$(readlink "$SCRIPT")"
              case "$TARGET" in
                /*) SCRIPT="$TARGET" ;;
                *) SCRIPT="$(dirname "$SCRIPT")/$TARGET" ;;
              esac
            done
            DIR="$(cd "$(dirname "$SCRIPT")" && pwd)"
            # electron-builder's AppImage AppRun injects --no-sandbox when unprivileged user
            # namespaces are unavailable (the Ubuntu 24.04+ default), on the assumption the
            # binary is Chromium/Electron. This is a JVM/native app with no such sandbox, and
            # its launcher may abort on the unknown option, so drop the flag before delegating.
            for arg in "$@"; do
              shift
              [ "$arg" = "--no-sandbox" ] && continue
              set -- "$@" "$arg"
            done
            exec "$DIR/$$relPath" "$@"
            """.trimIndent() + "\n"

        aliasFile.writeText(script)
        aliasFile.setReadable(true, false)
        aliasFile.setWritable(false, false)
        aliasFile.setWritable(true, true)
        aliasFile.setExecutable(true, false)
        logger.info("Created Linux launcher alias: ${aliasFile.absolutePath}")
    }

    /** Generates 16..512px PNG icon set from a [BufferedImage] into [outputDir]`/`[dirName]. */
    fun writeLinuxIconSet(
        source: BufferedImage,
        outputDir: File,
        dirName: String = "linux-icons",
    ): File {
        val iconsDir = outputDir.resolve(dirName)
        deleteRecursivelySafe(iconsDir)
        iconsDir.mkdirs()
        for (size in LINUX_ICON_SIZES) {
            val resized =
                Thumbnails
                    .of(source)
                    .forceSize(size, size)
                    .imageType(BufferedImage.TYPE_INT_ARGB)
                    .asBufferedImage()
            ImageIO.write(resized, "png", iconsDir.resolve("${size}x$size.png"))
        }
        return iconsDir
    }

    /** Resizes [iconFile] (when it is a readable PNG) into a multi-resolution Linux icon directory. */
    fun prepareLinuxIconSet(
        iconFile: File?,
        outputDir: File,
        logger: NucleusLogger,
        dirName: String = "linux-icons",
    ): File? {
        if (currentOS != OS.Linux || iconFile == null) return null
        if (!iconFile.isFile) {
            logger.warn("Linux icon file not found: ${iconFile.absolutePath}")
            return null
        }
        if (!iconFile.extension.equals("png", ignoreCase = true)) {
            return iconFile
        }
        val source = ImageIO.read(iconFile)
        if (source == null) {
            logger.warn("Unable to read Linux icon: ${iconFile.absolutePath}")
            return iconFile
        }
        val iconsDir = writeLinuxIconSet(source, outputDir, dirName)
        logger.info("Generated Linux icon set at: ${iconsDir.absolutePath}")
        return iconsDir
    }

    /** Writes `after-install-nucleus.tpl` when [targetFormat] uses Linux maintainer scripts. */
    fun prepareLinuxAfterInstallTemplate(
        outputDir: File,
        targetFormat: TargetFormat,
        silentUpdate: Boolean,
        polkitActions: List<PolkitActionDefinition>,
        userScript: String?,
        logger: NucleusLogger,
    ): File? {
        if (currentOS != OS.Linux || targetFormat !in POLKIT_FORMATS) return null
        val templateFile = outputDir.resolve("after-install-nucleus.tpl")
        templateFile.writeText(
            LinuxUpdateHelper.composeAfterInstallScript(
                silentUpdate = silentUpdate,
                userScript = userScript,
                polkitActions = polkitActions,
            ),
        )
        logger.info("Generated Linux after-install template at: ${templateFile.absolutePath}")
        return templateFile
    }

    /** Writes `after-remove-nucleus.tpl` when silent update, polkit actions, or [userScript] are active. */
    fun prepareLinuxAfterRemoveTemplate(
        outputDir: File,
        targetFormat: TargetFormat,
        silentUpdate: Boolean,
        polkitActions: List<PolkitActionDefinition>,
        userScript: String?,
        logger: NucleusLogger,
    ): File? {
        if (currentOS != OS.Linux || targetFormat !in POLKIT_FORMATS) return null
        val composed =
            LinuxUpdateHelper.composeAfterRemoveScript(silentUpdate, userScript, polkitActions) ?: return null
        val templateFile = outputDir.resolve("after-remove-nucleus.tpl")
        templateFile.writeText(composed)
        logger.info("Generated Linux after-remove template at: ${templateFile.absolutePath}")
        return templateFile
    }

    /**
     * Recompresses generated `.deb` artifacts in [outputDir] with `dpkg-deb --root-owner-group -Zxz -z9 -Sextreme`
     * when [compressionLevel] is [CompressionLevel.Ultra] and [publishFlag] is `"never"`.
     */
    fun recompressDebWithXz(
        outputDir: File,
        targetFormat: TargetFormat,
        compressionLevel: CompressionLevel?,
        publishFlag: String,
        exec: ProcessExecutor,
        logger: NucleusLogger,
    ) {
        if (currentOS != OS.Linux || targetFormat != TargetFormat.Deb) return
        if (compressionLevel != CompressionLevel.Ultra) return
        if (publishFlag != "never") {
            logger.warn(
                "Skipping xz deb recompression: electron-builder is publishing inline " +
                    "(publish != never), so the .deb has already been uploaded. Use a separate " +
                    "upload step (publish = never) to benefit from recompression.",
            )
            return
        }
        val dpkgDeb = findExecutableInPath("dpkg-deb")
        if (dpkgDeb == null) {
            logger.info("dpkg-deb not found in PATH; skipping xz deb recompression")
            return
        }
        val debs =
            outputDir
                .listFiles { f ->
                    f.isFile &&
                        f.extension.equals("deb", ignoreCase = true) &&
                        !f.name.endsWith(".xz.deb", ignoreCase = true)
                }?.toList()
                .orEmpty()
        if (debs.isEmpty()) {
            logger.info("No .deb artifact found to recompress in ${outputDir.absolutePath}")
            return
        }
        for (deb in debs) {
            recompressSingleDeb(deb, dpkgDeb, exec, logger)
        }
    }

    private fun recompressSingleDeb(
        deb: File,
        dpkgDeb: File,
        exec: ProcessExecutor,
        logger: NucleusLogger,
    ) {
        val sizeBefore = deb.length()
        val extractDir = File(deb.parentFile, "${deb.nameWithoutExtension}.xz-repack")
        val rebuilt = File(deb.parentFile, "${deb.nameWithoutExtension}.xz.deb")
        try {
            deleteRecursivelySafe(extractDir)
            if (rebuilt.exists()) rebuilt.delete()

            logger.lifecycle("Recompressing ${deb.name} with xz -9e…")
            val extractRes =
                exec.exec(
                    listOf(dpkgDeb.absolutePath, "--raw-extract", deb.absolutePath, extractDir.absolutePath),
                    workingDir = null,
                    environment = emptyMap(),
                )
            check(extractRes.succeeded) {
                "dpkg-deb --raw-extract failed for ${deb.name}: ${extractRes.output}"
            }
            val buildRes =
                exec.exec(
                    listOf(
                        dpkgDeb.absolutePath,
                        "--root-owner-group",
                        "--build",
                        "-Zxz",
                        "-z9",
                        "-Sextreme",
                        extractDir.absolutePath,
                        rebuilt.absolutePath,
                    ),
                    workingDir = null,
                    environment = emptyMap(),
                )
            check(buildRes.succeeded && rebuilt.isFile) {
                "xz deb recompression produced no output: ${rebuilt.absolutePath}\n${buildRes.output}"
            }
            verifyDeb(dpkgDeb, rebuilt, exec)

            if (rebuilt.length() >= sizeBefore) {
                logger.lifecycle(
                    "Recompressed ${deb.name} is not smaller " +
                        "(${rebuilt.length()} ≥ $sizeBefore bytes); keeping the original",
                )
                return
            }

            check(deb.delete()) { "Could not replace original deb: ${deb.absolutePath}" }
            if (!rebuilt.renameTo(deb)) {
                rebuilt.copyTo(deb, overwrite = true)
                rebuilt.delete()
            }

            refreshDebMetadata(deb, logger)

            val sizeAfter = deb.length()
            val savedPct = if (sizeBefore > 0) (sizeBefore - sizeAfter) * PERCENT / sizeBefore else 0.0
            logger.lifecycle(
                String.format(
                    Locale.ROOT,
                    "xz recompression: %s  %,d → %,d bytes (−%.1f%%)",
                    deb.name,
                    sizeBefore,
                    sizeAfter,
                    savedPct,
                ),
            )
        } finally {
            deleteRecursivelySafe(extractDir)
            if (rebuilt.exists()) rebuilt.delete()
        }
    }

    private fun verifyDeb(
        dpkgDeb: File,
        deb: File,
        exec: ProcessExecutor,
    ) {
        val infoRes = exec.exec(listOf(dpkgDeb.absolutePath, "--info", deb.absolutePath), null, emptyMap())
        check(infoRes.succeeded) { "dpkg-deb --info failed for ${deb.name}: ${infoRes.output}" }
        val contentsRes = exec.exec(listOf(dpkgDeb.absolutePath, "--contents", deb.absolutePath), null, emptyMap())
        check(contentsRes.succeeded) { "dpkg-deb --contents failed for ${deb.name}: ${contentsRes.output}" }
    }

    private fun refreshDebMetadata(
        deb: File,
        logger: NucleusLogger,
    ) {
        val blockmap = File(deb.parentFile, "${deb.name}.blockmap")
        if (blockmap.exists()) blockmap.delete()

        val newHash = UpdateYmlChecksums.sha512Base64(deb)
        val newSize = deb.length()
        val ymls =
            deb.parentFile.listFiles { f ->
                f.isFile && (f.extension == "yml" || f.extension == "yaml")
            } ?: return
        for (yml in ymls) {
            val content = yml.readText()
            if (!content.contains(deb.name)) continue
            val updated = UpdateYmlChecksums.updateYamlEntry(content, deb.name, newHash, newSize, null)
            if (updated != content) {
                yml.writeText(updated)
                logger.lifecycle("Updated auto-update manifest ${yml.name} for ${deb.name}")
            }
        }
    }

    /** Generates `latest-*.yml` in [outputDir] when [targetFormat] supports auto-update and none exists. */
    fun generateMissingUpdateYml(
        outputDir: File,
        targetFormat: TargetFormat,
        channel: ReleaseChannel,
        version: String,
        logger: NucleusLogger,
    ) {
        val extension = targetFormat.updateArtifactExtension ?: return
        val ymlFilename = targetFormat.updateYmlFilename(channel)
        UpdateYmlGenerator.generateIfMissing(
            outputDir = outputDir,
            ymlFilename = ymlFilename,
            version = version,
            logger = logger,
            artifactExtension = extension,
        )
    }
}
