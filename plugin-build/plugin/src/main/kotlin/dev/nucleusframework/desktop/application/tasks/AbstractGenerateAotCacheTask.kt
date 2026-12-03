/*
 * Copyright 2020-2022 JetBrains s.r.o. and respective authors and developers.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

package dev.nucleusframework.desktop.application.tasks

import dev.nucleusframework.desktop.application.dsl.WindowsSigningSettings
import dev.nucleusframework.desktop.application.internal.AotJarTimestamps
import dev.nucleusframework.desktop.application.internal.CoreAotCache
import dev.nucleusframework.desktop.application.internal.CoreArgFile
import dev.nucleusframework.desktop.application.internal.JvmRuntimeProperties
import dev.nucleusframework.desktop.application.internal.WindowsAppImageSigner
import dev.nucleusframework.desktop.application.internal.asNucleusLogger
import dev.nucleusframework.desktop.tasks.AbstractNucleusTask
import dev.nucleusframework.internal.utils.OS
import dev.nucleusframework.internal.utils.currentArch
import dev.nucleusframework.internal.utils.currentOS
import dev.nucleusframework.internal.utils.notNullProperty
import dev.nucleusframework.internal.utils.nullableProperty
import org.gradle.api.GradleException
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault
import java.io.File

internal const val AOT_CACHE_FILENAME = CoreAotCache.AOT_CACHE_FILENAME
private const val BYTES_PER_KIB = 1024
private const val MILLIS_PER_SECOND = 1000L
private const val XVFB_STARTUP_DELAY_MS = 1000L
private const val TRAINING_POLL_INTERVAL_MS = 500L
private const val TRAINING_OUTPUT_TAIL_CHARS = 3000
private const val CRASH_LOG_HEAD_CHARS = 2000

internal fun buildAotJavaArgs(
    classpath: String,
    javaOptions: List<String>,
    mainClass: String,
    aotCacheFile: File,
    tuningArgs: List<String> = emptyList(),
): List<String> = CoreAotCache.buildAotJavaArgs(classpath, javaOptions, mainClass, aotCacheFile, tuningArgs)

internal fun buildAotAdapterCachingArgs(adapterCaching: Boolean): List<String> =
    CoreAotCache.buildAotAdapterCachingArgs(adapterCaching)

internal fun buildAotTrainingTuningArgs(
    adapterCachingArgs: List<String>,
    extraArgs: List<String>,
): List<String> = CoreAotCache.buildAotTrainingTuningArgs(adapterCachingArgs, extraArgs)

internal fun writeJavaArgFile(
    file: File,
    args: List<String>,
) = CoreArgFile.writeArgFile(file, args)

internal fun escapeArgForArgFile(arg: String): String = CoreArgFile.escapeToken(arg)

internal fun buildAotTempFileCandidateDirs(
    appDir: File,
    aotCacheFile: File,
    tmpDirPath: String? = System.getProperty("java.io.tmpdir"),
): List<File> = CoreAotCache.buildAotTempFileCandidateDirs(appDir, aotCacheFile, tmpDirPath)

internal fun createAotTempFileWithFallback(
    prefix: String,
    suffix: String,
    candidateDirs: List<File>,
): File = CoreAotCache.createAotTempFileWithFallback(prefix, suffix, candidateDirs)

/**
 * Generates a JDK 25+ AOT cache for a Compose Desktop distributable.
 *
 * The application **must** self-terminate during training by calling `System.exit(0)`.
 * Use `AotRuntime.isTraining()` from the `aot-runtime` module to detect training mode.
 */
@DisableCachingByDefault(because = "AOT cache generation depends on runtime behavior")
abstract class AbstractGenerateAotCacheTask : AbstractNucleusTask() {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val distributableDir: DirectoryProperty

    @get:Internal
    val javaHome: Property<String> =
        objects.notNullProperty<String>().apply {
            set(providers.systemProperty("java.home"))
        }

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    @get:Optional
    val javaRuntimePropertiesFile: RegularFileProperty = objects.fileProperty()

    /** Runtime entitlements file for macOS. Used to re-sign jspawnhelper after AOT training. */
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    @get:Optional
    val macRuntimeEntitlementsFile: RegularFileProperty = objects.fileProperty()

    /** Safety timeout in seconds. The task will force-kill the app if it has not exited within this time. */
    @get:Input
    val safetyTimeoutSeconds: Property<Long> =
        objects.notNullProperty<Long>().apply {
            set(CoreAotCache.DEFAULT_SAFETY_TIMEOUT_SECONDS)
        }

    /**
     * Whether the cache may contain CPU-specific adapter code. `false` (the default) keeps the
     * cache portable across CPUs.
     */
    @get:Input
    val adapterCaching: Property<Boolean> =
        objects.notNullProperty<Boolean>().apply {
            set(false)
        }

    /** Windows signing settings, read to sign the DLLs inside JARs before training. */
    @get:Internal
    internal var windowsSigning: WindowsSigningSettings? = null

    /** Description stamped on those signatures, the product name electron-builder uses. */
    @get:Internal
    internal val windowsSigningDescription: Property<String> = objects.nullableProperty()

    /** Whether DLLs inside JARs are signed before training. */
    @get:Input
    internal val signJarLibraries: Property<Boolean> = objects.notNullProperty(false)

    /** Extra JVM arguments passed to the training run only. */
    @get:Input
    val extraTrainingJvmArgs: ListProperty<String> = objects.listProperty(String::class.java)

    /**
     * Trains the AOT cache by running the packaged app with the options of its launcher `.cfg`, then adds the
     * cache to the `.cfg` so the launcher uses it.
     */
    @TaskAction
    fun execute() {
        checkJdkVersion()

        val baseDir = distributableDir.get().asFile
        val appDir = CoreAotCache.findAppDir(baseDir)

        logger.lifecycle("[aotCache] Processing ${appDir.name}")

        val appJarDir = CoreAotCache.findAppJarDir(appDir)
        val coreLogger = logger.asNucleusLogger()
        val launcher = CoreAotCache.provisionJavaLauncher(appDir, File(javaHome.get()), coreLogger)

        val cfgFile =
            appJarDir.listFiles()?.firstOrNull { it.extension == "cfg" }
                ?: throw GradleException("No .cfg file found in $appJarDir")
        val parsed = CoreAotCache.parseCfgFile(cfgFile, appJarDir)

        signJarLibrariesBeforeTraining(appDir)

        val runtimeTuningArgs = CoreAotCache.buildAotAdapterCachingArgs(adapterCaching.get())
        val aotCacheFile = File(appJarDir, AOT_CACHE_FILENAME)
        val spec =
            TrainingSpec(
                classpath = parsed.classpath,
                javaOptions = parsed.javaOptions,
                mainClass = parsed.mainClass,
                tuningArgs = CoreAotCache.buildAotTrainingTuningArgs(runtimeTuningArgs, extraTrainingJvmArgs.get()),
            )

        generateAotCache(launcher.javaExecutable.absolutePath, appDir, appJarDir, aotCacheFile, spec)
        CoreAotCache.injectAotCacheIntoCfg(cfgFile, runtimeTuningArgs, coreLogger)

        val cacheSizeKib = aotCacheFile.length() / BYTES_PER_KIB
        logger.lifecycle("[aotCache] Complete: ${aotCacheFile.absolutePath} (${cacheSizeKib}KB)")
    }

    private fun signJarLibrariesBeforeTraining(appDir: File) {
        if (!signJarLibraries.get()) return
        val signing = windowsSigning ?: return
        WindowsAppImageSigner(
            settings = signing,
            description = windowsSigningDescription.get(),
            architecture = currentArch,
            workDir = File(temporaryDir, "signing"),
            runTool = runExternalTool,
            logger = logger,
        ).sign(appDir, WindowsAppImageSigner.Scope.JarLibraries)
    }

    private fun checkJdkVersion() {
        val propsFile = javaRuntimePropertiesFile.orNull?.asFile ?: return
        if (!propsFile.exists()) return
        val props = JvmRuntimeProperties.readFromFile(propsFile)
        if (props.majorVersion < CoreAotCache.MIN_AOT_JDK_VERSION) {
            throw GradleException(
                "AOT cache generation requires JDK ${CoreAotCache.MIN_AOT_JDK_VERSION} or newer, " +
                    "but the configured JDK has major version ${props.majorVersion}. " +
                    "Set enableAotCache = false or configure a JDK ${CoreAotCache.MIN_AOT_JDK_VERSION}+ runtime.",
            )
        }
        warnIfCachedCodeIsUnvalidated(props.majorVersion)
    }

    private fun warnIfCachedCodeIsUnvalidated(majorVersion: Int) {
        if (!adapterCaching.get() || majorVersion >= CoreAotCache.MIN_AOT_CPU_FEATURE_CHECK_JDK_VERSION) return
        logger.warn(
            "[aotCache] WARNING: compatibility = NATIVE caches machine code, but JDK $majorVersion " +
                "does not validate CPU features when loading it. The application will crash with an " +
                "illegal instruction on any CPU narrower than this build machine. Use the default " +
                "COMPATIBILITY profile, or a JDK ${CoreAotCache.MIN_AOT_CPU_FEATURE_CHECK_JDK_VERSION}+ runtime " +
                "where the JVM disables the cached code instead of crashing.",
        )
    }

    private data class TrainingSpec(
        val classpath: String,
        val javaOptions: List<String>,
        val mainClass: String,
        val tuningArgs: List<String>,
    )

    private fun generateAotCache(
        javaExe: String,
        appDir: File,
        appJarDir: File,
        aotCacheFile: File,
        spec: TrainingSpec,
    ) {
        val coreLogger = logger.asNucleusLogger()
        CoreAotCache.unsealConflictingJars(appJarDir, coreLogger)
        if (currentOS == OS.Windows) AotJarTimestamps.normalize(appJarDir)

        val jspawnhelper = CoreAotCache.findJspawnhelper(appDir)
        if (jspawnhelper != null) {
            CoreAotCache.resignJspawnhelper(jspawnhelper, entitlementsFile = null, logger = coreLogger)
        }

        if (spec.tuningArgs.isNotEmpty()) {
            logger.lifecycle("[aotCache] Tuning: ${spec.tuningArgs.joinToString(" ")}")
        }
        logger.lifecycle("[aotCache] Training – waiting for the application to exit...")
        try {
            runAotCacheCreation(javaExe, appDir, aotCacheFile, spec)
        } finally {
            if (jspawnhelper != null) {
                CoreAotCache.resignJspawnhelper(
                    jspawnhelper,
                    entitlementsFile = macRuntimeEntitlementsFile.orNull?.asFile,
                    logger = coreLogger,
                )
            }
        }

        if (!aotCacheFile.exists()) {
            throw GradleException("AOT cache file was not created at ${aotCacheFile.absolutePath}")
        }
    }

    private fun runAotCacheCreation(
        javaExe: String,
        appDir: File,
        aotCacheFile: File,
        spec: TrainingSpec,
    ) {
        val javaArgs =
            CoreAotCache.buildAotJavaArgs(
                classpath = spec.classpath,
                javaOptions = spec.javaOptions,
                mainClass = spec.mainClass,
                aotCacheFile = aotCacheFile,
                tuningArgs = spec.tuningArgs,
            )
        val candidateDirs = CoreAotCache.buildAotTempFileCandidateDirs(appDir, aotCacheFile)
        var argFile: File? = null
        try {
            val javaLauncherArgs =
                try {
                    argFile = CoreAotCache.createAotTempFileWithFallback("nucleus-aot-", ".args", candidateDirs)
                    CoreArgFile.writeArgFile(argFile, javaArgs)
                    listOf(javaExe, "@${argFile.absolutePath}")
                } catch (e: IllegalStateException) {
                    if (currentOS == OS.Windows) {
                        throw GradleException(
                            "Failed to create AOT @argfile on Windows. " +
                                "Cannot safely fall back to command-line arguments due to CreateProcess length limits.",
                            e,
                        )
                    }
                    logger.warn("[aotCache] Failed to create @argfile, falling back to direct Java args: ${e.message}")
                    listOf(javaExe) + javaArgs
                }

            val logFile = CoreAotCache.createAotTempFileWithFallback("nucleus-aot-", ".log", candidateDirs)
            var xvfbProcess: Process? = null
            try {
                val processBuilder =
                    ProcessBuilder(javaLauncherArgs)
                        .directory(appDir)
                        .redirectErrorStream(true)
                        .redirectOutput(logFile)
                if (CoreAotCache.isJvmciEnabled(javaExe, spec.tuningArgs + spec.javaOptions)) {
                    val env = processBuilder.environment()
                    env[CoreAotCache.AOT_CHILD_OPTIONS_ENV] =
                        listOfNotNull(
                            env[CoreAotCache.AOT_CHILD_OPTIONS_ENV],
                            CoreAotCache.JVMCI_ADD_MODULES,
                        ).joinToString(" ")
                    logger.lifecycle(
                        "[aotCache] JVMCI is on: handing ${CoreAotCache.JVMCI_ADD_MODULES} to the assembly JVM",
                    )
                }

                if (currentOS == OS.Linux && System.getenv("DISPLAY").isNullOrEmpty()) {
                    val display = ":99"
                    xvfbProcess =
                        ProcessBuilder("Xvfb", display, "-screen", "0", "1280x1024x24")
                            .redirectErrorStream(true)
                            .start()
                    Thread.sleep(XVFB_STARTUP_DELAY_MS)
                    processBuilder.environment()["DISPLAY"] = display
                    logger.lifecycle("[aotCache] Started Xvfb on $display")
                }

                val process = processBuilder.start()
                val deadline = System.currentTimeMillis() + safetyTimeoutSeconds.get() * MILLIS_PER_SECOND
                while (process.isAlive && System.currentTimeMillis() < deadline) {
                    Thread.sleep(TRAINING_POLL_INTERVAL_MS)
                }
                if (process.isAlive) {
                    logger.warn("[aotCache] App did not self-terminate within safety timeout, forcing kill")
                    process.destroyForcibly()
                }
                val exitCode = process.waitFor()
                val output = logFile.readText().takeLast(TRAINING_OUTPUT_TAIL_CHARS)
                if (output.isNotBlank()) {
                    logger.lifecycle("[aotCache] Output (exit $exitCode):\n$output")
                }
                cleanCrashDumps(appDir)
            } finally {
                xvfbProcess?.destroyForcibly()
                logFile.delete()
            }
        } finally {
            argFile?.delete()
        }
    }

    private fun cleanCrashDumps(appDir: File) {
        appDir.listFiles()?.filter { it.name.startsWith("hs_err_pid") }?.forEach { hsErr ->
            logger.lifecycle("[aotCache] JVM crash dump: ${hsErr.name}")
            if (hsErr.extension == "log") {
                logger.lifecycle(hsErr.readText().take(CRASH_LOG_HEAD_CHARS))
            }
            hsErr.delete()
        }
    }
}
