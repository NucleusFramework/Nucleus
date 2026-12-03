package dev.nucleusframework.cli.pipeline

import dev.nucleusframework.cli.config.ConfigLoader
import dev.nucleusframework.cli.config.EffectiveOptimizations
import dev.nucleusframework.cli.config.LoadedConfig
import dev.nucleusframework.cli.core.CliLogger
import dev.nucleusframework.cli.core.FileUtils
import dev.nucleusframework.cli.core.HostOs
import dev.nucleusframework.cli.core.LogMode
import dev.nucleusframework.cli.core.NucleusCliException
import dev.nucleusframework.cli.core.OsUtils
import dev.nucleusframework.cli.core.ProcessRunner
import dev.nucleusframework.cli.core.ProcessSpec
import java.io.File
import java.util.jar.JarFile

/** Resolved build inputs ready to flow into the packaging pipeline. */
data class ResolvedInputs(
    val mainClass: String,
    val mainJar: File,
    val runtimeJars: List<File>,
    val isUberJar: Boolean,
    val stagedAppResourcesDir: File,
    val outputDir: File,
    val workDir: File,
    val optimizations: EffectiveOptimizations,
    val packageName: String,
    val appName: String,
    val packageVersion: String,
    val effectiveJvmArgs: List<String>,
)

/**
 * Ingests JVM artifacts from any build system (Maven, Amper, Bazel, Mill, sbt, `kotlinc`, custom
 * scripts), optionally runs `build.command`, resolves `mainClass`/`mainJar`/runtime JARs, stages
 * platform-layered `appResourcesDir`, and computes effective JVM options.
 */
internal object BuildInputResolver {
    private const val COMPACT_HEAP_XMS = "-Xms32m"
    private const val COMPACT_HEAP_MAX_RAM = "-XX:MaxRAMPercentage=25"
    private const val MALLOC_ARENA_PROP = "-Dnucleus.optimization.mallocArenaMax=2"
    private const val PARTIAL_REDRAW_PROP = "-Dnucleus.tao.partialRedraw=true"

    /** Runs optional `build.command` and resolves all packaging inputs for [loaded]. */
    fun resolve(
        loaded: LoadedConfig,
        logger: CliLogger,
        runner: ProcessRunner,
        requireJars: Boolean = true,
    ): ResolvedInputs {
        val cfg = loaded.config
        val projectDir = loaded.projectDir
        val outputDir = FileUtils.resolvePath(projectDir, cfg.build.outputDir)
        val workDir = outputDir.resolve("work").apply { mkdirs() }

        runBuildCommandIfConfigured(cfg.build.command, cfg.build.workingDir, projectDir, logger, runner)

        val (jars, explicitMainJar, isUberJar) = collectJars(loaded)
        if (requireJars && jars.isEmpty()) {
            throw NucleusCliException(
                "No input JARs found. Configure build.uberJar, build.classpathDir, build.classpathFile, " +
                    "or build.classpath (or pass --uber-jar / --classpath-dir / --classpath-file).",
            )
        }

        val mainJar = resolveMainJar(jars, explicitMainJar, cfg.build.mainClass ?: cfg.application.mainClass)
        val mainClass =
            cfg.build.mainClass
                ?: cfg.application.mainClass
                ?: mainJar?.let(::readManifestMainClass)
                ?: if (requireJars) {
                    throw NucleusCliException(
                        "mainClass is required (set build.mainClass, application.mainClass, --main-class, " +
                            "or include Main-Class in ${mainJar?.name ?: "main JAR"} manifest).",
                    )
                } else {
                    ""
                }

        val stagedResources = stageAppResources(cfg.build.appResourcesDir, projectDir, workDir.resolve("app-resources"))
        val optimizations = ConfigLoader.resolveOptimizations(cfg.application)
        val dist = cfg.application.nativeDistributions
        val packageName = dist.packageName ?: mainJar?.nameWithoutExtension ?: projectDir.name
        val appName = dist.appName ?: packageName
        val effectiveJvmArgs = buildEffectiveJvmArgs(cfg.application, optimizations)

        return ResolvedInputs(
            mainClass = mainClass,
            mainJar = mainJar ?: workDir.resolve("placeholder.jar"),
            runtimeJars = jars,
            isUberJar = isUberJar,
            stagedAppResourcesDir = stagedResources,
            outputDir = outputDir,
            workDir = workDir,
            optimizations = optimizations,
            packageName = packageName,
            appName = appName,
            packageVersion = dist.packageVersion,
            effectiveJvmArgs = effectiveJvmArgs,
        )
    }

    private fun runBuildCommandIfConfigured(
        command: String?,
        workingDir: String?,
        projectDir: File,
        logger: CliLogger,
        runner: ProcessRunner,
    ) {
        if (command.isNullOrBlank()) return
        val cwd = workingDir?.let { FileUtils.resolvePath(projectDir, it) } ?: projectDir
        logger.lifecycle("Running build.command: $command")
        val (shell, flag) =
            if (OsUtils.currentOs == HostOs.Windows) {
                (OsUtils.findInPath("cmd.exe") ?: File("cmd.exe")) to "/c"
            } else {
                (OsUtils.findInPath("sh") ?: File("/bin/sh")) to "-c"
            }
        runner.run(
            ProcessSpec(
                executable = shell,
                args = listOf(flag, command),
                workingDir = cwd,
                logMode = LogMode.Always,
            ),
        )
    }

    private fun collectJars(loaded: LoadedConfig): Triple<List<File>, File?, Boolean> {
        val build = loaded.config.build
        val projectDir = loaded.projectDir

        // Mode 1: Uber / Fat / Deploy JAR
        if (!build.uberJar.isNullOrBlank()) {
            val uber = FileUtils.resolvePath(projectDir, build.uberJar)
            if (!uber.isFile) {
                dev.nucleusframework.cli.core.cliFail("Configured build.uberJar not found: ${uber.absolutePath}")
            }
            return Triple(listOf(uber), uber, true)
        }

        val collected = linkedSetOf<File>()
        val explicitMain =
            build.mainJar?.takeIf { it.isNotBlank() }?.let { path ->
                val f = FileUtils.resolvePath(projectDir, path)
                if (!f.isFile) {
                    dev.nucleusframework.cli.core.cliFail("Configured build.mainJar not found: ${f.absolutePath}")
                }
                collected += f.canonicalFile
                f.canonicalFile
            }

        // Mode 2: Directory of JARs
        build.classpathDir?.takeIf { it.isNotBlank() }?.let { dirPath ->
            val dir = FileUtils.resolvePath(projectDir, dirPath)
            if (!dir.isDirectory) {
                dev.nucleusframework.cli.core.cliFail(
                    "Configured build.classpathDir is not a directory: ${dir.absolutePath}",
                )
            }
            dir
                .walkTopDown()
                .filter { it.isFile && it.extension.equals("jar", ignoreCase = true) }
                .sortedBy { it.name }
                .forEach { collected += it.canonicalFile }
        }

        // Mode 3: Classpath file (newline / ':' / ';' separated)
        build.classpathFile?.takeIf { it.isNotBlank() }?.let { cpFilePath ->
            val cpFile = FileUtils.resolvePath(projectDir, cpFilePath)
            if (!cpFile.isFile) {
                dev.nucleusframework.cli.core.cliFail(
                    "Configured build.classpathFile not found: ${cpFile.absolutePath}",
                )
            }
            val raw = cpFile.readText(Charsets.UTF_8)
            val tokens = raw.split('\n', '\r', File.pathSeparatorChar, ';').map { it.trim() }.filter { it.isNotEmpty() }
            for (token in tokens) {
                val entry = FileUtils.resolvePath(projectDir, token)
                if (entry.isFile && entry.extension.equals("jar", ignoreCase = true)) {
                    collected += entry.canonicalFile
                }
            }
        }

        // Mode 4: Explicit classpath list
        for (item in build.classpath) {
            val f = FileUtils.resolvePath(projectDir, item)
            when {
                f.isFile && f.extension.equals("jar", ignoreCase = true) -> collected += f.canonicalFile
                f.isDirectory ->
                    f
                        .walkTopDown()
                        .filter { it.isFile && it.extension.equals("jar", ignoreCase = true) }
                        .forEach { collected += it.canonicalFile }
            }
        }

        return Triple(collected.toList(), explicitMain, false)
    }

    private fun resolveMainJar(
        jars: List<File>,
        explicitMainJar: File?,
        mainClass: String?,
    ): File? {
        if (explicitMainJar != null) return explicitMainJar
        if (jars.isEmpty()) return null
        if (jars.size == 1) return jars.first()

        // Prefer JAR declaring Main-Class in its manifest.
        jars.firstOrNull { readManifestMainClass(it) != null }?.let { return it }

        // Next, prefer JAR containing mainClass bytecode entry.
        if (!mainClass.isNullOrBlank()) {
            val classEntry = mainClass.replace('.', '/') + ".class"
            jars.firstOrNull { jarContainsEntry(it, classEntry) }?.let { return it }
        }

        return jars.first()
    }

    internal fun readManifestMainClass(jar: File): String? =
        runCatching {
            JarFile(jar).use { jf ->
                jf.manifest?.mainAttributes?.getValue("Main-Class")?.trim()?.takeIf { it.isNotEmpty() }
            }
        }.getOrNull()

    private fun jarContainsEntry(
        jar: File,
        entryName: String,
    ): Boolean =
        runCatching {
            JarFile(jar).use { jf -> jf.getEntry(entryName) != null }
        }.getOrDefault(false)

    private fun stageAppResources(
        appResourcesDir: String?,
        projectDir: File,
        targetDir: File,
    ): File {
        FileUtils.cleanDir(targetDir)
        if (appResourcesDir.isNullOrBlank()) return targetDir
        val root = FileUtils.resolvePath(projectDir, appResourcesDir)
        if (!root.isDirectory) {
            throw NucleusCliException("Configured build.appResourcesDir does not exist: ${root.absolutePath}")
        }

        val osId = OsUtils.currentOs.id
        val archId = OsUtils.currentArch.id
        val layeredSubdirs = listOf("common", osId, "$osId-$archId")
        val hasLayeredDirs = layeredSubdirs.any { root.resolve(it).isDirectory }
        if (hasLayeredDirs) {
            for (layer in layeredSubdirs) {
                val src = root.resolve(layer)
                if (src.isDirectory) FileUtils.copyTree(src, targetDir)
            }
        } else {
            FileUtils.copyTree(root, targetDir)
        }
        return targetDir
    }

    internal fun buildEffectiveJvmArgs(
        app: dev.nucleusframework.cli.config.ApplicationConfig,
        opt: EffectiveOptimizations,
    ): List<String> {
        val result = mutableListOf<String>()
        val explicitArgs = app.jvmArgs

        // HotSpot GC selection (explicit garbageCollector wins, then optimization.serialGc).
        val hasExplicitGcFlag = explicitArgs.any { it.startsWith("-XX:+Use") && it.endsWith("GC") }
        if (!hasExplicitGcFlag) {
            val gc =
                app.garbageCollector
                    ?: if (opt.serialGc) dev.nucleusframework.cli.config.GarbageCollector.Serial else null
            gc?.let { result.addAll(it.jvmArgs) }
        }

        if (opt.compactHeap) {
            if (explicitArgs.none { it.startsWith("-Xms") }) result += COMPACT_HEAP_XMS
            if (explicitArgs.none { it.startsWith("-XX:MaxRAMPercentage=") || it.startsWith("-Xmx") }) {
                result += COMPACT_HEAP_MAX_RAM
            }
        }

        if (opt.partialRedraw && explicitArgs.none { it.startsWith("-Dnucleus.tao.partialRedraw=") }) {
            result += PARTIAL_REDRAW_PROP
        }

        if (
            opt.mallocArenas &&
            OsUtils.currentOs == HostOs.Linux &&
            explicitArgs.none { it.startsWith("-Dnucleus.optimization.mallocArenaMax=") }
        ) {
            result += MALLOC_ARENA_PROP
        }

        result.addAll(explicitArgs)
        return result
    }
}
