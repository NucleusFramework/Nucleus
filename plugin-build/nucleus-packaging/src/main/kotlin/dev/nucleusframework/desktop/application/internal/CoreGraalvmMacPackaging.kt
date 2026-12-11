package dev.nucleusframework.desktop.application.internal

import dev.nucleusframework.desktop.application.internal.InfoPlistBuilder.InfoPlistValue.InfoPlistListValue
import dev.nucleusframework.desktop.application.internal.InfoPlistBuilder.InfoPlistValue.InfoPlistMapValue
import dev.nucleusframework.desktop.application.internal.InfoPlistBuilder.InfoPlistValue.InfoPlistStringValue
import dev.nucleusframework.desktop.application.internal.files.cleanDir
import dev.nucleusframework.desktop.application.internal.files.copyTree
import dev.nucleusframework.desktop.application.internal.files.shipsSkikoBesideExecutable
import dev.nucleusframework.desktop.application.internal.files.uniqueFileName
import dev.nucleusframework.internal.utils.Arch
import dev.nucleusframework.internal.utils.OS
import dev.nucleusframework.packaging.ExperimentalNucleusPackagingApi
import dev.nucleusframework.packaging.FileAssociationConfig
import dev.nucleusframework.packaging.MacAppExtensionConfig
import dev.nucleusframework.packaging.NucleusLogger
import dev.nucleusframework.packaging.PackagingConfig
import dev.nucleusframework.packaging.ProcessExecutor
import dev.nucleusframework.packaging.UrlProtocolConfig
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

private const val DEFAULT_MAC_ICON_NAME = "default-icon-mac.icns"

/** macOS `.app` and sandboxed Mac App Store `.app` staging for GraalVM native images. */
@OptIn(ExperimentalNucleusPackagingApi::class)
internal object CoreGraalvmMacPackaging {
    /** Stages the macOS `.app` bundle directory (`<macBundleName>.app`) matching `:plugin` behavior. */
    @Suppress("LongParameterList")
    fun stageMacOsAppBundle(
        config: PackagingConfig,
        graalHome: File,
        compiledBinary: File,
        uberJar: File,
        unpackedLibsDir: File,
        appResourcesDir: File?,
        preparedAppResources: Boolean,
        outputRootDir: File,
        imageName: String,
        macBundleName: String,
        bundleDisplayName: String,
        shortVersion: String,
        buildVersion: String,
        arch: Arch,
        macAppExtensions: List<MacAppExtensionConfig>,
        exec: ProcessExecutor,
        logger: NucleusLogger,
    ): File {
        cleanDir(outputRootDir)
        val bundleDir = outputRootDir.resolve("$macBundleName.app")
        val contentsDir = bundleDir.resolve("Contents")
        val macosDir = contentsDir.resolve("MacOS").apply { mkdirs() }
        val macosLibDir = macosDir.resolve("lib").apply { mkdirs() }
        val resourcesDir = contentsDir.resolve("Resources").apply { mkdirs() }

        val destBinary = macosDir.resolve(imageName)
        compiledBinary.copyTo(destBinary, overwrite = true)
        destBinary.setExecutable(true, false)

        val headless = config.graalvm.headless
        if (!headless) {
            CoreGraalvmPackaging.copyGuiCompanionLibs(
                graalHome,
                macosDir,
                os = OS.MacOS,
                nativeImageOutputDir = compiledBinary.parentFile,
            )
            graalHome
                .resolve("lib/fontconfig.properties.src")
                .takeIf { it.isFile }
                ?.copyTo(resourcesDir.resolve("fontconfig.properties"), overwrite = true)
        }
        if (shipsSkikoBesideExecutable(OS.MacOS, headless)) {
            CoreGraalvmPackaging.extractSkikoAndIcuForGraalvm(uberJar, macosDir, os = OS.MacOS, arch = arch)
        }
        if (unpackedLibsDir.isDirectory) {
            copyTree(unpackedLibsDir, macosDir)
        }
        if (appResourcesDir != null && appResourcesDir.isDirectory) {
            if (preparedAppResources) {
                copyTree(appResourcesDir, macosDir)
            } else {
                CoreGraalvmPackaging.stageAppResourcesLayered(appResourcesDir, macosDir, OS.MacOS, arch)
            }
        }

        stripMacOsDylibs(macosDir, logger)
        // MacOS/lib holds Skiko, which ships with its local symbol table (~2.4 MB on arm64).
        stripMacOsDylibs(macosLibDir, logger)

        val minVersion = config.graalvm.macOS.minimumSystemVersion
        val sdkVersion = config.graalvm.macOS.macOsSdkVersion
        patchMacOsBuildVersions(listOf(macosDir, macosLibDir), minVersion, sdkVersion, logger)

        val dylibs =
            listOf(macosDir, macosLibDir).flatMap { dir ->
                dir
                    .listFiles { file -> file.isFile && file.extension == "dylib" }
                    ?.sortedBy { it.name }
                    .orEmpty()
            }
        if (dylibs.isNotEmpty()) {
            execChecked(
                exec,
                listOf("codesign", "--force", "--sign", "-") + dylibs.map { it.absolutePath },
                "codesign",
            )
        }

        exec.exec(
            listOf("install_name_tool", "-add_rpath", "@executable_path/.", destBinary.absolutePath),
            null,
            emptyMap(),
        )
        execChecked(exec, listOf("strip", "-x", destBinary.absolutePath), "strip")

        writeMacOsInfoPlistAndIcons(
            config = config,
            contentsDir = contentsDir,
            resourcesDir = resourcesDir,
            imageName = imageName,
            bundleDisplayName = bundleDisplayName,
            shortVersion = shortVersion,
            buildVersion = buildVersion,
            minVersion = minVersion,
        )

        execChecked(
            exec,
            listOf("codesign", "--force", "--deep", "--sign", "-", bundleDir.absolutePath),
            "codesign",
        )

        if (macAppExtensions.isNotEmpty()) {
            embedAndSignMacAppExtensions(bundleDir, macAppExtensions, exec)
        }

        return destBinary
    }

    /** Derives the sandboxed (Mac App Store) `.app` bundle from an existing regular `.app` bundle. */
    @Suppress("LongParameterList")
    fun assembleSandboxedMacApp(
        regularAppRoot: File,
        bundleName: String,
        executableName: String,
        sandboxedBinary: File,
        nativeLibsDir: File,
        sandboxManifest: File,
        entitlementsFile: File?,
        provisioningProfile: File?,
        minimumSystemVersion: String,
        sdkVersion: String,
        destinationDir: File,
        exec: ProcessExecutor,
        logger: NucleusLogger,
    ): File {
        if (destinationDir.exists()) destinationDir.deleteRecursively()
        destinationDir.mkdirs()

        val normalizedBundleName = if (bundleName.endsWith(".app")) bundleName else "$bundleName.app"
        val source = regularAppRoot.resolve(normalizedBundleName)
        check(source.isDirectory) { "No regular GraalVM app bundle at $source" }
        val app = destinationDir.resolve(normalizedBundleName)

        execChecked(exec, listOf("/usr/bin/ditto", source.absolutePath, app.absolutePath), "ditto")
        val contents = app.resolve("Contents")

        val binary = contents.resolve("MacOS/$executableName")
        Files.copy(sandboxedBinary.toPath(), binary.toPath(), StandardCopyOption.REPLACE_EXISTING)
        binary.setExecutable(true)
        patchMachOBuildVersion(binary, minimumSystemVersion, sdkVersion, logger)
        exec.exec(
            listOf("/usr/bin/install_name_tool", "-add_rpath", "@executable_path/.", binary.absolutePath),
            null,
            emptyMap(),
        )
        execChecked(exec, listOf("/usr/bin/strip", "-x", binary.absolutePath), "strip")

        val frameworks = contents.resolve("Frameworks").apply { mkdirs() }
        val libs = nativeLibsDir.listFiles { file -> file.isFile }.orEmpty().sortedBy { it.name }
        for (lib in libs) {
            val target = frameworks.resolve(lib.name)
            lib.copyTo(target, overwrite = true)
            execChecked(exec, listOf("/usr/bin/codesign", "--force", "--sign", "-", target.absolutePath), "codesign")
        }
        sandboxManifest.copyTo(contents.resolve("Resources/${sandboxManifest.name}"), overwrite = true)
        provisioningProfile?.copyTo(contents.resolve("embedded.provisionprofile"), overwrite = true)

        var tempEntitlements: File? = null
        val effectiveEntitlements =
            entitlementsFile ?: Files.createTempFile("nucleus-sandbox-entitlements-", ".plist").toFile().also {
                tempEntitlements = it
                NucleusBundledResources.extractTo(NucleusBundledResources.DEFAULT_SANDBOX_ENTITLEMENTS, it)
            }
        try {
            execChecked(
                exec,
                listOf(
                    "/usr/bin/codesign",
                    "--force",
                    "--sign",
                    "-",
                    "--entitlements",
                    effectiveEntitlements.absolutePath,
                    app.absolutePath,
                ),
                "codesign",
            )
        } finally {
            tempEntitlements?.delete()
        }
        logger.lifecycle("Sandboxed GraalVM app: $app (${libs.size} native lib(s) in Contents/Frameworks)")
        return app
    }

    @Suppress("LongParameterList")
    private fun writeMacOsInfoPlistAndIcons(
        config: PackagingConfig,
        contentsDir: File,
        resourcesDir: File,
        imageName: String,
        bundleDisplayName: String,
        shortVersion: String,
        buildVersion: String,
        minVersion: String,
    ) {
        val mac = config.nativeDistributions.macOS
        val customIcon = mac.iconFile?.takeIf { it.isNotBlank() }?.let(::File)
        val iconFileName = customIcon?.name ?: DEFAULT_MAC_ICON_NAME
        if (customIcon != null) {
            customIcon.copyTo(resourcesDir.resolve(iconFileName), overwrite = true)
        } else {
            NucleusBundledResources.extractTo(
                NucleusBundledResources.DEFAULT_ICON_MAC,
                resourcesDir.resolve(iconFileName),
            )
        }
        resourcesDir.resolve("Base.lproj").mkdirs()

        val associations = mac.fileAssociations
        val iconMapping = fileAssociationIconNames(associations, iconFileName)
        for ((sourceIconPath, targetName) in iconMapping) {
            val sourceIcon = File(sourceIconPath)
            if (sourceIcon.isFile) {
                sourceIcon.copyTo(resourcesDir.resolve(targetName.name), overwrite = true)
            }
        }

        val plist = InfoPlistBuilder(mac.extraPlistKeysRawXml)
        plist[PlistKeys.CFBundleName] = bundleDisplayName
        plist[PlistKeys.CFBundleDisplayName] = bundleDisplayName
        plist[PlistKeys.CFBundleIdentifier] = mac.bundleID
        plist[PlistKeys.CFBundleVersion] = buildVersion
        plist[PlistKeys.CFBundleShortVersionString] = shortVersion
        plist[PlistKeys.CFBundleExecutable] = imageName
        plist[PlistKeys.CFBundlePackageType] = "APPL"
        plist[PlistKeys.CFBundleInfoDictionaryVersion] = "6.0"
        plist[PlistKeys.NSHighResolutionCapable] = true
        plist[PlistKeys.NSSupportsAutomaticGraphicsSwitching] = true
        plist[PlistKeys.LSMinimumSystemVersion] = minVersion
        plist[PlistKeys.CFBundleDevelopmentRegion] = "English"
        plist[PlistKeys.CFBundleAllowMixedLocalizations] = "true"
        config.nativeDistributions.copyright?.let { plist[PlistKeys.NSHumanReadableCopyright] = it }
        plist[PlistKeys.CFBundleIconFile] = iconFileName
        if (associations.isNotEmpty()) {
            plist[PlistKeys.CFBundleDocumentTypes] = plistDocumentTypes(associations, iconMapping, iconFileName)
        }
        val urlProtocols = config.nativeDistributions.urlProtocols
        if (urlProtocols.isNotEmpty()) {
            plist[PlistKeys.CFBundleURLTypes] = plistUrlTypes(urlProtocols)
        }
        plist.writeToFile(contentsDir.resolve("Info.plist"))

        val localizationsDir = mac.infoPlistLocalizationsDir?.takeIf { it.isNotBlank() }?.let(::File)
        installInfoPlistLocalizations(
            resourcesDir = resourcesDir,
            localizationsDir = localizationsDir,
            renderedStrings = mac.infoPlistLocalizedStrings,
        )
    }

    /**
     * Embeds each `.appex` into `Contents/PlugIns/`, signs it ad-hoc inside-out and re-seals the
     * outer bundle without `--deep`. No signature carries the hardened runtime: an ad-hoc main
     * executable with it gets library validation, which has no team ID to match and so refuses
     * every bundled ad-hoc dylib (`libnucleus_tao`, `libjvm`, …). Developer ID distributions are
     * re-signed with the hardened runtime and entitlements by the packaging stage.
     */
    private fun embedAndSignMacAppExtensions(
        bundleDir: File,
        extensions: List<MacAppExtensionConfig>,
        exec: ProcessExecutor,
    ) {
        val plugInsDir = bundleDir.resolve("Contents/PlugIns").apply { mkdirs() }
        for (extension in extensions) {
            val source = File(extension.path)
            val dest = plugInsDir.resolve(source.name)
            if (dest.exists()) dest.deleteRecursively()
            execChecked(exec, listOf("cp", "-R", source.absolutePath, "$plugInsDir/"), "cp")
            extension.provisioningProfile?.takeIf { it.isNotBlank() }?.let { profile ->
                File(profile).copyTo(dest.resolve("Contents/embedded.provisionprofile"), overwrite = true)
            }
            val entitlementsArgs =
                extension.entitlementsFile
                    ?.takeIf { it.isNotBlank() }
                    ?.let { listOf("--entitlements", it) }
                    .orEmpty()
            val frameworks = dest.resolve("Contents/Frameworks")
            if (frameworks.isDirectory) {
                frameworks
                    .walkTopDown()
                    .filter { it.isFile }
                    .forEach { file ->
                        execChecked(
                            exec,
                            listOf("codesign", "--force") + entitlementsArgs +
                                listOf("--sign", "-", file.absolutePath),
                            "codesign",
                        )
                    }
            }
            execChecked(
                exec,
                listOf("codesign", "--force") + entitlementsArgs +
                    listOf("--sign", "-", dest.absolutePath),
                "codesign",
            )
        }
        execChecked(
            exec,
            listOf("codesign", "--force", "--sign", "-", bundleDir.absolutePath),
            "codesign",
        )
        execChecked(
            exec,
            listOf("codesign", "--verify", "--deep", "--strict", "--verbose=2", bundleDir.absolutePath),
            "codesign",
        )
    }

    private fun stripMacOsDylibs(
        macosDir: File,
        logger: NucleusLogger,
    ) {
        val dylibs =
            macosDir
                .listFiles { file -> file.isFile && file.extension == "dylib" }
                ?.sortedBy { it.name }
                .orEmpty()
        val successCount = dylibs.count { dylib -> stripMachOFileSafely(dylib, logger) }
        val failureCount = dylibs.size - successCount
        logger.lifecycle(
            "stripDylibs summary: total=${dylibs.size}, stripped=$successCount, keptOriginal=$failureCount",
        )
    }

    private fun patchMacOsBuildVersions(
        dirs: List<File>,
        minVersion: String,
        sdkVersion: String,
        logger: NucleusLogger,
    ) {
        val files =
            dirs
                .asSequence()
                .filter { it.isDirectory }
                .flatMap { dir -> dir.listFiles()?.asSequence().orEmpty() }
                .filter { file -> file.isFile && (file.extension == "dylib" || file.canExecute()) }
                .toList()
        val successCount = files.count { file -> patchMachOBuildVersion(file, minVersion, sdkVersion, logger) }
        val failureCount = files.size - successCount
        logger.lifecycle(
            "patchBuildVersion summary: total=${files.size}, patched=$successCount, keptOriginal=$failureCount",
        )
    }

    private fun fileAssociationIconNames(
        associations: List<FileAssociationConfig>,
        appIconFileName: String,
    ): Map<String, File> {
        val icons = associations.mapNotNull { it.iconFile?.takeIf { path -> path.isNotBlank() } }.distinct()
        if (icons.isEmpty()) return emptyMap()
        val usedNames = mutableSetOf(appIconFileName)
        val mapping = mutableMapOf<String, File>()
        for (iconPath in icons) {
            val icon = File(iconPath)
            if (icon.exists()) {
                mapping[iconPath] = File(uniqueFileName(icon, usedNames))
            }
        }
        return mapping
    }

    private fun plistUrlTypes(protocols: List<UrlProtocolConfig>): List<InfoPlistMapValue> =
        protocols.map { protocol ->
            InfoPlistMapValue(
                PlistKeys.CFBundleURLName to InfoPlistStringValue(protocol.name),
                PlistKeys.CFBundleURLSchemes to
                    InfoPlistListValue(protocol.schemes.map { InfoPlistStringValue(it) }),
            )
        }

    private fun execChecked(
        exec: ProcessExecutor,
        command: List<String>,
        toolLabel: String,
    ) {
        val res = exec.exec(command, null, emptyMap())
        check(res.succeeded) { "$toolLabel failed (exit ${res.exitCode}): ${res.output.trim()}" }
    }
}
