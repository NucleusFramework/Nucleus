package dev.nucleusframework.cli.pipeline

import dev.nucleusframework.cli.config.AotCacheConfig
import dev.nucleusframework.cli.core.CliLogger
import dev.nucleusframework.cli.core.HostOs
import dev.nucleusframework.cli.core.LogMode
import dev.nucleusframework.cli.core.OsUtils
import dev.nucleusframework.cli.core.ProcessRunner
import dev.nucleusframework.cli.core.ProcessSpec
import dev.nucleusframework.cli.core.cliFail
import dev.nucleusframework.cli.toolchains.JdkInfo
import java.io.File

/**
 * Generates a JDK 25+ Project Leyden AOT cache (`app.aot`) for a packaged app-image:
 * 1. Verifies JDK 25+.
 * 2. Parses the launcher `.cfg` file to extract the exact classpath, `java-options`, and `mainClass`.
 * 3. Runs a training execution with `-XX:AOTCacheOutput=...` (wrapping in `xvfb-run` on headless
 *    Linux when no display server is present), passing `-Dnucleus.aot.mode=training`.
 * 4. Pins JAR modification times so installers never invalidate the AOT cache.
 * 5. Injects `-XX:AOTCache=$APPDIR/app.aot` into the launcher `.cfg`.
 */
internal object AotCacheEngine {
    const val AOT_CACHE_FILENAME = "app.aot"
    private const val MIN_AOT_JDK = 25
    private const val PINNED_JAR_MTIME_MILLIS = 1_704_067_200_000L // 2024-01-01T00:00:00Z

    /** Runs AOT training on [appImage] and injects the generated `app.aot` into its launcher `.cfg`. */
    fun generate(
        appImage: AppImageResult,
        aotConfig: AotCacheConfig,
        javaHome: File,
        jdkInfo: JdkInfo,
        logger: CliLogger,
        runner: ProcessRunner,
    ): File {
        if (jdkInfo.featureVersion < MIN_AOT_JDK) {
            dev.nucleusframework.cli.core.cliFail(
                "AOT cache generation requires JDK $MIN_AOT_JDK+, but found JDK ${jdkInfo.featureVersion} " +
                    "at ${javaHome.absolutePath}",
            )
        }
        val cfgFile =
            appImage.cfgFile
                ?: dev.nucleusframework.cli.core.cliFail(
                    "No launcher .cfg file found in ${appImage.appDir.absolutePath}",
                )
        val appPayloadDir = cfgFile.parentFile

        // Pin all JAR timestamps BEFORE training so the recorded metadata is deterministic.
        val jarFiles =
            appPayloadDir
                .listFiles { f -> f.isFile && f.extension.equals("jar", ignoreCase = true) }
                .orEmpty()
        for (jar in jarFiles) {
            jar.setLastModified(PINNED_JAR_MTIME_MILLIS)
        }

        val parsed = parseCfg(cfgFile, appPayloadDir)
        val aotFile = appPayloadDir.resolve(AOT_CACHE_FILENAME)
        if (aotFile.exists()) aotFile.delete()

        val provisioned = provisionJavaLauncher(appImage.appDir, javaHome, logger)
        val disableAdapters = aotConfig.compatibility.disableAdapterCaching || !aotConfig.adapterCaching
        val adapterArgs =
            if (disableAdapters) {
                listOf("-XX:+UnlockDiagnosticVMOptions", "-XX:-AOTAdapterCaching")
            } else {
                emptyList()
            }
        val javaArgs = mutableListOf<String>()
        javaArgs += "-XX:AOTCacheOutput=${aotFile.absolutePath}"
        javaArgs.addAll(adapterArgs)
        javaArgs += "-Dnucleus.aot.mode=training"
        javaArgs += "-Dnucleus.tao.fatalErrorDialog=false"
        javaArgs.addAll(parsed.javaOptions)
        javaArgs.addAll(aotConfig.extraTrainingJvmArgs)
        javaArgs += listOf("-cp", parsed.classpath)
        javaArgs += parsed.mainClass

        val needsXvfb =
            OsUtils.currentOs == HostOs.Linux &&
                System.getenv("DISPLAY").isNullOrBlank() &&
                System.getenv("WAYLAND_DISPLAY").isNullOrBlank()
        val xvfb = if (needsXvfb) OsUtils.findInPath("xvfb-run") else null

        val (exe, finalArgs) =
            if (xvfb != null) {
                xvfb to (listOf("-a", provisioned.javaExecutable.absolutePath) + javaArgs)
            } else {
                provisioned.javaExecutable to javaArgs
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
                        checkExitCode = false,
                        logMode = LogMode.OnlyWhenVerbose,
                        timeoutSeconds = aotConfig.safetyTimeoutSeconds,
                    ),
                )
            } finally {
                provisioned.cleanup()
            }

        if (!aotFile.isFile || aotFile.length() == 0L) {
            val detail = (res.stderr.ifBlank { res.stdout }).takeLast(MAX_ERROR_TAIL)
            dev.nucleusframework.cli.core.cliFail(
                "AOT training run did not produce ${aotFile.name} " +
                    "(exitCode=${res.exitCode}, timedOut=${res.timedOut}).\n$detail",
            )
        }

        // Re-pin JAR timestamps after training and inject -XX:AOTCache into the launcher .cfg.
        for (jar in jarFiles) {
            jar.setLastModified(PINNED_JAR_MTIME_MILLIS)
        }
        injectAotIntoCfg(cfgFile, adapterArgs)
        logger.lifecycle("Generated AOT cache: ${aotFile.absolutePath} (${aotFile.length() / BYTES_PER_KIB} KiB)")
        return aotFile
    }

    private const val MAX_ERROR_TAIL = 1200
    private const val BYTES_PER_KIB = 1024L
    private val WINDOWS_ESSENTIAL_DLLS = setOf("jli.dll", "vcruntime140.dll", "msvcp140.dll", "ucrtbase.dll")

    private data class ProvisionedLauncher(
        val javaExecutable: File,
        val createdFiles: List<File>,
        val createdBinDir: File?,
    ) {
        fun cleanup() {
            createdFiles.forEach { it.delete() }
            if (createdBinDir != null && createdBinDir.listFiles().isNullOrEmpty()) {
                createdBinDir.delete()
            }
        }
    }

    private fun provisionJavaLauncher(
        appDir: File,
        javaHome: File,
        logger: CliLogger,
    ): ProvisionedLauncher {
        val toolchainJava = OsUtils.jvmTool(javaHome, "java")
        val runtimeHome =
            listOf(
                appDir.resolve("Contents/runtime/Contents/Home"),
                appDir.resolve("runtime"),
                appDir.resolve("lib/runtime"),
            ).firstOrNull { it.isDirectory }
                ?: run {
                    logger.warn("Bundled runtime not found in ${appDir.absolutePath}; training with toolchain java")
                    return ProvisionedLauncher(toolchainJava, emptyList(), null)
                }

        val runtimeBinDir = runtimeHome.resolve("bin")
        val exeName = if (OsUtils.currentOs == HostOs.Windows) "java.exe" else "java"
        val provisionedJava = runtimeBinDir.resolve(exeName)
        if (provisionedJava.isFile) {
            return ProvisionedLauncher(provisionedJava, emptyList(), null)
        }

        val createdBinDir = if (!runtimeBinDir.exists()) runtimeBinDir else null
        runtimeBinDir.mkdirs()
        val createdFiles = mutableListOf<File>()
        toolchainJava.copyTo(provisionedJava, overwrite = true)
        provisionedJava.setExecutable(true)
        createdFiles += provisionedJava

        if (OsUtils.currentOs == HostOs.Windows) {
            toolchainJava.parentFile
                ?.listFiles()
                ?.filter { it.name.lowercase(java.util.Locale.ROOT) in WINDOWS_ESSENTIAL_DLLS }
                ?.forEach { dll ->
                    val target = runtimeBinDir.resolve(dll.name)
                    if (!target.exists()) {
                        dll.copyTo(target, overwrite = false)
                        createdFiles += target
                    }
                }
        }
        logger.debug("Provisioned temporary java launcher in bundled runtime: ${provisionedJava.absolutePath}")
        return ProvisionedLauncher(provisionedJava, createdFiles, createdBinDir)
    }

    private data class ParsedCfg(
        val mainClass: String,
        val classpath: String,
        val javaOptions: List<String>,
    )

    private fun parseCfg(
        cfgFile: File,
        appDir: File,
    ): ParsedCfg {
        var mainClass = ""
        val cpEntries = mutableListOf<String>()
        val javaOptions = mutableListOf<String>()
        var section = ""

        for (rawLine in cfgFile.readLines()) {
            val line = rawLine.trim()
            val expanded = line.replace("\$APPDIR", appDir.absolutePath)
            when {
                line.isEmpty() || line.startsWith("#") -> Unit
                line.startsWith("[") && line.endsWith("]") -> section = line
                section == "[Application]" && expanded.startsWith("app.mainclass=") ->
                    mainClass = expanded.substringAfter("app.mainclass=")
                section == "[Application]" && expanded.startsWith("app.classpath=") ->
                    cpEntries += expanded.substringAfter("app.classpath=")
                section == "[JavaOptions]" && expanded.startsWith("java-options=") -> {
                    val opt = expanded.substringAfter("java-options=")
                    if (!opt.startsWith("-XX:AOTCache")) javaOptions += opt
                }
            }
        }
        if (mainClass.isBlank()) {
            cliFail("Could not parse app.mainclass from ${cfgFile.absolutePath}")
        }
        return ParsedCfg(
            mainClass = mainClass,
            classpath = cpEntries.joinToString(File.pathSeparator),
            javaOptions = javaOptions,
        )
    }

    private fun injectAotIntoCfg(
        cfgFile: File,
        adapterArgs: List<String>,
    ) {
        val optsToInject =
            buildList {
                add("java-options=-XX:AOTCache=\$APPDIR/$AOT_CACHE_FILENAME")
                adapterArgs.forEach { add("java-options=$it") }
            }
        val managedPrefixes =
            setOf(
                "java-options=-XX:AOTCache=",
                "java-options=-XX:+UnlockDiagnosticVMOptions",
                "java-options=-XX:-AOTAdapterCaching",
            )
        val lines =
            cfgFile
                .readLines()
                .filterNot { line -> managedPrefixes.any { line.trim().startsWith(it) } }
                .toMutableList()
        val javaOptsIdx = lines.indexOfFirst { it.trim() == "[JavaOptions]" }
        if (javaOptsIdx >= 0) {
            lines.addAll(javaOptsIdx + 1, optsToInject)
        } else {
            lines.add("[JavaOptions]")
            lines.addAll(optsToInject)
        }
        cfgFile.writeText(lines.joinToString(System.lineSeparator()) + System.lineSeparator())
    }
}
