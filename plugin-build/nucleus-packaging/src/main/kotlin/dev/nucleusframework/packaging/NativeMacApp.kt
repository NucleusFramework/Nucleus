/*
 * Copyright 2020-2022 JetBrains s.r.o. and respective authors and developers.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

package dev.nucleusframework.packaging

import dev.nucleusframework.desktop.application.dsl.DmgFormat
import dev.nucleusframework.desktop.application.internal.InfoPlistBuilder
import dev.nucleusframework.desktop.application.internal.MACOS_DMG_TITLE_BAR_HEIGHT
import dev.nucleusframework.desktop.application.internal.MacAssetsTool
import dev.nucleusframework.desktop.application.internal.PlistKeys
import dev.nucleusframework.desktop.application.internal.files.cleanDir
import dev.nucleusframework.desktop.application.internal.files.copyTree
import dev.nucleusframework.desktop.application.internal.readImageDimensions
import java.io.File

private const val KOTLIN_NATIVE_MIN_SUPPORTED_MAC_OS = "10.13"

/**
 * Inputs for [NucleusPackaging.createNativeMacAppDir], assembling a macOS `.app` bundle around
 * a Kotlin/Native executable.
 */
@ExperimentalNucleusPackagingApi
public data class NativeMacAppDirRequest(
    /** Compiled Kotlin/Native executable binary. */
    val executable: File,
    /** Launcher executable and `.icns` base name. */
    val packageName: String,
    /** `.app` bundle directory name (without `.app`); defaults to [packageName]. */
    val bundleName: String? = null,
    /** Bundle version stamped into `CFBundleShortVersionString` and `CFBundleVersion`. */
    val packageVersion: String = "1.0.0",
    /** `CFBundleIdentifier` stamped into `Info.plist`. */
    val bundleId: String = packageName,
    /** `.icns` icon file copied into `Contents/Resources`. */
    val iconFile: File? = null,
    /** Optional macOS layered `.icon` directory compiled into `Assets.car` via `actool`. */
    val layeredIconsDir: File? = null,
    /** Optional `LSApplicationCategoryType` value. */
    val appCategory: String? = null,
    /** Optional `NSHumanReadableCopyright` value. */
    val copyright: String? = null,
    /** Optional `LSMinimumSystemVersion` (defaults to `10.13`). */
    val minimumSystemVersion: String? = null,
    /** Optional Compose resources directories copied into `Contents/Resources/compose-resources`. */
    val composeResourcesDirs: List<File> = emptyList(),
    /** Output parent directory receiving `<bundleName>.app`. */
    val destinationDir: File,
    /** Scratch working directory for `actool` asset compilation. */
    val workingDir: File,
)

/**
 * Inputs for [NucleusPackaging.packageNativeMacDmg], packaging a `.app` bundle directory into a
 * macOS `.dmg` disk image using `hdiutil` and `osascript`.
 */
@ExperimentalNucleusPackagingApi
public data class NativeMacDmgRequest(
    /** Directory containing the `.app` bundle (typically [NucleusPackaging.createNativeMacAppDir]'s output root). */
    val appDir: File,
    /** Destination directory receiving `<packageName>-<packageVersion>.dmg`. */
    val destinationDir: File,
    /** Scratch working directory for temporary `.dmg` and AppleScript files. */
    val workingDir: File,
    /** Package name prefix for the generated `.dmg` filename. */
    val packageName: String,
    /** `.app` bundle directory name (without `.app`); defaults to [packageName]. */
    val bundleName: String = packageName,
    /** Package version suffix for the generated `.dmg` filename. */
    val packageVersion: String = "1.0.0",
    /** Target install directory alias shown in the Finder window (defaults to `/Applications`). */
    val installDir: String = "/Applications",
    /** Path to `hdiutil` executable. */
    val hdiutil: File = File("/usr/bin/hdiutil"),
    /** Path to `osascript` executable. */
    val osascript: File = File("/usr/bin/osascript"),
    /** Enable verbose `hdiutil` output. */
    val verbose: Boolean = false,
    /** DMG image format (`null` defaults to `UDZO`). */
    val dmgFormat: DmgFormat? = null,
    /** Icon size in pixels (`null` defaults to `72`). */
    val dmgIconSize: Int? = null,
    /** Finder window X origin (`null` defaults to `400`). */
    val dmgWindowX: Int? = null,
    /** Finder window Y origin (`null` defaults to `100`). */
    val dmgWindowY: Int? = null,
    /** Finder window width (`null` defaults to `485`). */
    val dmgWindowWidth: Int? = null,
    /** Finder window height (`null` defaults to `330`). */
    val dmgWindowHeight: Int? = null,
    /** Mounted volume title supporting `${productName}` and `${version}` placeholders. */
    val dmgTitle: String? = null,
    /** CSS hex background color (e.g. `#ffffff`). */
    val dmgBackgroundColor: String? = null,
    /** Optional DMG background image file. */
    val dmgBackgroundImage: File? = null,
    /** Custom icon positions inside the Finder window (empty uses the default two-item layout). */
    val dmgContents: List<DmgContentEntryConfig> = emptyList(),
)

@OptIn(ExperimentalNucleusPackagingApi::class)
internal object NativeMacAppStep {
    private const val DEFAULT_ICON_SIZE = 72
    private const val DEFAULT_WINDOW_X = 400
    private const val DEFAULT_WINDOW_Y = 100
    private const val DEFAULT_WINDOW_WIDTH = 485
    private const val DEFAULT_WINDOW_HEIGHT = 330
    private const val CSS_SHORT_HEX_LENGTH = 3
    private const val CSS_FULL_HEX_LENGTH = 6
    private const val HEX_RADIX = 16
    private const val APPLE_SCRIPT_RGB_SCALE = 257
    private const val IMAGE_SIZE_HEADROOM_BYTES = 10L * 1024 * 1024
    private const val MOUNT_SETTLE_DELAY_MS = 3000L

    fun createAppDir(
        request: NativeMacAppDirRequest,
        services: PackagingServices,
    ): File {
        cleanDir(request.destinationDir)
        cleanDir(request.workingDir)

        val resolvedBundleName = request.bundleName?.takeIf { it.isNotBlank() } ?: request.packageName
        val appDir = request.destinationDir.resolve("$resolvedBundleName.app").apply { mkdirs() }
        val contentsDir = appDir.resolve("Contents").apply { mkdirs() }
        val macOSDir = contentsDir.resolve("MacOS").apply { mkdirs() }
        val appResourcesDir = contentsDir.resolve("Resources").apply { mkdirs() }

        val appExecutableFile = macOSDir.resolve(request.packageName)
        request.executable.copyTo(appExecutableFile, overwrite = true)
        appExecutableFile.setExecutable(true)

        val macAssetsTool = MacAssetsTool(services.processExecutor, services.logger)
        val minSystemVersion = request.minimumSystemVersion ?: KOTLIN_NATIVE_MIN_SUPPORTED_MAC_OS
        request.layeredIconsDir?.takeIf { it.exists() }?.let { iconDir ->
            @Suppress("TooGenericExceptionCaught")
            try {
                macAssetsTool.compileAssets(
                    iconDir = iconDir,
                    workingDir = request.workingDir,
                    minimumSystemVersion = minSystemVersion,
                )
            } catch (e: Exception) {
                services.logger.warn("Can not compile layered icon: ${e.message}")
            }
        }

        if (request.iconFile != null) {
            request.iconFile.copyTo(appResourcesDir.resolve("${request.packageName}.icns"), overwrite = true)
        }

        // Create Base.lproj so macOS uses the system language for auto-added menu items.
        appResourcesDir.resolve("Base.lproj").mkdirs()

        val hasAssetsCar = macAssetsTool.assetsFile(request.workingDir).exists()
        InfoPlistBuilder().apply {
            this[PlistKeys.LSMinimumSystemVersion] = minSystemVersion
            this[PlistKeys.CFBundleDevelopmentRegion] = "English"
            this[PlistKeys.CFBundleAllowMixedLocalizations] = "true"
            this[PlistKeys.CFBundleExecutable] = appExecutableFile.name
            this[PlistKeys.CFBundleIconFile] = request.iconFile?.name
            this[PlistKeys.CFBundleIdentifier] = request.bundleId
            this[PlistKeys.CFBundleShortVersionString] = request.packageVersion
            this[PlistKeys.CFBundleVersion] = request.packageVersion
            this[PlistKeys.LSApplicationCategoryType] = request.appCategory
            this[PlistKeys.NSHumanReadableCopyright] = request.copyright
            this[PlistKeys.NSSupportsAutomaticGraphicsSwitching] = "true"
            this[PlistKeys.NSHighResolutionCapable] = "true"
            if (hasAssetsCar) {
                request.layeredIconsDir?.let {
                    this[PlistKeys.CFBundleIconName] = it.name.removeSuffix(".icon")
                }
            }
            writeToFile(contentsDir.resolve("Info.plist"))
        }

        val existingResources = request.composeResourcesDirs.filter { it.exists() }
        if (existingResources.isNotEmpty()) {
            val targetComposeRes = appResourcesDir.resolve("compose-resources").apply { mkdirs() }
            for (dir in existingResources) {
                if (dir.isDirectory) {
                    copyTree(dir, targetComposeRes)
                } else {
                    dir.copyTo(targetComposeRes.resolve(dir.name), overwrite = true)
                }
            }
        }

        val assetsCar = macAssetsTool.assetsFile(request.workingDir)
        if (assetsCar.exists()) {
            assetsCar.copyTo(appResourcesDir.resolve("Assets.car"), overwrite = true)
        }

        return appDir
    }

    fun packageDmg(
        request: NativeMacDmgRequest,
        services: PackagingServices,
    ): File {
        cleanDir(request.destinationDir)
        cleanDir(request.workingDir)

        val volumeName =
            request.dmgTitle
                ?.replace("\${productName}", request.bundleName)
                ?.replace("\${version}", request.packageVersion)
                ?: request.bundleName
        val fullPackageName = "${request.packageName}-${request.packageVersion}"
        val tmpImage = request.workingDir.resolve("$fullPackageName.tmp.dmg")
        val finalImage = request.destinationDir.resolve("$fullPackageName.dmg")

        createImage(request, services, volumeName = volumeName, imageFile = tmpImage)
        val mounted = mountImage(request, services, volumeName = volumeName, imageFile = tmpImage)
        try {
            runSetupScript(request, services, appName = request.bundleName, mounted = mounted)
        } finally {
            unmountImage(request, services, mounted)
        }
        finalizeImage(request, services, tmpImage, finalImage)
        services.logger.lifecycle("The distribution is written to ${finalImage.canonicalPath}")
        return finalImage
    }

    private fun createImage(
        request: NativeMacDmgRequest,
        services: PackagingServices,
        volumeName: String,
        imageFile: File,
    ) {
        var size = request.appDir.walk().filter { it.isFile }.sumOf { it.length() }
        size += IMAGE_SIZE_HEADROOM_BYTES

        hdiutil(
            request,
            services,
            listOf(
                "create",
                "-srcfolder",
                request.appDir.absolutePath,
                "-volname",
                volumeName,
                "-size",
                size.toString(),
                "-ov",
                imageFile.absolutePath,
                "-fs",
                "HFS+",
                "-format",
                "UDRW",
            ),
        )
    }

    private data class MountedImage(
        val device: String,
        val disk: String,
    )

    private fun mountImage(
        request: NativeMacDmgRequest,
        services: PackagingServices,
        volumeName: String,
        imageFile: File,
    ): MountedImage {
        val output =
            hdiutil(
                request,
                services,
                listOf("attach", "-readwrite", "-noverify", "-noautoopen", imageFile.absolutePath),
            )
        Thread.sleep(MOUNT_SETTLE_DELAY_MS)
        var device: String? = null
        var volume: String? = null

        for (line in output.split("\n")) {
            val volumeIndex = line.lastIndexOf("/Volumes/$volumeName")
            if (line.startsWith("/dev/") && volumeIndex > 0) {
                volume = line.substring(volumeIndex).trimEnd()
                device = line.substring(0, line.indexOfFirst(Char::isWhitespace))
            }
        }
        check(device != null && volume != null) {
            "Could not parse mounted image's device ($device) & volume ($volume) from hdiutil output:" +
                "\n=======\n" +
                output +
                "\n=======\n"
        }
        if (request.verbose) {
            services.logger.info("Mounted DMG image '$imageFile': volume '$volume', device '$device'")
        }
        return MountedImage(device = device, disk = volume.removePrefix("/Volumes/"))
    }

    private fun unmountImage(
        request: NativeMacDmgRequest,
        services: PackagingServices,
        mounted: MountedImage,
    ) {
        hdiutil(request, services, listOf("detach", mounted.device))
    }

    private fun finalizeImage(
        request: NativeMacDmgRequest,
        services: PackagingServices,
        tmpImage: File,
        finalImage: File,
    ) {
        val format = request.dmgFormat?.id ?: "UDZO"
        val args =
            mutableListOf(
                "convert",
                tmpImage.absolutePath,
                "-format",
                format,
                "-o",
                finalImage.absolutePath,
            )
        if (format == "UDZO") {
            args.addAll(listOf("-imagekey", "zlib-level=9"))
        }
        hdiutil(request, services, args)
    }

    private fun hdiutil(
        request: NativeMacDmgRequest,
        services: PackagingServices,
        args: List<String>,
    ): String {
        val allArgs = if (request.verbose) args + "-verbose" else args
        val result =
            services.processExecutor.exec(
                listOf(request.hdiutil.absolutePath) + allArgs,
                workingDir = null,
                environment = emptyMap(),
            )
        check(result.succeeded) {
            "hdiutil ${args.firstOrNull().orEmpty()} failed with exit code ${result.exitCode}:\n${result.output}"
        }
        return result.stdout
    }

    private fun runSetupScript(
        request: NativeMacDmgRequest,
        services: PackagingServices,
        appName: String,
        mounted: MountedImage,
    ) {
        val disk = mounted.disk
        val iconSize = request.dmgIconSize ?: DEFAULT_ICON_SIZE
        val winX = request.dmgWindowX ?: DEFAULT_WINDOW_X
        val winY = request.dmgWindowY ?: DEFAULT_WINDOW_Y
        var winW = request.dmgWindowWidth ?: DEFAULT_WINDOW_WIDTH
        var winH = request.dmgWindowHeight ?: DEFAULT_WINDOW_HEIGHT

        val backgroundFile = request.dmgBackgroundImage?.takeIf { it.isFile }
        var backgroundFileName: String? = null
        if (backgroundFile != null) {
            val bgDir = File("/Volumes/$disk/.background").apply { mkdirs() }
            val bgDest = File(bgDir, "background.${backgroundFile.extension}")
            backgroundFile.copyTo(bgDest, overwrite = true)
            backgroundFileName = bgDest.name

            val dimensions = readImageDimensions(backgroundFile)
            if (dimensions != null) {
                val (imgW, imgH) = dimensions
                if (winW < imgW) winW = imgW
                val requiredH = imgH + MACOS_DMG_TITLE_BAR_HEIGHT
                if (winH < requiredH) winH = requiredH
            }
        }

        val scriptBuilder = StringBuilder()
        scriptBuilder.appendLine("""tell application "Finder"""")
        scriptBuilder.appendLine("""  tell disk "$disk"""")
        scriptBuilder.appendLine("        open")
        scriptBuilder.appendLine("        set current view of container window to icon view")
        scriptBuilder.appendLine("        set toolbar visible of container window to false")
        scriptBuilder.appendLine("        set statusbar visible of container window to false")
        scriptBuilder.appendLine(
            "        set the bounds of container window to {$winX, $winY, ${winX + winW}, ${winY + winH}}",
        )
        scriptBuilder.appendLine("        set theViewOptions to the icon view options of container window")
        scriptBuilder.appendLine("        set arrangement of theViewOptions to not arranged")
        scriptBuilder.appendLine("        set icon size of theViewOptions to $iconSize")

        if (backgroundFileName != null) {
            scriptBuilder.appendLine(
                "        set background picture of theViewOptions to file \".background:$backgroundFileName\"",
            )
        } else {
            request.dmgBackgroundColor?.let { color ->
                scriptBuilder.appendLine(
                    "        set background color of theViewOptions to {${cssColorToAppleScriptRgb(color)}}",
                )
            }
        }

        appendDmgContentsScript(scriptBuilder, appName, request.installDir, request.dmgContents)

        scriptBuilder.appendLine("        update without registering applications")
        scriptBuilder.appendLine("        delay 5")
        scriptBuilder.appendLine("        close")
        scriptBuilder.appendLine("  end tell")
        scriptBuilder.appendLine("end tell")

        val setupScript =
            request.workingDir.resolve("setup-dmg.scpt").apply {
                writeText(scriptBuilder.toString())
            }
        val result =
            services.processExecutor.exec(
                listOf(request.osascript.absolutePath, setupScript.absolutePath),
                workingDir = null,
                environment = emptyMap(),
            )
        check(result.succeeded) {
            "osascript failed with exit code ${result.exitCode}:\n${result.output}"
        }
    }

    private fun appendDmgContentsScript(
        scriptBuilder: StringBuilder,
        appName: String,
        installDir: String,
        contents: List<DmgContentEntryConfig>,
    ) {
        if (contents.isEmpty()) {
            scriptBuilder.appendLine(
                "        make new alias file at container window" +
                    " to POSIX file \"$installDir\" with properties {name:\"$installDir\"}",
            )
            scriptBuilder.appendLine(
                """        set position of item "$appName" of container window to {100, 100}""",
            )
            scriptBuilder.appendLine(
                """        set position of item "$installDir" of container window to {375, 100}""",
            )
            return
        }
        for (entry in contents) {
            val entryName = entry.name ?: entry.path
            if (entryName != null) {
                scriptBuilder.appendLine(
                    "        set position of item \"$entryName\"" +
                        " of container window to {${entry.x}, ${entry.y}}",
                )
            }
        }
    }

    private fun cssColorToAppleScriptRgb(cssColor: String): String {
        val hex = cssColor.removePrefix("#")
        val (r, g, b) =
            when (hex.length) {
                CSS_SHORT_HEX_LENGTH ->
                    Triple(
                        hex.substring(0, 1).repeat(2).toInt(HEX_RADIX),
                        hex.substring(1, 2).repeat(2).toInt(HEX_RADIX),
                        hex.substring(2, CSS_SHORT_HEX_LENGTH).repeat(2).toInt(HEX_RADIX),
                    )
                CSS_FULL_HEX_LENGTH ->
                    Triple(
                        hex.substring(0, 2).toInt(HEX_RADIX),
                        hex.substring(2, 2 + 2).toInt(HEX_RADIX),
                        hex.substring(2 + 2, CSS_FULL_HEX_LENGTH).toInt(HEX_RADIX),
                    )
                else -> return "65535, 65535, 65535"
            }
        return "${r * APPLE_SCRIPT_RGB_SCALE}, ${g * APPLE_SCRIPT_RGB_SCALE}, ${b * APPLE_SCRIPT_RGB_SCALE}"
    }
}
