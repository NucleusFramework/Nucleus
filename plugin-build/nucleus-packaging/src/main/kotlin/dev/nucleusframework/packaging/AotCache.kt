package dev.nucleusframework.packaging

import dev.nucleusframework.desktop.application.internal.AotJarTimestamps
import dev.nucleusframework.desktop.application.internal.CoreAotCache
import dev.nucleusframework.desktop.application.internal.CoreArgFile
import dev.nucleusframework.desktop.application.internal.WindowsAppImageSigner
import dev.nucleusframework.internal.utils.findExecutableInPath
import java.io.File
import java.nio.file.Files

/**
 * Inputs for [NucleusPackaging.generateAotCache], training a JDK 25+ Project Leyden AOT cache
 * (`app.aot`) for a packaged app-image and injecting it into its launcher `.cfg`.
 *
 * The application must self-terminate during training (for example via `AotRuntime.isTraining()`).
 */
@ExperimentalNucleusPackagingApi
public data class AotCacheRequest(
    /**
     * Packaged application directory (e.g. `<AppName>.app` or `<AppName>/`) or its parent
     * distributable root containing a single packaged app directory.
     */
    val appDir: File,
    /** Packaging JDK 25+ home directory used to provision a temporary `java` launcher. */
    val javaHome: File,
    /**
     * Optional pre-probed JDK major feature version. When `null`, [NucleusPackaging.probeRuntime]
     * is queried on [javaHome].
     */
    val jdkMajorVersion: Int? = null,
    /** Optional macOS runtime entitlements file used to re-sign `jspawnhelper` after training. */
    val macRuntimeEntitlementsFile: File? = null,
    /** Target operating system (defaults to the current host OS). */
    val targetOs: TargetOs = TargetOs.current(),
    /** Target CPU architecture (defaults to the current host architecture). */
    val targetArch: TargetArch = TargetArch.current(),
    /** Whether unsigned DLLs inside JARs are Authenticode-signed on Windows before training. */
    val signJarLibraries: Boolean = false,
    /** Optional Authenticode description stamped on JAR libraries before training. */
    val windowsSigningDescription: String? = null,
    /** Optional scratch directory for Windows JAR library signing. */
    val signingWorkDir: File? = null,
)

@OptIn(ExperimentalNucleusPackagingApi::class)
internal object AotCacheStep {
    private const val BYTES_PER_KIB = 1024L
    private const val MILLIS_PER_SECOND = 1000L
    private const val XVFB_STARTUP_DELAY_MS = 1000L
    private const val TRAINING_POLL_INTERVAL_MS = 500L
    private const val TRAINING_OUTPUT_TAIL_CHARS = 3000
    private const val CRASH_LOG_HEAD_CHARS = 2000

    fun generate(
        config: PackagingConfig,
        request: AotCacheRequest,
        services: PackagingServices,
    ): File {
        val aotConfig = config.nativeDistributions.aotCache
        val effectiveAdapterCaching =
            !aotConfig.compatibility.disableAdapterCaching && aotConfig.adapterCaching
        validateJdkVersion(request, effectiveAdapterCaching, services)

        val appDir = resolveAppDir(request.appDir)
        signJarLibrariesBeforeTraining(config, request, appDir, services)
        val appJarDir = CoreAotCache.findAppJarDir(appDir)
        val cfgFile =
            appJarDir.listFiles()?.firstOrNull { it.extension == "cfg" }
                ?: error("No launcher .cfg file found in ${appJarDir.absolutePath}")

        services.logger.lifecycle("[aotCache] Processing ${appDir.name}")
        CoreAotCache.unsealConflictingJars(appJarDir, services.logger)
        AotJarTimestamps.normalize(appJarDir)

        val parsed = CoreAotCache.parseCfgFile(cfgFile, appJarDir)
        check(parsed.mainClass.isNotBlank()) {
            "Could not parse app.mainclass from ${cfgFile.absolutePath}"
        }

        val aotFile = File(appJarDir, CoreAotCache.AOT_CACHE_FILENAME)
        if (aotFile.exists()) aotFile.delete()

        val provisioned = CoreAotCache.provisionJavaLauncher(appDir, request.javaHome, services.logger)
        val adapterArgs = CoreAotCache.buildAotAdapterCachingArgs(adapterCaching = effectiveAdapterCaching)
        val tuningArgs = CoreAotCache.buildAotTrainingTuningArgs(adapterArgs, aotConfig.extraTrainingJvmArgs)
        val jspawnhelper = CoreAotCache.findJspawnhelper(appDir)
        if (jspawnhelper != null) {
            CoreAotCache.resignJspawnhelper(jspawnhelper, entitlementsFile = null, logger = services.logger)
        }

        if (tuningArgs.isNotEmpty()) {
            services.logger.lifecycle("[aotCache] Tuning: ${tuningArgs.joinToString(" ")}")
        }
        services.logger.lifecycle(
            "[aotCache] Training (timeout=${aotConfig.safetyTimeoutSeconds}s) – waiting for exit...",
        )

        val trainingOutput =
            try {
                runTrainingProcess(
                    javaExe = provisioned.javaExecutable.absolutePath,
                    appDir = appDir,
                    aotFile = aotFile,
                    classpath = parsed.classpath,
                    javaOptions = parsed.javaOptions,
                    mainClass = parsed.mainClass,
                    tuningArgs = tuningArgs,
                    timeoutSeconds = aotConfig.safetyTimeoutSeconds,
                    targetOs = request.targetOs,
                    services = services,
                )
            } finally {
                provisioned.cleanup()
                if (jspawnhelper != null) {
                    CoreAotCache.resignJspawnhelper(
                        jspawnhelper,
                        entitlementsFile = request.macRuntimeEntitlementsFile,
                        logger = services.logger,
                    )
                }
            }

        if (!aotFile.isFile || aotFile.length() == 0L) {
            error("AOT training run did not produce ${aotFile.name} at ${aotFile.absolutePath}.\n$trainingOutput")
        }

        AotJarTimestamps.normalize(appJarDir)
        CoreAotCache.injectAotCacheIntoCfg(cfgFile, adapterArgs, services.logger)
        val cacheSizeKib = aotFile.length() / BYTES_PER_KIB
        services.logger.lifecycle("[aotCache] Complete: ${aotFile.absolutePath} (${cacheSizeKib}KB)")
        return aotFile
    }

    internal fun validateJdkVersion(
        request: AotCacheRequest,
        adapterCaching: Boolean,
        services: PackagingServices,
    ) {
        val majorVersion =
            request.jdkMajorVersion
                ?: runCatching { RuntimeImageStep.probeRuntime(request.javaHome, services).featureVersion }.getOrNull()
                ?: return
        if (majorVersion < CoreAotCache.MIN_AOT_JDK_VERSION) {
            error(
                "AOT cache generation requires JDK ${CoreAotCache.MIN_AOT_JDK_VERSION} or newer, " +
                    "but the configured JDK has major version $majorVersion at ${request.javaHome.absolutePath}. " +
                    "Set enableAotCache = false or configure a JDK ${CoreAotCache.MIN_AOT_JDK_VERSION}+ runtime.",
            )
        }
        if (adapterCaching && majorVersion < CoreAotCache.MIN_AOT_CPU_FEATURE_CHECK_JDK_VERSION) {
            services.logger.warn(
                "[aotCache] WARNING: compatibility = NATIVE caches machine code, but JDK $majorVersion " +
                    "does not validate CPU features when loading it. The application will crash with an " +
                    "illegal instruction on any CPU narrower than this build machine. Use the default " +
                    "COMPATIBILITY profile, or a JDK ${CoreAotCache.MIN_AOT_CPU_FEATURE_CHECK_JDK_VERSION}+ " +
                    "runtime where the JVM disables the cached code instead of crashing.",
            )
        }
    }

    internal fun resolveAppDir(dir: File): File {
        val directAppPayload =
            listOf("Contents/app", "app", "lib/app").any { File(dir, it).isDirectory }
        return if (directAppPayload) dir else CoreAotCache.findAppDir(dir)
    }

    private fun signJarLibrariesBeforeTraining(
        config: PackagingConfig,
        request: AotCacheRequest,
        appDir: File,
        services: PackagingServices,
    ) {
        if (!request.signJarLibraries || request.targetOs != TargetOs.Windows) return
        val dist = config.nativeDistributions
        val signing = dist.windows.signing
        if (!signing.enabled) return
        val ownedWorkDir = request.signingWorkDir == null
        val workDir =
            request.signingWorkDir ?: Files.createTempDirectory("nucleus-aot-signing").toFile()
        try {
            val description =
                request.windowsSigningDescription
                    ?: dist.appName
                    ?: dist.packageName
                    ?: appDir.name
            WindowsAppImageSigner(
                settings = signing,
                description = description,
                architecture = request.targetArch.toInternalArch(),
                workDir = workDir,
                exec = services.processExecutor,
                logger = services.logger,
            ).sign(appDir, WindowsAppImageSigner.Scope.JarLibraries)
        } finally {
            if (ownedWorkDir) workDir.deleteRecursively()
        }
    }

    @Suppress("LongParameterList")
    private fun runTrainingProcess(
        javaExe: String,
        appDir: File,
        aotFile: File,
        classpath: String,
        javaOptions: List<String>,
        mainClass: String,
        tuningArgs: List<String>,
        timeoutSeconds: Long,
        targetOs: TargetOs,
        services: PackagingServices,
    ): String {
        val javaArgs = CoreAotCache.buildAotJavaArgs(classpath, javaOptions, mainClass, aotFile, tuningArgs)
        val candidateDirs = CoreAotCache.buildAotTempFileCandidateDirs(appDir, aotFile)
        var argFile: File? = null
        try {
            val baseCmd =
                try {
                    argFile = CoreAotCache.createAotTempFileWithFallback("nucleus-aot-", ".args", candidateDirs)
                    CoreArgFile.writeArgFile(argFile, javaArgs)
                    listOf(javaExe, "@${argFile.absolutePath}")
                } catch (e: IllegalStateException) {
                    if (targetOs == TargetOs.Windows) {
                        throw IllegalStateException(
                            "Failed to create AOT @argfile on Windows. " +
                                "Cannot safely fall back to command-line arguments due to CreateProcess limits.",
                            e,
                        )
                    }
                    services.logger.warn(
                        "[aotCache] Failed to create @argfile, falling back to direct Java args: ${e.message}",
                    )
                    listOf(javaExe) + javaArgs
                }

            val logFile = CoreAotCache.createAotTempFileWithFallback("nucleus-aot-", ".log", candidateDirs)
            val headlessSetup = prepareHeadlessLinuxDisplay(baseCmd, targetOs, services.logger)
            try {
                val pb =
                    ProcessBuilder(headlessSetup.command)
                        .directory(appDir)
                        .redirectErrorStream(true)
                        .redirectOutput(logFile)
                headlessSetup.displayEnv?.let { pb.environment()["DISPLAY"] = it }
                if (CoreAotCache.isJvmciEnabled(javaExe, tuningArgs + javaOptions)) {
                    val env = pb.environment()
                    env[CoreAotCache.AOT_CHILD_OPTIONS_ENV] =
                        listOfNotNull(
                            env[CoreAotCache.AOT_CHILD_OPTIONS_ENV],
                            CoreAotCache.JVMCI_ADD_MODULES,
                        ).joinToString(" ")
                    services.logger.lifecycle(
                        "[aotCache] JVMCI is on: handing ${CoreAotCache.JVMCI_ADD_MODULES} to the assembly JVM",
                    )
                }

                val process = pb.start()
                val deadline = System.currentTimeMillis() + timeoutSeconds * MILLIS_PER_SECOND
                while (process.isAlive && System.currentTimeMillis() < deadline) {
                    Thread.sleep(TRAINING_POLL_INTERVAL_MS)
                }
                if (process.isAlive) {
                    services.logger.warn("[aotCache] App did not self-terminate within safety timeout, forcing kill")
                    process.destroyForcibly()
                }
                val exitCode = process.waitFor()
                val output = logFile.readText().takeLast(TRAINING_OUTPUT_TAIL_CHARS)
                if (output.isNotBlank()) {
                    services.logger.lifecycle("[aotCache] Output (exit $exitCode):\n$output")
                }
                cleanCrashDumps(appDir, services.logger)
                return output
            } finally {
                headlessSetup.xvfbProcess?.destroyForcibly()
                logFile.delete()
            }
        } finally {
            argFile?.delete()
        }
    }

    private fun prepareHeadlessLinuxDisplay(
        baseCmd: List<String>,
        targetOs: TargetOs,
        logger: NucleusLogger,
    ): HeadlessDisplaySetup {
        val needsDisplay =
            targetOs == TargetOs.Linux &&
                System.getenv("DISPLAY").isNullOrBlank() &&
                System.getenv("WAYLAND_DISPLAY").isNullOrBlank()
        if (!needsDisplay) return HeadlessDisplaySetup(baseCmd, null, null)

        val xvfbRun = findExecutableInPath("xvfb-run")
        if (xvfbRun != null) {
            return HeadlessDisplaySetup(listOf(xvfbRun.absolutePath, "-a") + baseCmd, null, null)
        }
        val xvfbBin = findExecutableInPath("Xvfb") ?: return HeadlessDisplaySetup(baseCmd, null, null)
        val display = ":99"
        val proc =
            ProcessBuilder(xvfbBin.absolutePath, display, "-screen", "0", "1280x1024x24")
                .redirectErrorStream(true)
                .start()
        Thread.sleep(XVFB_STARTUP_DELAY_MS)
        logger.lifecycle("[aotCache] Started Xvfb on $display")
        return HeadlessDisplaySetup(baseCmd, display, proc)
    }

    private fun cleanCrashDumps(
        appDir: File,
        logger: NucleusLogger,
    ) {
        appDir.listFiles()?.filter { it.name.startsWith("hs_err_pid") }?.forEach { hsErr ->
            logger.lifecycle("[aotCache] JVM crash dump: ${hsErr.name}")
            if (hsErr.extension == "log") {
                logger.lifecycle(hsErr.readText().take(CRASH_LOG_HEAD_CHARS))
            }
            hsErr.delete()
        }
    }

    private data class HeadlessDisplaySetup(
        val command: List<String>,
        val displayEnv: String?,
        val xvfbProcess: Process?,
    )
}
