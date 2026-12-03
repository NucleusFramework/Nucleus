package dev.nucleusframework.cli.pipeline

import dev.nucleusframework.cli.config.AdditionalLauncherConfig
import dev.nucleusframework.cli.config.NucleusConfig
import dev.nucleusframework.cli.core.CliLogger
import dev.nucleusframework.cli.core.EmbeddedResources
import dev.nucleusframework.cli.core.FileUtils
import dev.nucleusframework.cli.core.HostOs
import dev.nucleusframework.cli.core.LogMode
import dev.nucleusframework.cli.core.OsUtils
import dev.nucleusframework.cli.core.ProcessRunner
import dev.nucleusframework.cli.core.ProcessSpec
import dev.nucleusframework.cli.core.cliFail
import dev.nucleusframework.desktop.application.internal.APP_EXECUTABLE_TYPE
import dev.nucleusframework.desktop.application.internal.APP_ID
import dev.nucleusframework.desktop.application.internal.APP_RESOURCES_DIR
import dev.nucleusframework.desktop.application.internal.CONFIGURE_SWING_GLOBALS
import dev.nucleusframework.desktop.application.internal.SKIKO_LIBRARY_PATH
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
        val work = FileUtils.cleanDir(request.inputs.workDir.resolve(workDirName))
        val inputDir = FileUtils.cleanDir(work.resolve("input"))
        val nativesDir = FileUtils.cleanDir(work.resolve("nucleus-natives"))
        val jpackageResDir = FileUtils.cleanDir(work.resolve("jpackage-resources"))

        val unpacked =
            NucleusNativeUnpacker.unpack(
                jars = request.preparedJars,
                mainJar = request.mainJar,
                targetOs = OsUtils.currentOs,
                targetArch = OsUtils.currentArch,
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

        FileUtils.cleanDir(request.destRoot)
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
                executable = OsUtils.jvmTool(request.javaHome, "jpackage"),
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
    ): File {
        val candidates = destRoot.listFiles()?.filter { it.isDirectory }.orEmpty()
        return candidates.firstOrNull { it.name == "$expectedName.app" }
            ?: candidates.firstOrNull { it.name == expectedName }
            ?: candidates.firstOrNull()
            ?: cliFail("jpackage produced no app-image directory inside ${destRoot.absolutePath}")
    }

    internal fun locateLauncher(
        appDir: File,
        appName: String,
    ): File =
        when (OsUtils.currentOs) {
            HostOs.Linux ->
                appDir.resolve("bin/$appName").takeIf { it.isFile }
                    ?: appDir.resolve("bin").listFiles()?.firstOrNull { it.isFile && it.canExecute() }
                    ?: cliFail("No launcher binary found in ${appDir.resolve("bin").absolutePath}")
            HostOs.MacOS ->
                appDir.resolve("Contents/MacOS/$appName").takeIf { it.isFile }
                    ?: appDir.resolve("Contents/MacOS").listFiles()?.firstOrNull { it.isFile && it.canExecute() }
                    ?: cliFail("No macOS launcher binary found in ${appDir.absolutePath}")
            HostOs.Windows ->
                appDir.resolve("$appName.exe").takeIf { it.isFile }
                    ?: appDir.listFiles()?.firstOrNull { it.isFile && it.extension.equals("exe", ignoreCase = true) }
                    ?: cliFail("No Windows launcher .exe found in ${appDir.absolutePath}")
        }

    internal fun findLauncherCfg(appDir: File): File? =
        appDir
            .walkTopDown()
            .firstOrNull { it.isFile && it.extension.equals("cfg", ignoreCase = true) && it.name != "jvm.cfg" }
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
                FileUtils.mangledJarName(jar)
            }
        val destJar = inputDir.resolve(destName)
        if (dev.nucleusframework.desktop.application.internal.files.jarContainsSkikoNative(jar)) {
            dev.nucleusframework.desktop.application.internal.files.unpackSkikoNatives(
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
        FileUtils.copyTree(request.inputs.stagedAppResourcesDir, stagedAppRes)
    }
    if (unpacked.extractedCount > 0) {
        FileUtils.copyTree(nativesDir, inputDir.resolve("nucleus-natives"))
    }
    if (request.sandboxNativesDir != null && request.sandboxNativesDir.isDirectory) {
        FileUtils.copyTree(request.sandboxNativesDir, stagedAppRes)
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
    if (OsUtils.currentOs == HostOs.Windows && dist.windows.console) {
        args += "--win-console"
    }
    if (OsUtils.currentOs == HostOs.MacOS) {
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
        when (OsUtils.currentOs) {
            HostOs.Linux -> dist.linux.iconFile
            HostOs.MacOS -> dist.macOS.iconFile
            HostOs.Windows -> dist.windows.iconFile
        }
    if (!configured.isNullOrBlank()) {
        val file = FileUtils.resolvePath(projectDir, configured)
        if (file.isFile) return file
    }
    val defaultRes = EmbeddedResources.defaultIconFor(OsUtils.currentOs)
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
    opts += "-D$CONFIGURE_SWING_GLOBALS=true"
    if (inputs.effectiveJvmArgs.none { it.startsWith("--enable-native-access=") }) {
        opts += "--enable-native-access=ALL-UNNAMED"
    }
    if (OsUtils.currentOs == HostOs.MacOS) {
        opts += "--add-opens=java.desktop/sun.awt=ALL-UNNAMED"
        opts += "--add-opens=java.desktop/sun.lwawt=ALL-UNNAMED"
        opts += "--add-opens=java.desktop/sun.lwawt.macosx=ALL-UNNAMED"
    }
    opts += "-D$APP_RESOURCES_DIR=\$APPDIR/resources"
    opts += "-D$SKIKO_LIBRARY_PATH=\$APPDIR"
    if (hasUnpackedNucleusNatives) {
        opts += "-D${NucleusNativeUnpacker.NATIVE_LIBRARY_PATH_PROP}=\$APPDIR/nucleus-natives"
    }
    opts += "-D$APP_EXECUTABLE_TYPE=dev"
    val appId = AppIdentityResolver.resolveAppId(dist, inputs.packageName)
    opts += "-D$APP_ID=$appId"
    if (sandboxed) {
        opts += "-Dnucleus.sandbox.manifest=\$APPDIR/resources/${SandboxJarProcessor.MANIFEST_FILENAME}"
        opts += "-Dnucleus.sandbox.libs=\$APPDIR/resources"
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
        val propFile = workDir.resolve("launcher-${FileUtils.sanitizeFileName(launcher.name)}.properties")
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
                    appendLine("icon=${FileUtils.resolvePath(projectDir, it).absolutePath}")
                }
                launcher.description?.let { appendLine("description=$it") }
                if (OsUtils.currentOs == HostOs.Windows && launcher.winConsole == true) {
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
    return when (OsUtils.currentOs) {
        HostOs.Linux -> dist.linux.packageName ?: inputs.packageName
        HostOs.MacOS -> dist.macOS.bundleName ?: dist.macOS.packageName ?: inputs.appName
        HostOs.Windows -> inputs.packageName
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
