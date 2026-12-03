package dev.nucleusframework.packaging

import dev.nucleusframework.desktop.application.dsl.LaunchAgentSpec
import dev.nucleusframework.desktop.application.internal.APP_EXECUTABLE_TYPE
import dev.nucleusframework.desktop.application.internal.APP_ID
import dev.nucleusframework.desktop.application.internal.APP_RESOURCES_DIR
import dev.nucleusframework.desktop.application.internal.EXECUTABLE_TYPE_DEV
import dev.nucleusframework.desktop.application.internal.LaunchAgentPlistGenerator
import dev.nucleusframework.desktop.application.internal.MsvcRedistLocator
import dev.nucleusframework.desktop.application.internal.NucleusBundledResources
import dev.nucleusframework.desktop.application.internal.SKIKO_LIBRARY_PATH
import dev.nucleusframework.desktop.application.internal.SandboxMarkers
import dev.nucleusframework.desktop.application.internal.defaultDesktopJvmArgs
import dev.nucleusframework.desktop.application.internal.electronbuilder.CoreElectronBuilderPackaging
import dev.nucleusframework.desktop.application.internal.files.NUCLEUS_BUNDLED_NATIVES_MARKER
import dev.nucleusframework.desktop.application.internal.files.NUCLEUS_NATIVE_LIBRARY_PATH
import dev.nucleusframework.desktop.application.internal.files.cleanDir
import dev.nucleusframework.desktop.application.internal.files.copyTree
import dev.nucleusframework.desktop.application.internal.files.hasZipEntry
import dev.nucleusframework.desktop.application.internal.files.jarContainsSkikoNative
import dev.nucleusframework.desktop.application.internal.files.mangledName
import dev.nucleusframework.desktop.application.internal.files.nucleusNativeDir
import dev.nucleusframework.desktop.application.internal.files.nucleusNativeEntries
import dev.nucleusframework.desktop.application.internal.files.nucleusPackagingOnlyEntries
import dev.nucleusframework.desktop.application.internal.files.resolvePath
import dev.nucleusframework.desktop.application.internal.files.sanitizeFileName
import dev.nucleusframework.desktop.application.internal.files.unpackNucleusNativeLibs
import dev.nucleusframework.desktop.application.internal.files.unpackSkikoNatives
import dev.nucleusframework.desktop.application.internal.findLauncherCfg
import dev.nucleusframework.desktop.application.internal.patchMachOBuildVersion
import dev.nucleusframework.internal.utils.findExecutableInPath
import dev.nucleusframework.internal.utils.jvmToolPath
import java.io.File

/**
 * Inputs for [NucleusPackaging.createAppImage], building a self-contained `jpackage --type app-image`
 * bundle with Nucleus native unpacking, Skiko extraction, platform resources, JVM flags, additional
 * launchers, Windows MSVC C-Runtime bundling, and macOS post-processing (LaunchAgents, App
 * Extensions, provisioning profile, vtool SDK version patching, and codesign).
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
)

/** Output of [NucleusPackaging.createAppImage]. */
@ExperimentalNucleusPackagingApi
public data class AppImageResult(
    /** Root destination directory passed as `jpackage --dest`. */
    val appImageRoot: File,
    /** Created application bundle directory (`<AppName>.app` on macOS, `<AppName>/` on Linux/Windows). */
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
    ): File {
        check(sourceDir.isDirectory) {
            "App resources directory does not exist: ${sourceDir.absolutePath}"
        }
        targetDir.mkdirs()
        val osId = targetOs.id
        val archId = targetArch.id
        val layeredSubdirs = listOf("common", osId, "$osId-$archId")
        val hasLayeredDirs = layeredSubdirs.any { sourceDir.resolve(it).isDirectory }
        if (hasLayeredDirs) {
            for (layer in layeredSubdirs) {
                val src = sourceDir.resolve(layer)
                if (src.isDirectory) copyTree(src, targetDir)
            }
        } else {
            copyTree(sourceDir, targetDir)
        }
        return targetDir
    }

    @Suppress("LongParameterList")
    fun unpackNucleusNatives(
        jars: List<File>,
        mainJar: File,
        outJarsDir: File,
        nativesDir: File,
        targetOs: TargetOs,
        targetArch: TargetArch,
        services: PackagingServices,
    ): UnpackedNativesResult {
        outJarsDir.mkdirs()
        nativesDir.mkdirs()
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
                if (hasBundledMarker) {
                    runCatching { jar.nucleusNativeEntries() }.getOrDefault(emptySet())
                } else {
                    emptySet()
                }
            val packagingOnly = runCatching { jar.nucleusPackagingOnlyEntries() }.getOrDefault(emptySet())
            if (declaredNatives.isEmpty() && packagingOnly.isEmpty()) {
                outJars += jar
                continue
            }

            val destJar = outJarsDir.resolve(jar.name)
            val written =
                unpackNucleusNativeLibs(
                    sourceJar = jar,
                    targetJar = destJar,
                    libsDir = nativesDir,
                    platformDir = platformDir,
                    nucleusEntries = declaredNatives,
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
        val nativesDir = cleanDir(work.resolve("nucleus-natives"))
        val jpackageResDir = cleanDir(work.resolve("jpackage-resources"))

        val unpacked =
            unpackNucleusNatives(
                jars = request.preparedJars,
                mainJar = request.mainJar,
                outJarsDir = work.resolve("unpacked-jars"),
                nativesDir = nativesDir,
                targetOs = request.targetOs,
                targetArch = request.targetArch,
                services = services,
            )

        val stagedMainJarName = stageJpackageInputs(request, unpacked, inputDir, nativesDir)
        val iconFile = resolveIcon(config, request, work)
        val javaOptions = buildJavaOptions(config, request, hasUnpackedNucleusNatives = unpacked.extractedCount > 0)
        val additionalLaunchers = writeAdditionalLaunchers(config.additionalLaunchers, request, work)

        cleanDir(request.outputDir)
        val appName = resolveJpackageName(config, request)
        val appVersion = sanitizeJpackageVersion(config.nativeDistributions.packageVersion ?: "1.0.0")
        val args =
            buildJpackageArgs(
                JpackageArgsContext(
                    config = config,
                    request = request,
                    appName = appName,
                    appVersion = appVersion,
                    inputDir = inputDir,
                    stagedMainJarName = stagedMainJarName,
                    iconFile = iconFile,
                    jpackageResDir = jpackageResDir,
                    javaOptions = javaOptions,
                    additionalLaunchers = additionalLaunchers,
                ),
            )

        services.logger.lifecycle("Building jpackage app-image '$appName' ($appVersion)...")
        val jpackageBin = jvmToolPath("jpackage", request.javaHome)
        val execResult = services.processExecutor.exec(listOf(jpackageBin.absolutePath) + args, null, emptyMap())
        if (!execResult.succeeded) {
            error("jpackage failed with exit code ${execResult.exitCode}:\n${execResult.output.trim()}")
        }

        val appDir = locateAppDir(request.outputDir, appName)
        AppImagePostProcessor.run(config, request, appDir, work, services)

        val launcher = locateLauncher(appDir, appName, request.targetOs)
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
        val effectiveJvmArgs = RunJvmArgsStep.effectiveJvmArgs(config)
        val appProps =
            AppPropertiesStep.resolve(
                config = config,
                request =
                    AppPropertiesRequest(
                        fallbackAppName = request.fallbackAppName,
                        mainClass = request.mainClass.takeIf { it.isNotBlank() },
                        targetOs = request.targetOs,
                    ),
            )

        return buildList {
            addAll(
                defaultDesktopJvmArgs(
                    includeNativeAccess = true,
                    existingArgs = effectiveJvmArgs,
                    targetOS = request.targetOs.toInternalOs(),
                ),
            )
            add("-D$APP_RESOURCES_DIR=\$APPDIR/resources")
            add("-D$SKIKO_LIBRARY_PATH=\$APPDIR")
            if (hasUnpackedNucleusNatives) {
                add("-D$NUCLEUS_NATIVE_LIBRARY_PATH=\$APPDIR/nucleus-natives")
            }
            add("-D$APP_EXECUTABLE_TYPE=$EXECUTABLE_TYPE_DEV")
            add("-D$APP_ID=${appProps.appId}")
            if (request.sandboxed) {
                add("-D${SandboxMarkers.MANIFEST_PATH_PROPERTY}=\$APPDIR/resources/${SandboxMarkers.MANIFEST_FILENAME}")
                add("-D${SandboxMarkers.LIBS_PATH_PROPERTY}=\$APPDIR/resources")
                addAll(SandboxMarkers.sandboxingJvmArgs("\$APPDIR/resources"))
            }
            if (!dist.splashImage.isNullOrBlank()) {
                add("-splash:\$APPDIR/resources/${dist.splashImage}")
            }
            addAll(effectiveJvmArgs)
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

    private fun stageJpackageInputs(
        request: AppImageRequest,
        unpacked: UnpackedNativesResult,
        inputDir: File,
        nativesDir: File,
    ): String {
        var stagedMainJarName = unpacked.mainJar.name
        for (jar in unpacked.processedJars) {
            val destName =
                if (jar.canonicalFile == unpacked.mainJar.canonicalFile) {
                    jar.name.also { stagedMainJarName = it }
                } else {
                    jar.mangledName()
                }
            val destJar = inputDir.resolve(destName)
            if (jarContainsSkikoNative(jar)) {
                unpackSkikoNatives(
                    sourceJar = jar,
                    targetJar = destJar,
                    libsDir = inputDir,
                )
            } else {
                jar.copyTo(destJar, overwrite = true)
            }
        }

        val stagedAppRes = inputDir.resolve("resources").apply { mkdirs() }
        if (request.appResourcesDir != null && request.appResourcesDir.isDirectory) {
            copyTree(request.appResourcesDir, stagedAppRes)
        }
        if (unpacked.extractedCount > 0) {
            copyTree(nativesDir, inputDir.resolve("nucleus-natives"))
        }
        if (request.sandboxNativesDir != null && request.sandboxNativesDir.isDirectory) {
            copyTree(request.sandboxNativesDir, stagedAppRes)
        }
        return stagedMainJarName
    }

    private fun buildJpackageArgs(ctx: JpackageArgsContext): List<String> {
        val req = ctx.request
        val dist = ctx.config.nativeDistributions
        return buildList {
            addAll(listOf("--type", "app-image"))
            addAll(listOf("--dest", req.outputDir.absolutePath))
            addAll(listOf("--name", ctx.appName))
            addAll(listOf("--app-version", ctx.appVersion))
            addAll(listOf("--input", ctx.inputDir.absolutePath))
            addAll(listOf("--main-jar", ctx.stagedMainJarName))
            addAll(listOf("--main-class", req.mainClass))
            addAll(listOf("--runtime-image", req.runtimeImageDir.absolutePath))
            addAll(listOf("--icon", ctx.iconFile.absolutePath))
            dist.vendor?.takeIf { it.isNotBlank() }?.let { addAll(listOf("--vendor", it)) }
            dist.description?.takeIf { it.isNotBlank() }?.let { addAll(listOf("--description", it)) }
            dist.copyright?.takeIf { it.isNotBlank() }?.let { addAll(listOf("--copyright", it)) }
            if (ctx.jpackageResDir.listFiles()?.isNotEmpty() == true) {
                addAll(listOf("--resource-dir", ctx.jpackageResDir.absolutePath))
            }
            ctx.javaOptions.forEach { addAll(listOf("--java-options", it)) }
            ctx.config.args.forEach { addAll(listOf("--arguments", it)) }
            ctx.additionalLaunchers.forEach { (name, prop) ->
                addAll(listOf("--add-launcher", "$name=${prop.absolutePath}"))
            }
            if (req.targetOs == TargetOs.Windows && dist.windows.console) {
                add("--win-console")
            }
            if (req.targetOs == TargetOs.MacOS) {
                dist.macOS.bundleID?.takeIf { it.isNotBlank() }?.let { addAll(listOf("--mac-package-identifier", it)) }
                dist.macOS.dockName?.takeIf { it.isNotBlank() }?.let { addAll(listOf("--mac-package-name", it)) }
            }
        }
    }

    private fun resolveIcon(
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

    private fun writeAdditionalLaunchers(
        launchers: List<AdditionalLauncherConfig>,
        request: AppImageRequest,
        workDir: File,
    ): List<Pair<String, File>> =
        launchers.map { launcher ->
            val propFile = workDir.resolve("launcher-${sanitizeFileName(launcher.name)}.properties")
            propFile.writeText(
                buildString {
                    appendLine("main-class=${launcher.mainClass}")
                    if (launcher.args.isNotEmpty()) {
                        appendLine("arguments=${launcher.args.joinToString(" ")}")
                    }
                    if (launcher.jvmArgs.isNotEmpty()) {
                        appendLine("java-options=${launcher.jvmArgs.joinToString(" ")}")
                    }
                    launcher.iconFile?.let {
                        appendLine("icon=${resolveFromProject(request.projectDir, it).absolutePath}")
                    }
                    launcher.description?.let { appendLine("description=$it") }
                    if (request.targetOs == TargetOs.Windows && launcher.winConsole == true) {
                        appendLine("win-console=true")
                    }
                },
            )
            launcher.name to propFile
        }

    private fun resolveJpackageName(
        config: PackagingConfig,
        request: AppImageRequest,
    ): String {
        val dist = config.nativeDistributions
        val basePackageName = dist.packageName ?: request.fallbackAppName
        val baseAppName = dist.appName ?: basePackageName
        return when (request.targetOs) {
            TargetOs.Linux -> dist.linux.packageName ?: basePackageName
            TargetOs.MacOS -> dist.macOS.bundleName ?: dist.macOS.packageName ?: baseAppName
            TargetOs.Windows -> dist.windows.packageName ?: basePackageName
        }
    }

    private data class JpackageArgsContext(
        val config: PackagingConfig,
        val request: AppImageRequest,
        val appName: String,
        val appVersion: String,
        val inputDir: File,
        val stagedMainJarName: String,
        val iconFile: File,
        val jpackageResDir: File,
        val javaOptions: List<String>,
        val additionalLaunchers: List<Pair<String, File>>,
    )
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
    fun run(
        config: PackagingConfig,
        request: AppImageRequest,
        appDir: File,
        workDir: File,
        services: PackagingServices,
    ) {
        val dist = config.nativeDistributions
        when (request.targetOs) {
            TargetOs.MacOS -> postProcessMacOs(dist.macOS, request, appDir, workDir, services)
            TargetOs.Windows -> {
                if (dist.windows.cRuntimeDlls.isNotEmpty()) {
                    MsvcRedistLocator.bundleIntoAppImage(
                        appDir.parentFile ?: appDir,
                        dist.windows.cRuntimeDlls,
                        services.logger,
                    )
                }
            }
            TargetOs.Linux -> Unit
        }
    }

    private fun postProcessMacOs(
        mac: MacOSConfig,
        request: AppImageRequest,
        appDir: File,
        workDir: File,
        services: PackagingServices,
    ) {
        if (mac.launchAgents.isNotEmpty()) {
            val agentsDir = appDir.resolve("Contents/Library/LaunchAgents")
            val packageName = mac.packageName ?: appDir.name.removeSuffix(".app")
            for (agent in mac.launchAgents) {
                LaunchAgentPlistGenerator.generate(
                    LaunchAgentSpec(
                        label = agent.label,
                        programArguments = agent.programArguments,
                        startInterval = agent.startInterval,
                        runAtLoad = agent.runAtLoad,
                        keepAlive = agent.keepAlive,
                    ),
                    agentsDir,
                    packageName,
                )
            }
        }
        if (mac.appExtensions.isNotEmpty()) {
            val plugInsDir = appDir.resolve("Contents/PlugIns").apply { mkdirs() }
            for (ext in mac.appExtensions) {
                val src = resolveFromProject(request.projectDir, ext.path)
                if (src.isDirectory) copyTree(src, plugInsDir.resolve(src.name))
            }
        }
        mac.provisioningProfile?.takeIf { it.isNotBlank() }?.let { prof ->
            val src = resolveFromProject(request.projectDir, prof)
            if (src.isFile) src.copyTo(appDir.resolve("Contents/embedded.provisionprofile"), overwrite = true)
        }
        mac.macOsSdkVersion?.takeIf { it.isNotBlank() }?.let { sdkVer ->
            val minOs = mac.minimumSystemVersion ?: "12.0"
            val launcherBin =
                appDir.resolve("Contents/MacOS").listFiles()?.firstOrNull { it.isFile && it.canExecute() }
            if (launcherBin != null) {
                patchMachOBuildVersion(launcherBin, minOs, sdkVer, services.logger)
            }
        }
        signMacBundle(mac, request, appDir, workDir, services)
    }

    private fun signMacBundle(
        mac: MacOSConfig,
        request: AppImageRequest,
        appDir: File,
        workDir: File,
        services: PackagingServices,
    ) {
        val codesign = findExecutableInPath("codesign") ?: return
        if (!mac.signing.sign && !request.sandboxed) return
        val identity = mac.signing.identity?.takeIf { it.isNotBlank() } ?: "-"
        val defaultEnt =
            if (request.sandboxed) {
                NucleusBundledResources.DEFAULT_SANDBOX_ENTITLEMENTS
            } else {
                NucleusBundledResources.DEFAULT_ENTITLEMENTS
            }
        val entFile =
            mac.entitlementsFile?.let { resolveFromProject(request.projectDir, it) }
                ?: NucleusBundledResources.extractTo(defaultEnt, workDir.resolve("entitlements.plist"))
        val signArgs =
            buildList {
                addAll(listOf("--force", "--deep", "--sign", identity, "--entitlements", entFile.absolutePath))
                if (identity != "-") addAll(listOf("--options", "runtime", "--timestamp"))
                add(appDir.absolutePath)
            }
        services.logger.info("Signing macOS bundle with identity '$identity'")
        val result = services.processExecutor.exec(listOf(codesign.absolutePath) + signArgs, null, emptyMap())
        if (!result.succeeded) {
            error("codesign failed with exit code ${result.exitCode}:\n${result.output.trim()}")
        }
    }
}

private fun resolveFromProject(
    projectDir: File?,
    path: String,
): File = if (projectDir != null) resolvePath(projectDir, path) else File(path)
