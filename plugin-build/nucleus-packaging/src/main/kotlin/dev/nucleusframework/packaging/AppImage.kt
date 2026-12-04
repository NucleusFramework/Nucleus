@file:Suppress("TooManyFunctions")

package dev.nucleusframework.packaging

import dev.nucleusframework.desktop.application.dsl.CalendarInterval
import dev.nucleusframework.desktop.application.dsl.LaunchAgentSpec
import dev.nucleusframework.desktop.application.internal.APP_EXECUTABLE_TYPE
import dev.nucleusframework.desktop.application.internal.APP_ID
import dev.nucleusframework.desktop.application.internal.APP_RESOURCES_DIR
import dev.nucleusframework.desktop.application.internal.CoreArgFile
import dev.nucleusframework.desktop.application.internal.EXECUTABLE_TYPE_DEV
import dev.nucleusframework.desktop.application.internal.InfoPlistBuilder
import dev.nucleusframework.desktop.application.internal.InfoPlistBuilder.InfoPlistValue.InfoPlistListValue
import dev.nucleusframework.desktop.application.internal.InfoPlistBuilder.InfoPlistValue.InfoPlistMapValue
import dev.nucleusframework.desktop.application.internal.InfoPlistBuilder.InfoPlistValue.InfoPlistStringValue
import dev.nucleusframework.desktop.application.internal.LaunchAgentPlistGenerator
import dev.nucleusframework.desktop.application.internal.LauncherClasspathOrder
import dev.nucleusframework.desktop.application.internal.MacAppLinks
import dev.nucleusframework.desktop.application.internal.MacAssetsTool
import dev.nucleusframework.desktop.application.internal.MacSigner
import dev.nucleusframework.desktop.application.internal.MacSignerImpl
import dev.nucleusframework.desktop.application.internal.MacWidgetsPackaging
import dev.nucleusframework.desktop.application.internal.MsvcRedistLocator
import dev.nucleusframework.desktop.application.internal.NoCertificateSigner
import dev.nucleusframework.desktop.application.internal.NucleusBundledResources
import dev.nucleusframework.desktop.application.internal.NucleusOptimization
import dev.nucleusframework.desktop.application.internal.PathingJarClasspath
import dev.nucleusframework.desktop.application.internal.PlistKeys
import dev.nucleusframework.desktop.application.internal.SKIKO_LIBRARY_PATH
import dev.nucleusframework.desktop.application.internal.SandboxMarkers
import dev.nucleusframework.desktop.application.internal.defaultDesktopJvmArgs
import dev.nucleusframework.desktop.application.internal.electronbuilder.CoreElectronBuilderPackaging
import dev.nucleusframework.desktop.application.internal.files.FileCopyingProcessor
import dev.nucleusframework.desktop.application.internal.files.MacJarSignFileCopyingProcessor
import dev.nucleusframework.desktop.application.internal.files.NUCLEUS_BUNDLED_NATIVES_MARKER
import dev.nucleusframework.desktop.application.internal.files.NUCLEUS_NATIVE_LIBRARY_PATH
import dev.nucleusframework.desktop.application.internal.files.SimpleFileCopyingProcessor
import dev.nucleusframework.desktop.application.internal.files.cleanDir
import dev.nucleusframework.desktop.application.internal.files.copyTree
import dev.nucleusframework.desktop.application.internal.files.hasZipEntry
import dev.nucleusframework.desktop.application.internal.files.isDylibPath
import dev.nucleusframework.desktop.application.internal.files.isJarFile
import dev.nucleusframework.desktop.application.internal.files.jarContainsSkikoNative
import dev.nucleusframework.desktop.application.internal.files.mangledName
import dev.nucleusframework.desktop.application.internal.files.nucleusNativeDir
import dev.nucleusframework.desktop.application.internal.files.nucleusNativeEntries
import dev.nucleusframework.desktop.application.internal.files.nucleusPackagingOnlyEntries
import dev.nucleusframework.desktop.application.internal.files.resolvePath
import dev.nucleusframework.desktop.application.internal.files.sanitizeFileName
import dev.nucleusframework.desktop.application.internal.files.uniqueFileName
import dev.nucleusframework.desktop.application.internal.files.unpackNucleusNativeLibs
import dev.nucleusframework.desktop.application.internal.files.unpackSkikoNatives
import dev.nucleusframework.desktop.application.internal.findLauncherCfg
import dev.nucleusframework.desktop.application.internal.installInfoPlistLocalizations
import dev.nucleusframework.desktop.application.internal.jpackageAppVersion
import dev.nucleusframework.desktop.application.internal.patchMachOBuildVersion
import dev.nucleusframework.desktop.application.internal.plistDocumentTypes
import dev.nucleusframework.desktop.application.internal.renameMacAppBundle
import dev.nucleusframework.desktop.application.internal.resolveMacBundleName
import dev.nucleusframework.desktop.application.internal.validation.validateMacOSSigningSettings
import dev.nucleusframework.internal.utils.jvmToolPath
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.Calendar
import kotlin.io.path.isExecutable
import kotlin.io.path.isRegularFile

/**
 * Inputs for [NucleusPackaging.createAppImage], building a self-contained `jpackage --type app-image`
 * bundle with Nucleus native unpacking, Skiko extraction, platform resources, JVM flags, additional
 * launchers, Windows MSVC C-Runtime bundling, Linux pathing-jar collapse, and macOS post-processing
 * (bundle rename, `Assets.car`, `Info.plist` localizations, LaunchAgents, App Extensions /
 * WidgetKit, provisioning profile, vtool SDK version patching, Universal Links, and codesign).
 */
@ExperimentalNucleusPackagingApi
public data class AppImageRequest(
    /** Prepared runtime classpath JARs (from [NucleusPackaging.prepareJars] or custom steps). */
    val preparedJars: List<File>,
    /** Primary application JAR. */
    val mainJar: File,
    /** Fully qualified entry-point class name. */
    val mainClass: String,
    /** Custom JRE directory produced by [NucleusPackaging.createRuntimeImage] (or `jlink`). */
    val runtimeImageDir: File,
    /** Packaging JDK home directory providing `jpackage`. */
    val javaHome: File,
    /** Destination root directory receiving the generated app-image. */
    val outputDir: File,
    /** Scratch working directory for staged inputs, unpacked natives, and launcher properties. */
    val workDir: File,
    /** Fallback application name when `packageName` / `appName` are unset. */
    val fallbackAppName: String,
    /** Optional project root used to resolve relative icon, launcher, profile, and extension paths. */
    val projectDir: File? = null,
    /** Optional prepared application resources directory copied into `$APPDIR/resources`. */
    val appResourcesDir: File? = null,
    /** Enables store sandbox runtime properties and sandbox entitlements during macOS signing. */
    val sandboxed: Boolean = false,
    /** Optional directory containing extracted sandbox natives and `nucleus-sandbox-manifest.properties`. */
    val sandboxNativesDir: File? = null,
    /** Target operating system (defaults to the current host OS). */
    val targetOs: TargetOs = TargetOs.current(),
    /** Target CPU architecture (defaults to the current host architecture). */
    val targetArch: TargetArch = TargetArch.current(),
    /** Whether JAR filenames are content-hash mangled when staged into `--input`. */
    val mangleJarFilesNames: Boolean = true,
    /** Indicates [mainJar] is a flattened uber JAR that may embed Skiko natives. */
    val packageFromUberJar: Boolean = false,
    /** Optional classpath order (JAR filenames, first wins) restored into launcher `.cfg` files. */
    val classpathOrder: List<String> = emptyList(),
    /** Value stamped into `-Dnucleus.executable.type=` (defaults to `"dev"`). */
    val executableType: String = EXECUTABLE_TYPE_DEV,
    /** Packaging JDK major version used for macOS dylib signing compatibility checks. */
    val jdkMajorVersion: Int? = null,
    /** Optional override for jpackage `--name` (launcher executable, `.icns`, `.cfg` basename). */
    val packageNameOverride: String? = null,
    /** Optional override for jpackage `--app-version` (normalized when supplied). */
    val appVersionOverride: String? = null,
    /** Optional override for macOS `CFBundleVersion` (`packageBuildVersion`). */
    val buildVersionOverride: String? = null,
    /** Fallback version when neither [appVersionOverride] nor config sets a package version. */
    val fallbackVersion: String? = null,
    /** Optional override for jpackage `--description` (Windows Task Manager FileDescription). */
    val packageDescriptionOverride: String? = null,
    /** Optional override for the macOS `.app` bundle directory name (without `.app`). */
    val macBundleNameOverride: String? = null,
    /** Optional override for macOS `--mac-app-store` (defaults to [sandboxed]). */
    val macAppStoreOverride: Boolean? = null,
    /** Directories searched for a relative `macOS.signing.keychain` file. */
    val macKeychainSearchDirs: List<File> = emptyList(),
    /** Extra raw arguments appended to the `jpackage` invocation. */
    val extraJpackageArgs: List<String> = emptyList(),
    /** Enables verbose output from `jpackage`. */
    val verbose: Boolean = false,
)

/** Output of [NucleusPackaging.createAppImage]. */
@ExperimentalNucleusPackagingApi
public data class AppImageResult(
    /** Root destination directory passed as `jpackage --dest`. */
    val appImageRoot: File,
    /** Created application bundle directory (`<BundleName>.app` on macOS, `<AppName>/` on Linux/Windows). */
    val appDir: File,
    /** Main native launcher executable inside [appDir]. */
    val launcherExecutable: File,
    /** Launcher `.cfg` file inside [appDir], if present. */
    val cfgFile: File?,
)

/** Output of [NucleusPackaging.unpackNucleusNatives]. */
@ExperimentalNucleusPackagingApi
public data class UnpackedNativesResult(
    /** Output JARs with Nucleus JNI binaries and packaging-only entries stripped. */
    val processedJars: List<File>,
    /** Corresponding path to the primary application JAR. */
    val mainJar: File,
    /** Directory receiving extracted target-platform Nucleus native libraries. */
    val nativesDir: File,
    /** Whether any input JAR carried the Nucleus bundled-natives marker. */
    val hasBundledMarker: Boolean,
    /** Total number of native library files extracted into [nativesDir]. */
    val extractedCount: Int,
)

@OptIn(ExperimentalNucleusPackagingApi::class)
internal object AppImageStep {
    private const val MAX_JPACKAGE_VERSION_PARTS = 3

    fun stageAppResources(
        sourceDir: File,
        targetDir: File,
        targetOs: TargetOs,
        targetArch: TargetArch,
        layeredOnly: Boolean = false,
    ): File {
        check(sourceDir.isDirectory) {
            "App resources directory does not exist: ${sourceDir.absolutePath}"
        }
        targetDir.mkdirs()
        val osId = targetOs.id
        val archId = targetArch.id
        val layeredSubdirs = listOf("common", osId, "$osId-$archId")
        val hasLayeredDirs = layeredSubdirs.any { sourceDir.resolve(it).isDirectory }
        if (hasLayeredDirs || layeredOnly) {
            for (layer in layeredSubdirs) {
                val src = sourceDir.resolve(layer)
                if (src.isDirectory) copyTree(src, targetDir)
            }
        } else {
            copyTree(sourceDir, targetDir)
        }
        return targetDir
    }

    @Suppress("LongParameterList", "CyclomaticComplexMethod")
    fun unpackNucleusNatives(
        jars: List<File>,
        mainJar: File,
        outJarsDir: File,
        nativesDir: File,
        targetOs: TargetOs,
        targetArch: TargetArch,
        services: PackagingServices,
        droppedEntries: Set<String> = emptySet(),
        requireBundledMarker: Boolean = true,
        singleOutputJar: File? = null,
    ): UnpackedNativesResult {
        if (singleOutputJar == null) outJarsDir.mkdirs()
        cleanDir(nativesDir)
        val hasBundledMarker =
            jars.any { jar ->
                runCatching { jar.hasZipEntry { it == NUCLEUS_BUNDLED_NATIVES_MARKER } }.getOrDefault(false)
            }
        val platformDir = nucleusNativeDir(targetOs.toInternalOs(), targetArch.toInternalArch())

        var extractedCount = 0
        var resolvedMain = mainJar
        val outJars = mutableListOf<File>()

        for (jar in jars) {
            val declaredNatives =
                if (!requireBundledMarker || hasBundledMarker) {
                    runCatching { jar.nucleusNativeEntries() }.getOrDefault(emptySet())
                } else {
                    emptySet()
                }
            val packagingOnly = runCatching { jar.nucleusPackagingOnlyEntries() }.getOrDefault(emptySet())
            val skipJar =
                singleOutputJar == null &&
                    declaredNatives.isEmpty() &&
                    packagingOnly.isEmpty() &&
                    droppedEntries.isEmpty()
            if (skipJar) {
                outJars += jar
                continue
            }

            val destJar = singleOutputJar ?: outJarsDir.resolve(jar.name)
            val written =
                unpackNucleusNativeLibs(
                    sourceJar = jar,
                    targetJar = destJar,
                    libsDir = nativesDir,
                    platformDir = platformDir,
                    nucleusEntries = declaredNatives,
                    droppedEntries = droppedEntries,
                    packagingOnly = packagingOnly,
                )
            extractedCount += written.size - 1
            outJars += destJar
            if (jar.canonicalFile == mainJar.canonicalFile) resolvedMain = destJar
        }

        if (extractedCount > 0) {
            services.logger.info("Unpacked $extractedCount Nucleus JNI native libraries into ${nativesDir.name}")
        }
        return UnpackedNativesResult(
            processedJars = outJars,
            mainJar = resolvedMain,
            nativesDir = nativesDir,
            hasBundledMarker = hasBundledMarker,
            extractedCount = extractedCount,
        )
    }

    fun createAppImage(
        config: PackagingConfig,
        request: AppImageRequest,
        services: PackagingServices,
    ): AppImageResult {
        val work = cleanDir(request.workDir)
        val inputDir = cleanDir(work.resolve("input"))
        val jpackageResDir = cleanDir(work.resolve("jpackage-resources"))

        val macSigner = resolveMacSigner(config, request, services)
        val jdkMajorVersion =
            request.jdkMajorVersion
                ?: RuntimeImageStep.probeRuntime(request.javaHome, services).featureVersion
        val fileProcessor = createFileProcessor(request, macSigner, jdkMajorVersion, work)

        val staging = stageJpackageInputs(request, inputDir, work, fileProcessor, services)
        val jpackageName = AppImageArgsBuilder.resolveJpackageName(config, request)
        val macBundleName = AppImageArgsBuilder.resolveEffectiveMacBundleName(config, request)
        val appVersion = AppImageArgsBuilder.resolveAppVersion(config, request)
        val iconFile = AppImageArgsBuilder.resolveIcon(config, request, work)
        val iconMapping = MacJpackageResources.computeFileAssociationIcons(config, request, jpackageName)
        val javaOptions = buildJavaOptions(config, request, hasUnpackedNucleusNatives = staging.bundleNucleusNatives)
        val additionalLaunchers =
            AppImageArgsBuilder.writeAdditionalLaunchers(config.additionalLaunchers, request, work)

        MacJpackageResources.prepare(
            MacJpackageResourcesContext(
                config = config,
                request = request,
                jpackageName = jpackageName,
                appVersion = appVersion,
                jpackageResDir = jpackageResDir,
                work = work,
                iconMapping = iconMapping,
                services = services,
            ),
        )

        cleanDir(request.outputDir)
        val args =
            AppImageArgsBuilder.buildJpackageArgs(
                AppImageArgsBuilder.JpackageArgsContext(
                    config = config,
                    request = request,
                    jpackageName = jpackageName,
                    appVersion = appVersion,
                    inputDir = inputDir,
                    stagedMainJarName = staging.stagedMainJarName,
                    iconFile = iconFile,
                    jpackageResDir = jpackageResDir,
                    javaOptions = javaOptions,
                    additionalLaunchers = additionalLaunchers,
                    macSigner = macSigner,
                    work = work,
                ),
            )

        services.logger.lifecycle("Building jpackage app-image '$jpackageName' ($appVersion)...")
        val jpackageBin = jvmToolPath("jpackage", request.javaHome)
        val argsFile = work.resolve("jpackage.args.txt")
        CoreArgFile.writeArgFile(argsFile, args)
        val execResult =
            services.processExecutor.exec(
                listOf(jpackageBin.absolutePath, "@${argsFile.absolutePath}"),
                null,
                emptyMap(),
            )
        if (!execResult.succeeded) {
            error("jpackage failed with exit code ${execResult.exitCode}:\n${execResult.output.trim()}")
        }

        val stagedOrder = resolveStagedClasspathOrder(request, staging)
        LauncherClasspathOrder.apply(request.outputDir, stagedOrder, services.logger)

        AppImagePostProcessor.run(
            config = config,
            request = request,
            jpackageName = jpackageName,
            macBundleName = macBundleName,
            appVersion = appVersion,
            macSigner = macSigner,
            iconMapping = iconMapping,
            workDir = work,
            services = services,
        )

        val expectedDirName = if (request.targetOs == TargetOs.MacOS) macBundleName else jpackageName
        val appDir = locateAppDir(request.outputDir, expectedDirName)
        val launcher = locateLauncher(appDir, jpackageName, request.targetOs)
        val cfg = findLauncherCfg(appDir)
        services.logger.lifecycle("App-image ready: ${appDir.absolutePath}")
        return AppImageResult(
            appImageRoot = request.outputDir,
            appDir = appDir,
            launcherExecutable = launcher,
            cfgFile = cfg,
        )
    }

    internal fun buildJavaOptions(
        config: PackagingConfig,
        request: AppImageRequest,
        hasUnpackedNucleusNatives: Boolean,
    ): List<String> {
        val dist = config.nativeDistributions
        val opt = RunJvmArgsStep.resolveOptimizations(config)
        val internalOs = request.targetOs.toInternalOs()
        val appProps =
            AppPropertiesStep.resolve(
                config = config,
                request =
                    AppPropertiesRequest(
                        fallbackAppName = request.fallbackAppName,
                        fallbackVersion = request.fallbackVersion,
                        mainClass = request.mainClass.takeIf { it.isNotBlank() },
                        targetOs = request.targetOs,
                    ),
            )

        fun appDir(vararg pathParts: String): String {
            val separator = if (request.targetOs == TargetOs.Windows) "\\" else "/"
            return listOf("${'$'}APPDIR", *pathParts).joinToString(separator)
        }

        val explicitArgs = config.jvmArgs
        val hasExplicitGc = explicitArgs.any { it.startsWith("-XX:+Use") && it.endsWith("GC") }
        val gcArgs =
            if (hasExplicitGc) {
                emptyList()
            } else {
                NucleusOptimization.resolveGarbageCollector(config.garbageCollector, opt)?.jvmArgs.orEmpty()
            }
        val optFlags = NucleusOptimization.optimizationJvmFlags(opt, explicitArgs)
        val skikoPath =
            when {
                request.sandboxed && request.targetOs == TargetOs.MacOS -> appDir("..", "Frameworks")
                request.sandboxed -> appDir("resources")
                else -> appDir()
            }

        return buildList {
            add("-D$APP_RESOURCES_DIR=${appDir("resources")}")
            addAll(
                defaultDesktopJvmArgs(
                    includeNativeAccess = true,
                    existingArgs = explicitArgs,
                    targetOS = internalOs,
                ),
            )
            addAll(gcArgs)
            add("-D$APP_EXECUTABLE_TYPE=${request.executableType}")
            add("-D$APP_ID=${appProps.appId}")
            addAll(explicitArgs)
            addAll(optFlags)
            if (!dist.splashImage.isNullOrBlank()) {
                add("-splash:${appDir("resources", dist.splashImage)}")
            }
            if (request.sandboxed) {
                val sandboxNativePath =
                    if (request.targetOs == TargetOs.MacOS) appDir("..", "Frameworks") else appDir("resources")
                addAll(SandboxMarkers.sandboxingJvmArgs(sandboxNativePath))
            }
            add("-D$SKIKO_LIBRARY_PATH=$skikoPath")
            if (!request.sandboxed && hasUnpackedNucleusNatives) {
                add("-D$NUCLEUS_NATIVE_LIBRARY_PATH=${appDir()}")
            }
            if (request.targetOs == TargetOs.MacOS) {
                val mac = dist.macOS
                val baseName = AppImageArgsBuilder.resolveJpackageName(config, request)
                val dockName =
                    if (mac.setDockNameSameAsPackageName) {
                        mac.dockName ?: mac.packageName ?: baseName
                    } else {
                        mac.dockName ?: baseName
                    }
                add("-Xdock:name=$dockName")
            }
        }
    }

    internal fun sanitizeJpackageVersion(raw: String): String {
        val base = raw.substringBefore('-').substringBefore('+')
        val numeric = base.split('.').mapNotNull { it.toIntOrNull() }.take(MAX_JPACKAGE_VERSION_PARTS)
        val normalized =
            when {
                numeric.isEmpty() -> listOf(1, 0, 0)
                numeric.first() == 0 -> listOf(1) + numeric.drop(1)
                else -> numeric
            }
        return normalized.joinToString(".")
    }

    private fun resolveMacSigner(
        config: PackagingConfig,
        request: AppImageRequest,
        services: PackagingServices,
    ): MacSigner? {
        if (request.targetOs != TargetOs.MacOS) return null
        val mac = config.nativeDistributions.macOS
        val macAppStore = request.macAppStoreOverride ?: request.sandboxed
        return if (mac.signing.sign) {
            val searchDirs = (request.macKeychainSearchDirs + listOfNotNull(request.projectDir)).distinct()
            val validated =
                validateMacOSSigningSettings(
                    signing = mac.signing,
                    bundleID = mac.bundleID,
                    appStore = macAppStore,
                    keychainSearchDirs = searchDirs,
                    targetOs = request.targetOs.toInternalOs(),
                )
            MacSignerImpl(validated, services.processExecutor)
        } else {
            NoCertificateSigner(services.processExecutor, request.targetArch.toInternalArch())
        }
    }

    private fun createFileProcessor(
        request: AppImageRequest,
        macSigner: MacSigner?,
        jdkMajorVersion: Int,
        work: File,
    ): FileCopyingProcessor =
        if (request.targetOs == TargetOs.MacOS) {
            MacJarSignFileCopyingProcessor(
                signer = checkNotNull(macSigner) { "No macOS signer" },
                tempDir = cleanDir(work.resolve("sign-tmp")),
                jvmRuntimeVersion = jdkMajorVersion,
            )
        } else {
            SimpleFileCopyingProcessor
        }

    private data class StagedInputs(
        val stagedMainJarName: String,
        val bundleNucleusNatives: Boolean,
        val jarMapping: Map<File, List<File>>,
    )

    private fun stageJpackageInputs(
        request: AppImageRequest,
        inputDir: File,
        work: File,
        fileProcessor: FileCopyingProcessor,
        services: PackagingServices,
    ): StagedInputs {
        val internalOs = request.targetOs.toInternalOs()
        val internalArch = request.targetArch.toInternalArch()
        val platformDir = nucleusNativeDir(internalOs, internalArch)
        val jars = request.preparedJars.filter { it.isJarFile }
        val bundleNucleusNatives =
            !request.sandboxed &&
                jars.any { jar ->
                    runCatching {
                        jar.hasZipEntry { it == NUCLEUS_BUNDLED_NATIVES_MARKER }
                    }.getOrDefault(false)
                }
        val nucleusEntries: Set<String> =
            if (bundleNucleusNatives) {
                jars.flatMapTo(sortedSetOf()) { runCatching { it.nucleusNativeEntries() }.getOrDefault(emptySet()) }
            } else {
                emptySet()
            }
        val packagingOnly: Set<String> =
            if (bundleNucleusNatives) {
                jars.flatMapTo(sortedSetOf()) {
                    runCatching { it.nucleusPackagingOnlyEntries() }.getOrDefault(emptySet())
                }
            } else {
                emptySet()
            }

        val skikoTmp = cleanDir(work.resolve("skiko-tmp"))
        val nativesTmp = cleanDir(work.resolve("nucleus-natives-tmp"))
        val jarMapping = LinkedHashMap<File, List<File>>()
        var stagedMainJarName = request.mainJar.name
        var unpackedNativeCount = 0

        for (sourceFile in request.preparedJars) {
            val staged =
                stageSingleInputFile(
                    sourceFile = sourceFile,
                    request = request,
                    inputDir = inputDir,
                    skikoTmp = skikoTmp,
                    nativesTmp = nativesTmp,
                    platformDir = platformDir,
                    bundleNucleusNatives = bundleNucleusNatives,
                    nucleusEntries = nucleusEntries,
                    packagingOnly = packagingOnly,
                    fileProcessor = fileProcessor,
                )
            unpackedNativeCount += staged.unpackedCount
            jarMapping[sourceFile] = staged.copiedFiles
            if (sourceFile.canonicalFile == request.mainJar.canonicalFile) {
                stagedMainJarName = staged.copiedFiles.singleOrNull { it.isJarFile }?.name
                    ?: error("Main jar was not staged correctly: ${request.mainJar.absolutePath}")
            }
        }

        if (unpackedNativeCount > 0) {
            services.logger.info("Unpacked $unpackedNativeCount Nucleus JNI native libraries into ${inputDir.name}")
        }

        val stagedAppRes = inputDir.resolve("resources").apply { mkdirs() }
        if (request.appResourcesDir != null && request.appResourcesDir.isDirectory) {
            copyTree(request.appResourcesDir, stagedAppRes)
        }
        if (request.sandboxNativesDir != null && request.sandboxNativesDir.isDirectory) {
            copyTree(request.sandboxNativesDir, stagedAppRes)
        }
        if (request.sandboxed) {
            val icudtl = inputDir.resolve("icudtl.dat")
            if (icudtl.exists()) {
                icudtl.copyTo(stagedAppRes.resolve("icudtl.dat"), overwrite = true)
            }
        }

        return StagedInputs(
            stagedMainJarName = stagedMainJarName,
            bundleNucleusNatives = bundleNucleusNatives && unpackedNativeCount > 0,
            jarMapping = jarMapping,
        )
    }

    private data class StagedSingleResult(
        val copiedFiles: List<File>,
        val unpackedCount: Int,
    )

    @Suppress("LongParameterList")
    private fun stageSingleInputFile(
        sourceFile: File,
        request: AppImageRequest,
        inputDir: File,
        skikoTmp: File,
        nativesTmp: File,
        platformDir: String,
        bundleNucleusNatives: Boolean,
        nucleusEntries: Set<String>,
        packagingOnly: Set<String>,
        fileProcessor: FileCopyingProcessor,
    ): StagedSingleResult {
        val internalOs = request.targetOs.toInternalOs()
        val internalArch = request.targetArch.toInternalArch()
        val isMainUber = request.packageFromUberJar && sourceFile.name == request.mainJar.name
        val skikoUnpacked =
            if (jarContainsSkikoNative(sourceFile) || isMainUber && jarContainsSkikoNative(sourceFile)) {
                val jarWork = cleanDir(skikoTmp.resolve(sourceFile.mangledName()))
                unpackSkikoNatives(
                    sourceJar = sourceFile,
                    targetJar = jarWork.resolve(sourceFile.name),
                    libsDir = jarWork,
                    os = internalOs,
                    arch = internalArch,
                )
            } else {
                listOf(sourceFile)
            }

        var unpackedCount = 0
        val nucleusUnpacked =
            skikoUnpacked.flatMap { candidate ->
                val shouldUnpackNucleus =
                    bundleNucleusNatives &&
                        candidate.isJarFile &&
                        candidate.hasZipEntry { it in nucleusEntries || it in packagingOnly }
                if (!shouldUnpackNucleus) {
                    listOf(candidate)
                } else {
                    val jarWork = cleanDir(nativesTmp.resolve(candidate.mangledName()))
                    val extracted =
                        unpackNucleusNativeLibs(
                            sourceJar = candidate,
                            targetJar = jarWork.resolve(candidate.name),
                            libsDir = jarWork,
                            platformDir = platformDir,
                            nucleusEntries = nucleusEntries,
                            packagingOnly = packagingOnly,
                        )
                    unpackedCount += extracted.size - 1
                    extracted
                }
            }

        val copiedFiles =
            nucleusUnpacked.map { outFile ->
                val targetName =
                    if (request.mangleJarFilesNames && outFile.isJarFile) {
                        outFile.mangledName()
                    } else {
                        outFile.name
                    }
                val destFile = inputDir.resolve(targetName)
                fileProcessor.copy(outFile, destFile)
                destFile
            }
        return StagedSingleResult(copiedFiles, unpackedCount)
    }

    private fun resolveStagedClasspathOrder(
        request: AppImageRequest,
        staging: StagedInputs,
    ): List<String> {
        val sources = request.preparedJars
        val ordered =
            if (request.classpathOrder.isEmpty()) {
                sources
            } else {
                val rank = request.classpathOrder.withIndex().associate { (i, name) -> name to i }
                sources.sortedBy { rank[it.name] ?: Int.MAX_VALUE }
            }
        val mainSource =
            sources.firstOrNull { it.canonicalFile == request.mainJar.canonicalFile }
                ?: request.mainJar
        val mainStaged = staging.jarMapping[mainSource].orEmpty().filter { it.isJarFile }
        return (mainStaged + ordered.flatMap { staging.jarMapping[it].orEmpty() })
            .filter { it.isJarFile }
            .map { it.name }
            .distinct()
    }

}

private data class MacJpackageResourcesContext(
    val config: PackagingConfig,
    val request: AppImageRequest,
    val jpackageName: String,
    val appVersion: String,
    val jpackageResDir: File,
    val work: File,
    val iconMapping: Map<String, String>,
    val services: PackagingServices,
)

@OptIn(ExperimentalNucleusPackagingApi::class)
private object MacJpackageResources {
    private const val DEFAULT_MAC_MIN_VERSION = "10.13"

    fun computeFileAssociationIcons(
        config: PackagingConfig,
        request: AppImageRequest,
        jpackageName: String,
    ): Map<String, String> {
        if (request.targetOs != TargetOs.MacOS) return emptyMap()
        val iconPaths = config.nativeDistributions.macOS.fileAssociations.mapNotNull { it.iconFile }.distinct()
        if (iconPaths.isEmpty()) return emptyMap()
        val usedNames = mutableSetOf("$jpackageName.icns")
        val mapping = LinkedHashMap<String, String>()
        for (iconPath in iconPaths) {
            val iconFile = resolveFromProject(request.projectDir, iconPath)
            if (iconFile.exists()) {
                mapping[iconPath] = uniqueFileName(iconFile, usedNames)
            }
        }
        return mapping
    }

    fun prepare(ctx: MacJpackageResourcesContext) {
        if (ctx.request.targetOs != TargetOs.MacOS) return
        val mac = ctx.config.nativeDistributions.macOS
        val systemVersion = mac.minimumSystemVersion ?: DEFAULT_MAC_MIN_VERSION
        val assetsTool = MacAssetsTool(ctx.services.processExecutor, ctx.services.logger)

        mac.layeredIconDir?.takeIf { it.isNotBlank() }?.let { rawDir ->
            val layeredIcon = resolveFromProject(ctx.request.projectDir, rawDir)
            if (layeredIcon.exists()) {
                @Suppress("TooGenericExceptionCaught")
                try {
                    assetsTool.compileAssets(layeredIcon, ctx.work, systemVersion)
                } catch (e: Exception) {
                    ctx.services.logger.warn("Can not compile layered icon: ${e.message}")
                }
            }
        }

        val hasAssetsCar = assetsTool.assetsFile(ctx.work).exists()
        val plist = InfoPlistBuilder(mac.extraPlistKeysRawXml)
        populateMacInfoPlist(plist, ctx, hasAssetsCar)
        plist.writeToFile(ctx.jpackageResDir.resolve("Info.plist"))

        val macAppStore = ctx.request.macAppStoreOverride ?: ctx.request.sandboxed
        if (macAppStore) {
            val productDefXml =
                """
                <key>os</key>
                <array>
                <string>$systemVersion</string>
                </array>
                """.trimIndent()
            InfoPlistBuilder(productDefXml).writeToFile(ctx.jpackageResDir.resolve("product-def.plist"))
        }
    }

    private fun populateMacInfoPlist(
        plist: InfoPlistBuilder,
        ctx: MacJpackageResourcesContext,
        hasAssetsCar: Boolean,
    ) {
        val dist = ctx.config.nativeDistributions
        val mac = dist.macOS
        val macAppStore = ctx.request.macAppStoreOverride ?: ctx.request.sandboxed
        val systemVersion = mac.minimumSystemVersion ?: DEFAULT_MAC_MIN_VERSION
        val bundleId = mac.bundleID?.takeIf { it.isNotBlank() } ?: ctx.request.mainClass.substringBeforeLast(".")
        val displayName = dist.appName?.takeIf { it.isNotBlank() } ?: ctx.jpackageName
        val category =
            mac.appCategory?.takeIf { it.isNotBlank() }
                ?: if (macAppStore) "public.app-category.utilities" else "Unknown"
        val buildVersion = ctx.request.buildVersionOverride ?: mac.packageBuildVersion ?: ctx.appVersion
        val year = Calendar.getInstance().get(Calendar.YEAR)

        plist[PlistKeys.LSMinimumSystemVersion] = systemVersion
        plist[PlistKeys.CFBundleDevelopmentRegion] = "English"
        plist[PlistKeys.CFBundleAllowMixedLocalizations] = "true"
        plist[PlistKeys.CFBundleExecutable] = ctx.jpackageName
        plist[PlistKeys.CFBundleIconFile] = "${ctx.jpackageName}.icns"
        plist[PlistKeys.CFBundleIdentifier] = bundleId
        plist[PlistKeys.CFBundleInfoDictionaryVersion] = "6.0"
        plist[PlistKeys.CFBundleName] = displayName
        plist[PlistKeys.CFBundleDisplayName] = displayName
        plist[PlistKeys.CFBundlePackageType] = "APPL"
        plist[PlistKeys.CFBundleShortVersionString] = ctx.appVersion
        plist[PlistKeys.LSApplicationCategoryType] = category
        plist[PlistKeys.CFBundleVersion] = buildVersion
        plist[PlistKeys.NSHumanReadableCopyright] = dist.copyright ?: "Copyright (C) $year"
        plist[PlistKeys.NSSupportsAutomaticGraphicsSwitching] = "true"
        plist[PlistKeys.NSHighResolutionCapable] = "true"
        if (macAppStore) {
            plist[PlistKeys.ITSAppUsesNonExemptEncryption] = false
        }
        if (mac.fileAssociations.isNotEmpty()) {
            val fileMapping = ctx.iconMapping.mapValues { (_, name) -> File(name) }
            plist[PlistKeys.CFBundleDocumentTypes] =
                plistDocumentTypes(mac.fileAssociations, fileMapping, "${ctx.jpackageName}.icns")
        }
        val urlProtocols = (mac.urlProtocols + dist.urlProtocols).distinct()
        if (urlProtocols.isNotEmpty()) {
            plist[PlistKeys.CFBundleURLTypes] =
                urlProtocols.map { protocol ->
                    InfoPlistMapValue(
                        PlistKeys.CFBundleURLName to InfoPlistStringValue(protocol.name),
                        PlistKeys.CFBundleURLSchemes to
                            InfoPlistListValue(protocol.schemes.map { InfoPlistStringValue(it) }),
                    )
                }
        }
        if (hasAssetsCar) {
            mac.layeredIconDir?.takeIf { it.isNotBlank() }?.let { raw ->
                plist[PlistKeys.CFBundleIconName] = File(raw).name.removeSuffix(".icon")
            }
        }
    }
}

@OptIn(ExperimentalNucleusPackagingApi::class)
private object AppImageArgsBuilder {
    @Suppress("CyclomaticComplexMethod")
    fun buildJpackageArgs(ctx: JpackageArgsContext): List<String> {
        val req = ctx.request
        val dist = ctx.config.nativeDistributions
        val mac = dist.macOS
        val description =
            req.packageDescriptionOverride?.takeIf { it.isNotBlank() }
                ?: dist.appName?.takeIf { it.isNotBlank() }
                ?: ctx.jpackageName
        return buildList {
            addAll(listOf("--type", "app-image"))
            addAll(listOf("--dest", req.outputDir.absolutePath))
            addAll(listOf("--name", ctx.jpackageName))
            addAll(listOf("--app-version", ctx.appVersion))
            addAll(listOf("--input", ctx.inputDir.absolutePath))
            addAll(listOf("--main-jar", ctx.stagedMainJarName))
            addAll(listOf("--main-class", req.mainClass))
            addAll(listOf("--runtime-image", req.runtimeImageDir.absolutePath))
            addAll(listOf("--icon", ctx.iconFile.absolutePath))
            addAll(listOf("--description", description))
            dist.vendor?.takeIf { it.isNotBlank() }?.let { addAll(listOf("--vendor", it)) }
            dist.copyright?.takeIf { it.isNotBlank() }?.let { addAll(listOf("--copyright", it)) }
            if (ctx.jpackageResDir.listFiles()?.isNotEmpty() == true) {
                addAll(listOf("--resource-dir", ctx.jpackageResDir.absolutePath))
            }
            if (req.verbose) add("--verbose")
            ctx.javaOptions.forEach { addAll(listOf("--java-options", "'$it'")) }
            ctx.config.args.forEach { addAll(listOf("--arguments", "'$it'")) }
            ctx.additionalLaunchers.forEach { (name, prop) ->
                addAll(listOf("--add-launcher", "$name=${prop.absolutePath}"))
            }
            if (req.targetOs == TargetOs.Windows && dist.windows.console) {
                add("--win-console")
            }
            if (req.targetOs == TargetOs.MacOS) {
                mac.packageName?.takeIf { it.isNotBlank() }?.let { addAll(listOf("--mac-package-name", it)) }
                mac.bundleID?.takeIf { it.isNotBlank() }?.let { addAll(listOf("--mac-package-identifier", it)) }
                val macAppStore = req.macAppStoreOverride ?: requestSandboxed(req)
                if (macAppStore) add("--mac-app-store")
                mac.appCategory?.takeIf { it.isNotBlank() }?.let { addAll(listOf("--mac-app-category", it)) }
                val entFile = resolveMacAppEntitlements(mac, req.projectDir, req.sandboxed, ctx.work)
                addAll(listOf("--mac-entitlements", entFile.absolutePath))
                ctx.macSigner?.settings?.let { signingSettings ->
                    add("--mac-sign")
                    addAll(listOf("--mac-signing-key-user-name", signingSettings.identity))
                    signingSettings.keychain?.let { addAll(listOf("--mac-signing-keychain", it.absolutePath)) }
                    addAll(listOf("--mac-package-signing-prefix", signingSettings.prefix))
                }
            }
            addAll(req.extraJpackageArgs)
        }
    }

    private fun requestSandboxed(req: AppImageRequest): Boolean = req.macAppStoreOverride ?: req.sandboxed

    fun resolveIcon(
        config: PackagingConfig,
        request: AppImageRequest,
        workDir: File,
    ): File {
        val dist = config.nativeDistributions
        val configured =
            when (request.targetOs) {
                TargetOs.Linux -> dist.linux.iconFile
                TargetOs.MacOS -> dist.macOS.iconFile
                TargetOs.Windows -> dist.windows.iconFile
            }
        if (!configured.isNullOrBlank()) {
            val file = resolveFromProject(request.projectDir, configured)
            if (file.isFile) return file
        }
        val defaultRes = NucleusBundledResources.defaultIconFor(request.targetOs.toInternalOs())
        return NucleusBundledResources.extractTo(defaultRes, workDir.resolve(defaultRes))
    }

    fun writeAdditionalLaunchers(
        launchers: List<AdditionalLauncherConfig>,
        request: AppImageRequest,
        workDir: File,
    ): List<Pair<String, File>> =
        launchers.map { launcher ->
            val propFile = workDir.resolve("launcher_${sanitizeFileName(launcher.name)}.properties")
            propFile.writeText(
                buildString {
                    launcher.appVersion?.let { append("app-version=$it\n") }
                    launcher.module?.let { append("module=$it\n") }
                    launcher.mainClass?.let { append("main-class=$it\n") }
                    launcher.mainJar?.let { append("main-jar=$it\n") }
                    if (launcher.jvmArgs.isNotEmpty()) {
                        append("java-options=${launcher.jvmArgs.joinToString(" ")}\n")
                    }
                    if (launcher.args.isNotEmpty()) {
                        append("arguments=${launcher.args.joinToString(" ")}\n")
                    }
                    launcher.iconFile?.let {
                        append("icon=${resolveFromProject(request.projectDir, it).absolutePath}\n")
                    }
                    launcher.description?.let { append("description=$it\n") }
                    if (request.targetOs == TargetOs.Windows && launcher.winConsole == true) {
                        append("win-console=true\n")
                    }
                },
            )
            launcher.name to propFile
        }

    fun resolveJpackageName(
        config: PackagingConfig,
        request: AppImageRequest,
    ): String {
        request.packageNameOverride?.takeIf { it.isNotBlank() }?.let { return it }
        val dist = config.nativeDistributions
        val basePackageName = dist.packageName ?: request.fallbackAppName
        return when (request.targetOs) {
            TargetOs.Linux -> dist.linux.packageName ?: basePackageName
            TargetOs.MacOS -> dist.macOS.packageName ?: basePackageName
            TargetOs.Windows -> dist.windows.packageName ?: basePackageName
        }
    }

    fun resolveEffectiveMacBundleName(
        config: PackagingConfig,
        request: AppImageRequest,
    ): String {
        request.macBundleNameOverride?.takeIf { it.isNotBlank() }?.let { return it }
        val dist = config.nativeDistributions
        return resolveMacBundleName(
            bundleName = dist.macOS.bundleName,
            appName = dist.appName,
            packageName = dist.macOS.packageName ?: dist.packageName,
            fallback = request.fallbackAppName,
        )
    }

    fun resolveAppVersion(
        config: PackagingConfig,
        request: AppImageRequest,
    ): String {
        request.appVersionOverride?.takeIf { it.isNotBlank() }?.let { return it }
        val dist = config.nativeDistributions
        val osVersion =
            when (request.targetOs) {
                TargetOs.Linux -> dist.linux.packageVersion
                TargetOs.MacOS -> dist.macOS.packageVersion
                TargetOs.Windows -> dist.windows.packageVersion
            }
        val raw =
            osVersion?.takeIf { it.isNotBlank() }
                ?: dist.packageVersion?.takeIf { it.isNotBlank() }
                ?: request.fallbackVersion?.takeIf { it.isNotBlank() }
                ?: "1.0.0"
        return jpackageAppVersion(raw, request.targetOs.toInternalOs())
    }

    data class JpackageArgsContext(
        val config: PackagingConfig,
        val request: AppImageRequest,
        val jpackageName: String,
        val appVersion: String,
        val inputDir: File,
        val stagedMainJarName: String,
        val iconFile: File,
        val jpackageResDir: File,
        val javaOptions: List<String>,
        val additionalLaunchers: List<Pair<String, File>>,
        val macSigner: MacSigner?,
        val work: File,
    )
}

@OptIn(ExperimentalNucleusPackagingApi::class)
private fun resolveMacAppEntitlements(
    mac: MacOSConfig,
    projectDir: File?,
    sandboxed: Boolean,
    workDir: File,
): File {
    mac.entitlementsFile?.takeIf { it.isNotBlank() }?.let { raw ->
        return resolveFromProject(projectDir, raw)
    }
    val defaultRes =
        if (sandboxed) {
            NucleusBundledResources.DEFAULT_SANDBOX_ENTITLEMENTS
        } else {
            NucleusBundledResources.DEFAULT_ENTITLEMENTS
        }
    return NucleusBundledResources.extractTo(defaultRes, workDir.resolve("app-entitlements.plist"))
}

@OptIn(ExperimentalNucleusPackagingApi::class)
private fun resolveMacRuntimeEntitlements(
    mac: MacOSConfig,
    projectDir: File?,
    sandboxed: Boolean,
    workDir: File,
): File {
    mac.runtimeEntitlementsFile?.takeIf { it.isNotBlank() }?.let { raw ->
        return resolveFromProject(projectDir, raw)
    }
    val defaultRes =
        if (sandboxed) {
            NucleusBundledResources.DEFAULT_SANDBOX_RUNTIME_ENTITLEMENTS
        } else {
            NucleusBundledResources.DEFAULT_ENTITLEMENTS
        }
    return NucleusBundledResources.extractTo(defaultRes, workDir.resolve("runtime-entitlements.plist"))
}

private fun locateAppDir(
    destRoot: File,
    expectedName: String,
): File =
    CoreElectronBuilderPackaging.resolveAppImageDir(
        appImageRoot = destRoot,
        packageName = expectedName,
        macBundleName = expectedName,
        allowDirectRoot = false,
    ) ?: error("jpackage produced no app-image directory inside ${destRoot.absolutePath}")

private fun locateLauncher(
    appDir: File,
    appName: String,
    targetOs: TargetOs,
): File =
    when (targetOs) {
        TargetOs.Linux ->
            appDir.resolve("bin/$appName").takeIf { it.isFile }
                ?: appDir.resolve("bin").listFiles()?.firstOrNull { it.isFile && it.canExecute() }
                ?: error("No launcher binary found in ${appDir.resolve("bin").absolutePath}")
        TargetOs.MacOS ->
            appDir.resolve("Contents/MacOS/$appName").takeIf { it.isFile }
                ?: appDir.resolve("Contents/MacOS").listFiles()?.firstOrNull { it.isFile && it.canExecute() }
                ?: error("No macOS launcher binary found in ${appDir.absolutePath}")
        TargetOs.Windows ->
            appDir.resolve("$appName.exe").takeIf { it.isFile }
                ?: appDir.listFiles()?.firstOrNull { it.isFile && it.extension.equals("exe", ignoreCase = true) }
                ?: error("No Windows launcher .exe found in ${appDir.absolutePath}")
    }

@OptIn(ExperimentalNucleusPackagingApi::class)
private object AppImagePostProcessor {
    private const val DEFAULT_MAC_MIN_VERSION = "10.13"

    @Suppress("LongParameterList")
    fun run(
        config: PackagingConfig,
        request: AppImageRequest,
        jpackageName: String,
        macBundleName: String,
        appVersion: String,
        macSigner: MacSigner?,
        iconMapping: Map<String, String>,
        workDir: File,
        services: PackagingServices,
    ) {
        val dist = config.nativeDistributions
        when (request.targetOs) {
            TargetOs.MacOS ->
                postProcessMacOs(
                    config = config,
                    request = request,
                    jpackageName = jpackageName,
                    macBundleName = macBundleName,
                    appVersion = appVersion,
                    macSigner = checkNotNull(macSigner) { "No macOS signer" },
                    iconMapping = iconMapping,
                    workDir = workDir,
                    services = services,
                )
            TargetOs.Windows -> {
                if (dist.windows.cRuntimeDlls.isNotEmpty()) {
                    MsvcRedistLocator.bundleIntoAppImage(
                        request.outputDir,
                        dist.windows.cRuntimeDlls,
                        services.logger,
                    )
                }
            }
            TargetOs.Linux ->
                PathingJarClasspath.collapseInLinuxAppImage(
                    destinationDir = request.outputDir,
                    packageName = jpackageName,
                    logger = services.logger,
                )
        }
    }

    @Suppress("LongParameterList", "CyclomaticComplexMethod")
    private fun postProcessMacOs(
        config: PackagingConfig,
        request: AppImageRequest,
        jpackageName: String,
        macBundleName: String,
        appVersion: String,
        macSigner: MacSigner,
        iconMapping: Map<String, String>,
        workDir: File,
        services: PackagingServices,
    ) {
        val dist = config.nativeDistributions
        val mac = dist.macOS
        val jpackageAppDir = request.outputDir.resolve("$jpackageName.app")
        val appDir = request.outputDir.resolve("$macBundleName.app")
        if (renameMacAppBundle(from = jpackageAppDir, to = appDir)) {
            services.logger.info("Renamed app bundle to the resolved macOS bundle name: ${appDir.name}")
        }

        val resourcesDir = appDir.resolve("Contents/Resources")
        val runtimeDir = appDir.resolve("Contents/runtime")

        val assetsCar = MacAssetsTool(services.processExecutor, services.logger).assetsFile(workDir)
        if (assetsCar.exists()) {
            assetsCar.copyTo(resourcesDir.resolve("Assets.car"), overwrite = true)
        }

        val localizationsDir =
            mac.infoPlistLocalizationsDir?.takeIf { it.isNotBlank() }?.let {
                resolveFromProject(request.projectDir, it)
            }
        installInfoPlistLocalizations(
            resourcesDir = resourcesDir,
            localizationsDir = localizationsDir,
            renderedStrings = mac.infoPlistLocalizedStrings,
        )

        val appProfile =
            mac.provisioningProfile?.takeIf { it.isNotBlank() }?.let { resolveFromProject(request.projectDir, it) }
        appProfile
            ?.takeIf { it.exists() }
            ?.copyTo(appDir.resolve("Contents/embedded.provisionprofile"), overwrite = true)
        mac.runtimeProvisioningProfile
            ?.takeIf { it.isNotBlank() }
            ?.let { resolveFromProject(request.projectDir, it) }
            ?.takeIf { it.exists() }
            ?.copyTo(runtimeDir.resolve("Contents/embedded.provisionprofile"), overwrite = true)

        mac.macOsSdkVersion?.takeIf { it.isNotBlank() }?.let { sdkVersion ->
            val minVersion = mac.minimumSystemVersion ?: DEFAULT_MAC_MIN_VERSION
            val launcher = appDir.resolve("Contents/MacOS/$jpackageName")
            if (launcher.exists()) {
                patchMachOBuildVersion(launcher, minVersion, sdkVersion, services.logger)
            }
        }

        val appEntitlementsFile = resolveMacAppEntitlements(mac, request.projectDir, request.sandboxed, workDir)
        val runtimeEntitlementsFile = resolveMacRuntimeEntitlements(mac, request.projectDir, request.sandboxed, workDir)

        signRuntimeBinaries(runtimeDir, macSigner, runtimeEntitlementsFile)

        if (request.sandboxed) {
            moveNativeLibsToFrameworks(appDir, macSigner, appEntitlementsFile)
        }

        generateLaunchAgents(mac.launchAgents, appDir, jpackageName)

        val extensions =
            resolveMacAppExtensions(
                config = config,
                request = request,
                appVersion = appVersion,
                appEntitlementsFile = appEntitlementsFile,
                workDir = workDir,
                services = services,
            )
        embedAndSignAppExtensions(extensions, appDir, request.projectDir, macSigner, services)
        warnIfHostEntitlementsBlockExtensions(extensions, appEntitlementsFile, services.logger)

        for ((originalPath, targetName) in iconMapping) {
            val originalIcon = resolveFromProject(request.projectDir, originalPath)
            if (originalIcon.exists()) {
                val target = resourcesDir.resolve(targetName)
                target.parentFile?.mkdirs()
                originalIcon.copyTo(target, overwrite = true)
            }
        }

        macSigner.sign(runtimeDir, runtimeEntitlementsFile, forceEntitlements = true)
        val bundleEntitlementsFile =
            MacAppLinks.bundleEntitlements(
                declaredHosts = dist.appLinks,
                appDir = appDir,
                entitlements = appEntitlementsFile,
                provisioningProfile = appProfile,
                signed = macSigner.settings != null,
                processExecutor = services.processExecutor,
                logger = services.logger,
                workDir = workDir.resolve("app-links"),
            )
        macSigner.sign(appDir, bundleEntitlementsFile, forceEntitlements = true)
    }

    private fun signRuntimeBinaries(
        runtimeDir: File,
        macSigner: MacSigner,
        runtimeEntitlementsFile: File?,
    ) {
        if (!runtimeDir.exists()) return
        runtimeDir.walk().forEach { file ->
            val path = file.toPath()
            if (path.isRegularFile(LinkOption.NOFOLLOW_LINKS) && (path.isExecutable() || file.name.isDylibPath)) {
                macSigner.sign(file, runtimeEntitlementsFile)
            }
        }
    }

    private fun moveNativeLibsToFrameworks(
        appDir: File,
        macSigner: MacSigner,
        entitlementsFile: File?,
    ) {
        val resourcesDir = appDir.resolve("Contents/app/resources")
        val frameworksDir = appDir.resolve("Contents/Frameworks")
        if (resourcesDir.exists()) {
            frameworksDir.mkdirs()
            resourcesDir.walk().forEach { file ->
                if (file == resourcesDir || file.isDirectory) return@forEach
                if (file.name.isDylibPath || file.name == "icudtl.dat") {
                    val target = frameworksDir.resolve(file.relativeTo(resourcesDir).path)
                    target.parentFile.mkdirs()
                    Files.move(file.toPath(), target.toPath())
                }
            }
            resourcesDir
                .walk()
                .sortedDescending()
                .filter { it.isDirectory && it != resourcesDir && it.listFiles()?.isEmpty() == true }
                .forEach { it.delete() }
        }
        if (frameworksDir.exists()) {
            frameworksDir.walk().forEach { file ->
                val path = file.toPath()
                if (path.isRegularFile(LinkOption.NOFOLLOW_LINKS) && file.name.isDylibPath) {
                    macSigner.sign(file, entitlementsFile)
                }
            }
        }
    }

    private fun generateLaunchAgents(
        agents: List<LaunchAgentConfig>,
        appDir: File,
        jpackageName: String,
    ) {
        if (agents.isEmpty()) return
        val agentsDir = appDir.resolve("Contents/Library/LaunchAgents")
        for (agent in agents) {
            LaunchAgentPlistGenerator.generate(agent.toSpec(), agentsDir, jpackageName)
        }
    }

    private fun resolveMacAppExtensions(
        config: PackagingConfig,
        request: AppImageRequest,
        appVersion: String,
        appEntitlementsFile: File,
        workDir: File,
        services: PackagingServices,
    ): List<MacAppExtensionConfig> {
        val mac = config.nativeDistributions.macOS
        val existing = mac.appExtensions
        val needsWidgets =
            mac.widgets.enabled &&
                mac.widgets.definitions.isNotEmpty() &&
                existing.none { it.name == MacWidgetsPackaging.EXTENSION_NAME }
        if (!needsWidgets) return existing

        val bundleId = mac.bundleID?.takeIf { it.isNotBlank() } ?: request.mainClass.substringBeforeLast(".")
        val widgetsResult =
            MacWidgetsStep.prepare(
                config = config,
                request =
                    MacWidgetsRequest(
                        appBundleId = bundleId,
                        appVersion = appVersion,
                        arch = request.targetArch,
                        runtimeJars = request.preparedJars,
                        outputDir = workDir.resolve("macos-widgets"),
                        appEntitlementsFile = appEntitlementsFile,
                    ),
                services = services,
            )
        return existing + widgetsResult.extensionConfig
    }

    private fun embedAndSignAppExtensions(
        extensions: List<MacAppExtensionConfig>,
        appDir: File,
        projectDir: File?,
        macSigner: MacSigner,
        services: PackagingServices,
    ) {
        if (extensions.isEmpty()) return
        val plugInsDir = appDir.resolve("Contents/PlugIns")
        val cpBin = File("/bin/cp")
        for (extension in extensions) {
            val source = resolveFromProject(projectDir, extension.path)
            check(source.exists()) {
                "appExtension '${extension.name ?: source.name}': .appex not found at ${source.absolutePath}"
            }
            plugInsDir.mkdirs()
            val dest = plugInsDir.resolve(source.name)
            dest.deleteRecursively()
            if (cpBin.isFile) {
                val res =
                    services.processExecutor.exec(
                        listOf(cpBin.absolutePath, "-R", source.absolutePath, plugInsDir.absolutePath),
                        null,
                        emptyMap(),
                    )
                if (!res.succeeded) {
                    error("cp -R failed (exit=${res.exitCode}): ${res.output.trim()}")
                }
            } else {
                copyTree(source, dest)
            }
            extension.provisioningProfile?.takeIf { it.isNotBlank() }?.let { profilePath ->
                resolveFromProject(projectDir, profilePath).copyTo(
                    target = dest.resolve("Contents/embedded.provisionprofile"),
                    overwrite = true,
                )
            }
            val extEntitlements =
                extension.entitlementsFile?.takeIf { it.isNotBlank() }?.let { resolveFromProject(projectDir, it) }
            signBundleInsideOut(dest, extEntitlements, macSigner)
        }
    }

    private fun warnIfHostEntitlementsBlockExtensions(
        extensions: List<MacAppExtensionConfig>,
        appEntitlementsFile: File?,
        logger: NucleusLogger,
    ) {
        val userExtensions = extensions.filter { it.name != MacWidgetsPackaging.EXTENSION_NAME }
        if (userExtensions.isEmpty() || appEntitlementsFile == null || !appEntitlementsFile.isFile) return
        val entText = appEntitlementsFile.readText()
        val offending =
            listOf(
                "com.apple.security.cs.allow-unsigned-executable-memory",
                "com.apple.security.cs.disable-library-validation",
            ).filter { entText.contains(it) }
        if (offending.isNotEmpty()) {
            logger.warn(
                "macOS app extensions are embedded but the host entitlements ($appEntitlementsFile) " +
                    "still grant ${offending.joinToString()}. Apps hosting a Network Extension have " +
                    "been reported to fail to launch with these keys; set macOS { entitlementsFile } " +
                    "to a plist without them (allow-jit is enough for the JVM).",
            )
        }
    }

    private fun signBundleInsideOut(
        bundle: File,
        entitlements: File?,
        macSigner: MacSigner,
    ) {
        val frameworks = bundle.resolve("Contents/Frameworks")
        if (frameworks.exists()) {
            frameworks.walk().forEach { file ->
                val path = file.toPath()
                if (path.isRegularFile(LinkOption.NOFOLLOW_LINKS) && (path.isExecutable() || file.name.isDylibPath)) {
                    macSigner.sign(file, entitlements)
                }
            }
        }
        macSigner.sign(bundle, entitlements, forceEntitlements = true)
    }
}

@OptIn(ExperimentalNucleusPackagingApi::class)
private fun LaunchAgentConfig.toSpec(): LaunchAgentSpec =
    LaunchAgentSpec(
        label = label,
        bundleProgram = bundleProgram,
        programArguments = programArguments,
        startInterval = startInterval,
        runAtLoad = runAtLoad,
        keepAlive = keepAlive,
        calendarIntervals =
            calendarIntervals.map { entry ->
                CalendarInterval().apply {
                    month = entry.month
                    day = entry.day
                    weekday = entry.weekday
                    hour = entry.hour
                    minute = entry.minute
                }
            },
        processType = processType,
    )

private fun resolveFromProject(
    projectDir: File?,
    path: String,
): File = if (projectDir != null) resolvePath(projectDir, path) else File(path)
