package dev.nucleusframework.cli.pipeline

import dev.nucleusframework.cli.config.AdditionalLauncherConfig
import dev.nucleusframework.cli.config.NucleusConfig
import dev.nucleusframework.cli.core.CliLogger
import dev.nucleusframework.cli.core.EmbeddedResources
import dev.nucleusframework.cli.core.LogMode
import dev.nucleusframework.cli.core.ProcessRunner
import dev.nucleusframework.cli.core.ProcessSpec
import dev.nucleusframework.cli.core.cliFail
import dev.nucleusframework.desktop.application.internal.APP_EXECUTABLE_TYPE
import dev.nucleusframework.desktop.application.internal.APP_ID
import dev.nucleusframework.desktop.application.internal.APP_RESOURCES_DIR
import dev.nucleusframework.desktop.application.internal.EXECUTABLE_TYPE_DEV
import dev.nucleusframework.desktop.application.internal.SKIKO_LIBRARY_PATH
import dev.nucleusframework.desktop.application.internal.SandboxMarkers
import dev.nucleusframework.desktop.application.internal.defaultDesktopJvmArgs
import dev.nucleusframework.desktop.application.internal.electronbuilder.CoreElectronBuilderPackaging
import dev.nucleusframework.desktop.application.internal.files.NUCLEUS_NATIVE_LIBRARY_PATH
import dev.nucleusframework.desktop.application.internal.files.cleanDir
import dev.nucleusframework.desktop.application.internal.files.copyTree
import dev.nucleusframework.desktop.application.internal.files.jarContainsSkikoNative
import dev.nucleusframework.desktop.application.internal.files.mangledName
import dev.nucleusframework.desktop.application.internal.files.resolvePath
import dev.nucleusframework.desktop.application.internal.files.sanitizeFileName
import dev.nucleusframework.desktop.application.internal.files.unpackSkikoNatives
import dev.nucleusframework.desktop.application.internal.findLauncherCfg as findCoreLauncherCfg
import dev.nucleusframework.internal.utils.OS
import dev.nucleusframework.internal.utils.currentArch
import dev.nucleusframework.internal.utils.currentOS
import dev.nucleusframework.internal.utils.jvmToolPath
import java.io.File

private const val MAX_JPACKAGE_VERSION_PARTS = 3

/** Input parameters for [AppImageEngine.createAppImage]. */
internal data class AppImageRequest(
    val config: NucleusConfig,
    val inputs: ResolvedInputs,
    val preparedJars: List<File>,
    val mainJar: File,
    val runtimeImageDir: File,
    val javaHome: File,
    val projectDir: File,
    val destRoot: File,
    val sandboxed: Boolean,
    val sandboxNativesDir: File?,
)

/** Output of [AppImageEngine.createAppImage]. */
data class AppImageResult(
    val appImageRoot: File,
    val appDir: File,
    val launcherExecutable: File,
    val cfgFile: File?,
)

/**
 * Creates a self-contained `jpackage --type app-image` distribution with full Nucleus plugin
 * parity: Nucleus JNI native unpacking, `nucleus-app-metadata.jar` injection, platform resources,
 * additional launchers, JVM options (GC / optimization / sandbox / Skiko / Nucleus native paths),
 * Windows MSVC C-Runtime DLL bundling, and macOS bundle post-processing (Info.plist keys,
 * LaunchAgents, App Extensions, vtool SDK patching, and codesign).
 */
internal object AppImageEngine {
    /** Builds the `jpackage` app-image under [AppImageRequest.destRoot]. */
    fun createAppImage(
        request: AppImageRequest,
        logger: CliLogger,
        runner: ProcessRunner,
    ): AppImageResult {
        val workDirName = if (request.sandboxed) "jpackage-sandbox" else "jpackage"
        val work = cleanDir(request.inputs.workDir.resolve(workDirName))
        val inputDir = cleanDir(work.resolve("input"))
        val nativesDir = cleanDir(work.resolve("nucleus-natives"))
        val jpackageResDir = cleanDir(work.resolve("jpackage-resources"))

        val unpacked =
            NucleusNativeUnpacker.unpack(
                jars = request.preparedJars,
                mainJar = request.mainJar,
                targetOs = currentOS,
                targetArch = currentArch,
                outJarsDir = work.resolve("unpacked-jars"),
                nativesDir = nativesDir,
                logger = logger,
            )

        val stagedMainJarName = stageJpackageInputs(request, unpacked, inputDir, nativesDir)
        val iconFile = resolveIcon(request.config, request.projectDir, work)
        val javaOptions =
            buildJavaOptions(
                config = request.config,
                inputs = request.inputs,
                hasUnpackedNucleusNatives = unpacked.extractedCount > 0,
                sandboxed = request.sandboxed,
            )
        val additionalLaunchers =
            writeAdditionalLaunchers(request.config.application.additionalLaunchers, request.projectDir, work)

        cleanDir(request.destRoot)
        val appName = resolveJpackageName(request.config, request.inputs)
        val appVersion = sanitizeJpackageVersion(request.inputs.packageVersion)
        val args =
            buildJpackageArgs(
                JpackageArgsContext(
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

        logger.lifecycle("Building jpackage app-image '$appName' ($appVersion)...")
        runner.run(
            ProcessSpec(
                executable = jvmToolPath("jpackage", request.javaHome),
                args = args,
                logMode = LogMode.OnlyWhenVerbose,
            ),
        )

        val appDir = locateAppDir(request.destRoot, appName)
        AppImagePostProcessor.run(request, appDir, logger, runner)

        val launcher = locateLauncher(appDir, appName)
        val cfg = findLauncherCfg(appDir)
        logger.lifecycle("App-image ready: ${appDir.absolutePath}")
        return AppImageResult(
            appImageRoot = request.destRoot,
            appDir = appDir,
            launcherExecutable = launcher,
            cfgFile = cfg,
        )
    }

    internal fun locateAppDir(
        destRoot: File,
        expectedName: String,
    ): File =
        CoreElectronBuilderPackaging.resolveAppImageDir(
            appImageRoot = destRoot,
            packageName = expectedName,
            macBundleName = expectedName,
            allowDirectRoot = false,
        ) ?: cliFail("jpackage produced no app-image directory inside ${destRoot.absolutePath}")

    internal fun locateLauncher(
        appDir: File,
        appName: String,
    ): File =
        when (currentOS) {
            OS.Linux ->
                appDir.resolve("bin/$appName").takeIf { it.isFile }
                    ?: appDir.resolve("bin").listFiles()?.firstOrNull { it.isFile && it.canExecute() }
                    ?: cliFail("No launcher binary found in ${appDir.resolve("bin").absolutePath}")
            OS.MacOS ->
                appDir.resolve("Contents/MacOS/$appName").takeIf { it.isFile }
                    ?: appDir.resolve("Contents/MacOS").listFiles()?.firstOrNull { it.isFile && it.canExecute() }
                    ?: cliFail("No macOS launcher binary found in ${appDir.absolutePath}")
            OS.Windows ->
                appDir.resolve("$appName.exe").takeIf { it.isFile }
                    ?: appDir.listFiles()?.firstOrNull { it.isFile && it.extension.equals("exe", ignoreCase = true) }
                    ?: cliFail("No Windows launcher .exe found in ${appDir.absolutePath}")
        }

    internal fun findLauncherCfg(appDir: File): File? = findCoreLauncherCfg(appDir)
}

private data class JpackageArgsContext(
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
    if (request.inputs.stagedAppResourcesDir.isDirectory) {
        copyTree(request.inputs.stagedAppResourcesDir, stagedAppRes)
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
    val dist = req.config.application.nativeDistributions
    val args = mutableListOf<String>()
    args += listOf("--type", "app-image")
    args += listOf("--dest", req.destRoot.absolutePath)
    args += listOf("--name", ctx.appName)
    args += listOf("--app-version", ctx.appVersion)
    args += listOf("--input", ctx.inputDir.absolutePath)
    args += listOf("--main-jar", ctx.stagedMainJarName)
    args += listOf("--main-class", req.inputs.mainClass)
    args += listOf("--runtime-image", req.runtimeImageDir.absolutePath)
    args += listOf("--icon", ctx.iconFile.absolutePath)
    dist.vendor?.takeIf { it.isNotBlank() }?.let { args += listOf("--vendor", it) }
    dist.description?.takeIf { it.isNotBlank() }?.let { args += listOf("--description", it) }
    dist.copyright?.takeIf { it.isNotBlank() }?.let { args += listOf("--copyright", it) }
    if (ctx.jpackageResDir.listFiles()?.isNotEmpty() == true) {
        args += listOf("--resource-dir", ctx.jpackageResDir.absolutePath)
    }
    ctx.javaOptions.forEach { args += listOf("--java-options", it) }
    req.config.application.args.forEach { args += listOf("--arguments", it) }
    ctx.additionalLaunchers.forEach { (name, prop) -> args += listOf("--add-launcher", "$name=${prop.absolutePath}") }
    if (currentOS == OS.Windows && dist.windows.console) {
        args += "--win-console"
    }
    if (currentOS == OS.MacOS) {
        dist.macOS.bundleID?.takeIf { it.isNotBlank() }?.let { args += listOf("--mac-package-identifier", it) }
        dist.macOS.dockName?.takeIf { it.isNotBlank() }?.let { args += listOf("--mac-package-name", it) }
    }
    return args
}

private fun resolveIcon(
    config: NucleusConfig,
    projectDir: File,
    workDir: File,
): File {
    val dist = config.application.nativeDistributions
    val configured =
        when (currentOS) {
            OS.Linux -> dist.linux.iconFile
            OS.MacOS -> dist.macOS.iconFile
            OS.Windows -> dist.windows.iconFile
        }
    if (!configured.isNullOrBlank()) {
        val file = resolvePath(projectDir, configured)
        if (file.isFile) return file
    }
    val defaultRes = EmbeddedResources.defaultIconFor(currentOS)
    return EmbeddedResources.extractTo(defaultRes, workDir.resolve(defaultRes))
}

private fun buildJavaOptions(
    config: NucleusConfig,
    inputs: ResolvedInputs,
    hasUnpackedNucleusNatives: Boolean,
    sandboxed: Boolean,
): List<String> {
    val dist = config.application.nativeDistributions
    val opts = mutableListOf<String>()
    opts += defaultDesktopJvmArgs(includeNativeAccess = true, existingArgs = inputs.effectiveJvmArgs)
    opts += "-D$APP_RESOURCES_DIR=\$APPDIR/resources"
    opts += "-D$SKIKO_LIBRARY_PATH=\$APPDIR"
    if (hasUnpackedNucleusNatives) {
        opts += "-D$NUCLEUS_NATIVE_LIBRARY_PATH=\$APPDIR/nucleus-natives"
    }
    opts += "-D$APP_EXECUTABLE_TYPE=$EXECUTABLE_TYPE_DEV"
    val appId = AppIdentityResolver.resolveAppId(dist, inputs.packageName)
    opts += "-D$APP_ID=$appId"
    if (sandboxed) {
        opts += "-D${SandboxMarkers.MANIFEST_PATH_PROPERTY}=\$APPDIR/resources/${SandboxMarkers.MANIFEST_FILENAME}"
        opts += "-D${SandboxMarkers.LIBS_PATH_PROPERTY}=\$APPDIR/resources"
        opts += SandboxMarkers.sandboxingJvmArgs("\$APPDIR/resources")
    }
    if (!dist.splashImage.isNullOrBlank()) {
        opts += "-splash:\$APPDIR/resources/${dist.splashImage}"
    }
    opts.addAll(inputs.effectiveJvmArgs)
    return opts
}

private fun writeAdditionalLaunchers(
    launchers: List<AdditionalLauncherConfig>,
    projectDir: File,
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
                    appendLine("icon=${resolvePath(projectDir, it).absolutePath}")
                }
                launcher.description?.let { appendLine("description=$it") }
                if (currentOS == OS.Windows && launcher.winConsole == true) {
                    appendLine("win-console=true")
                }
            },
        )
        launcher.name to propFile
    }

private fun resolveJpackageName(
    config: NucleusConfig,
    inputs: ResolvedInputs,
): String {
    val dist = config.application.nativeDistributions
    return when (currentOS) {
        OS.Linux -> dist.linux.packageName ?: inputs.packageName
        OS.MacOS -> dist.macOS.bundleName ?: dist.macOS.packageName ?: inputs.appName
        OS.Windows -> inputs.packageName
    }
}

private fun sanitizeJpackageVersion(raw: String): String {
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
