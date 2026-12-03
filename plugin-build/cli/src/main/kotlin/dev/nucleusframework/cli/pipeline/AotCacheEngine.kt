package dev.nucleusframework.cli.pipeline

import dev.nucleusframework.packaging.AotCacheConfig
import dev.nucleusframework.cli.core.CliLogger
import dev.nucleusframework.cli.core.LogMode
import dev.nucleusframework.cli.core.ProcessRunner
import dev.nucleusframework.cli.core.ProcessSpec
import dev.nucleusframework.cli.core.cliFail
import dev.nucleusframework.desktop.application.internal.AotJarTimestamps
import dev.nucleusframework.packaging.AppImageResult
import dev.nucleusframework.packaging.JdkRuntimeInfo
import dev.nucleusframework.desktop.application.internal.CoreAotCache
import dev.nucleusframework.desktop.application.internal.CoreArgFile
import dev.nucleusframework.internal.utils.OS
import dev.nucleusframework.internal.utils.currentOS
import dev.nucleusframework.internal.utils.findExecutableInPath
import java.io.File

/**
 * Generates a JDK 25+ Project Leyden AOT cache (`app.aot`) for a packaged app-image by
 * delegating `.cfg` parsing/injection, launcher provisioning, JBR unsealing, and training arg
 * construction to `:core`'s [CoreAotCache].
 */
internal object AotCacheEngine {
    const val AOT_CACHE_FILENAME = CoreAotCache.AOT_CACHE_FILENAME

    /** Runs AOT training on [appImage] and injects the generated `app.aot` into its launcher `.cfg`. */
    fun generate(
        appImage: AppImageResult,
        aotConfig: AotCacheConfig,
        javaHome: File,
        jdkInfo: JdkRuntimeInfo,
        logger: CliLogger,
        runner: ProcessRunner,
    ): File {
        if (jdkInfo.featureVersion < CoreAotCache.MIN_AOT_JDK_VERSION) {
            cliFail(
                "AOT cache generation requires JDK ${CoreAotCache.MIN_AOT_JDK_VERSION}+, " +
                    "but found JDK ${jdkInfo.featureVersion} at ${javaHome.absolutePath}",
            )
        }
        val cfgFile =
            appImage.cfgFile
                ?: cliFail("No launcher .cfg file found in ${appImage.appDir.absolutePath}")
        val appPayloadDir = cfgFile.parentFile

        CoreAotCache.unsealConflictingJars(appPayloadDir, logger)
        AotJarTimestamps.normalize(appPayloadDir)

        val parsed = CoreAotCache.parseCfgFile(cfgFile, appPayloadDir)
        if (parsed.mainClass.isBlank()) {
            cliFail("Could not parse app.mainclass from ${cfgFile.absolutePath}")
        }
        val aotFile = appPayloadDir.resolve(AOT_CACHE_FILENAME)
        if (aotFile.exists()) aotFile.delete()

        val provisioned = CoreAotCache.provisionJavaLauncher(appImage.appDir, javaHome, logger)
        val disableAdapters = aotConfig.compatibility.disableAdapterCaching || !aotConfig.adapterCaching
        val adapterArgs = CoreAotCache.buildAotAdapterCachingArgs(adapterCaching = !disableAdapters)
        val tuningArgs = CoreAotCache.buildAotTrainingTuningArgs(adapterArgs, aotConfig.extraTrainingJvmArgs)
        val javaArgs =
            CoreAotCache.buildAotJavaArgs(
                classpath = parsed.classpath,
                javaOptions = parsed.javaOptions,
                mainClass = parsed.mainClass,
                aotCacheFile = aotFile,
                tuningArgs = tuningArgs,
            )

        val argFile =
            CoreAotCache.createAotTempFileWithFallback(
                prefix = "nucleus-aot-",
                suffix = ".args",
                candidateDirs = CoreAotCache.buildAotTempFileCandidateDirs(appImage.appDir, aotFile),
            )
        CoreArgFile.writeArgFile(argFile, javaArgs)

        val extraEnv =
            if (CoreAotCache.isJvmciEnabled(provisioned.javaExecutable.absolutePath, tuningArgs + parsed.javaOptions)) {
                mapOf(CoreAotCache.AOT_CHILD_OPTIONS_ENV to CoreAotCache.JVMCI_ADD_MODULES)
            } else {
                emptyMap()
            }

        val needsXvfb =
            currentOS == OS.Linux &&
                System.getenv("DISPLAY").isNullOrBlank() &&
                System.getenv("WAYLAND_DISPLAY").isNullOrBlank()
        val xvfb = if (needsXvfb) findExecutableInPath("xvfb-run") else null

        val (exe, finalArgs) =
            if (xvfb != null) {
                xvfb to listOf("-a", provisioned.javaExecutable.absolutePath, "@${argFile.absolutePath}")
            } else {
                provisioned.javaExecutable to listOf("@${argFile.absolutePath}")
            }

        val jspawnhelper = CoreAotCache.findJspawnhelper(appImage.appDir)
        if (jspawnhelper != null) {
            CoreAotCache.resignJspawnhelper(jspawnhelper, entitlementsFile = null, logger = logger)
        }

        logger.lifecycle(
            "Generating JDK ${jdkInfo.featureVersion} AOT cache (timeout=${aotConfig.safetyTimeoutSeconds}s)...",
        )
        val res =
            try {
                runner.run(
                    ProcessSpec(
                        executable = exe,
                        args = finalArgs,
                        workingDir = appPayloadDir,
                        environment = extraEnv,
                        checkExitCode = false,
                        logMode = LogMode.OnlyWhenVerbose,
                        timeoutSeconds = aotConfig.safetyTimeoutSeconds,
                    ),
                )
            } finally {
                argFile.delete()
                provisioned.cleanup()
            }

        if (!aotFile.isFile || aotFile.length() == 0L) {
            val detail = (res.stderr.ifBlank { res.stdout }).takeLast(MAX_ERROR_TAIL)
            cliFail(
                "AOT training run did not produce ${aotFile.name} " +
                    "(exitCode=${res.exitCode}, timedOut=${res.timedOut}).\n$detail",
            )
        }

        AotJarTimestamps.normalize(appPayloadDir)
        CoreAotCache.injectAotCacheIntoCfg(cfgFile, adapterArgs, logger)
        logger.lifecycle("Generated AOT cache: ${aotFile.absolutePath} (${aotFile.length() / BYTES_PER_KIB} KiB)")
        return aotFile
    }

    private const val MAX_ERROR_TAIL = 1200
    private const val BYTES_PER_KIB = 1024L
}
