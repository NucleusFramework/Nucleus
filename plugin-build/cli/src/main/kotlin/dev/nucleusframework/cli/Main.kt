package dev.nucleusframework.cli

import dev.nucleusframework.cli.commands.DoctorCommand
import dev.nucleusframework.cli.commands.InitCommand
import dev.nucleusframework.cli.config.CliOverrides
import dev.nucleusframework.cli.config.ConfigLoader
import dev.nucleusframework.cli.config.JsonSchemaGenerator
import dev.nucleusframework.cli.config.LoadedConfig
import dev.nucleusframework.cli.core.CliLogger
import dev.nucleusframework.cli.core.CoreBridge
import dev.nucleusframework.cli.core.NucleusCliException
import dev.nucleusframework.cli.core.ProcessRunner
import dev.nucleusframework.cli.core.cliFail
import dev.nucleusframework.cli.pipeline.AppIdentityResolver
import dev.nucleusframework.cli.pipeline.PipelineOrchestrator
import dev.nucleusframework.desktop.application.dsl.PublishMode
import dev.nucleusframework.desktop.application.dsl.TargetFormat
import dev.nucleusframework.desktop.application.internal.files.resolvePath
import dev.nucleusframework.packaging.FlathubRepositoryRequest
import dev.nucleusframework.packaging.MergeUpdateYmlRequest
import dev.nucleusframework.packaging.NotarizeRequest
import dev.nucleusframework.packaging.NucleusPackaging
import dev.nucleusframework.packaging.PackagingConfig
import dev.nucleusframework.packaging.PackagingServices
import dev.nucleusframework.packaging.ServeUpdateFeedRequest
import dev.nucleusframework.packaging.SuggestModulesRequest
import java.io.File
import java.util.Locale
import kotlin.system.exitProcess

/** Parsed CLI invocation produced by [CliArgParser]. */
internal data class ParsedCli(
    val positionals: List<String>,
    val options: Map<String, List<String>>,
    val flags: Set<String>,
    val passthroughArgs: List<String>,
) {
    fun opt(vararg names: String): String? = names.firstNotNullOfOrNull { options[it]?.lastOrNull() }

    fun optList(vararg names: String): List<String> = names.flatMap { options[it].orEmpty() }

    fun hasFlag(vararg names: String): Boolean = names.any { it in flags }
}

/** Zero-dependency CLI argument parser supporting `--key value`, `--key=value`, `-c value`, and `--`. */
internal object CliArgParser {
    private val valueOptions =
        setOf(
            "-c",
            "--config",
            "--version",
            "--format",
            "--main-class",
            "--main-jar",
            "--classpath-dir",
            "--jars-dir",
            "--classpath-file",
            "--uber-jar",
            "--app-resources",
            "--java-home",
            "--output-dir",
            "--out",
            "--package-name",
            "--publish",
            "--file",
            "--dir",
            "--port",
            "--throttle",
            "--latency",
            "--timeout",
            "--local-archive",
            "--metadata-dir",
        )

    /** Parses raw command-line [args] into a [ParsedCli]. */
    fun parse(args: Array<String>): ParsedCli {
        val positionals = mutableListOf<String>()
        val options = linkedMapOf<String, MutableList<String>>()
        val flags = linkedSetOf<String>()
        val passthrough = mutableListOf<String>()

        var i = 0
        var done = false
        while (i < args.size && !done) {
            val token = args[i]
            when {
                token == "--" -> {
                    for (j in (i + 1) until args.size) passthrough += args[j]
                    done = true
                }
                token.startsWith("--") && '=' in token -> {
                    options.getOrPut(token.substringBefore('=')) { mutableListOf() }.add(token.substringAfter('='))
                    i++
                }
                token in valueOptions -> {
                    if (i + 1 >= args.size) {
                        throw NucleusCliException("Option '$token' requires a value")
                    }
                    options.getOrPut(token) { mutableListOf() }.add(args[i + 1])
                    i += 2
                }
                token.startsWith("-") -> {
                    flags += token
                    i++
                }
                else -> {
                    positionals += token
                    i++
                }
            }
        }
        return ParsedCli(positionals, options, flags, passthrough)
    }
}

/** Main entrypoint for the Nucleus standalone packaging CLI (`nucleus`). */
fun main(args: Array<String>) {
    if (System.getProperty("java.awt.headless") == null) {
        System.setProperty("java.awt.headless", "true")
    }
    val exitCode = NucleusCliApp.execute(args)
    if (exitCode != 0) exitProcess(exitCode)
}

/** Testable command dispatcher backing [main]. */
internal object NucleusCliApp {
    /** Executes the CLI with [args] and returns a POSIX exit code. */
    @Suppress("TooGenericExceptionCaught")
    fun execute(
        args: Array<String>,
        workingDir: File = File(System.getProperty("user.dir")),
    ): Int {
        val parsed =
            try {
                CliArgParser.parse(args)
            } catch (e: NucleusCliException) {
                System.err.println("Error: ${e.message}")
                return e.exitCode
            }

        val verbose = parsed.hasFlag("--verbose", "-v")
        val quiet = parsed.hasFlag("--quiet", "-q")
        val logger = CliLogger(verbose = verbose, quiet = quiet)
        val logsDir = resolvePath(workingDir, parsed.opt("--output-dir") ?: "build/nucleus").resolve("logs")
        val runner = ProcessRunner(logger, logsDir)

        return try {
            dispatch(parsed, workingDir, logger, runner)
            0
        } catch (e: NucleusCliException) {
            logger.error(e.message ?: "Nucleus CLI failed")
            if (verbose) logger.debug(e.stackTraceToString())
            e.exitCode
        } catch (e: Exception) {
            logger.error("Unexpected error: ${e.message ?: e::class.simpleName}")
            if (verbose) logger.debug(e.stackTraceToString())
            1
        }
    }

    private fun dispatch(
        parsed: ParsedCli,
        workingDir: File,
        logger: CliLogger,
        runner: ProcessRunner,
    ) {
        if (parsed.hasFlag("-h", "--help") || parsed.positionals.isEmpty()) {
            println(HELP_TEXT)
            return
        }
        val cmd = parsed.positionals[0]
        val sub = parsed.positionals.getOrNull(1)
        val orchestrator = PipelineOrchestrator(logger, runner)

        when (cmd) {
            "help" -> println(HELP_TEXT)
            "version", "--version" -> println("nucleus-cli ${CliBuildConfig.VERSION}")
            "schema" -> handleSchema(parsed, workingDir, logger)
            "init" -> InitCommand.run(workingDir, parsed.opt("--format") ?: "toml", parsed.hasFlag("--force"), logger)
            "doctor" -> DoctorCommand.run(parsed.opt("--java-home"), logger, runner)
            "notarize" -> handleNotarize(parsed, workingDir, logger, runner)
            "update-yml" -> handleUpdateYml(sub, parsed, workingDir, logger)
            "flathub" -> handleFlathub(sub, parsed, workingDir, logger)
            "graalvm" -> handleGraalvm(sub, parsed, workingDir, orchestrator)
            else -> dispatchPipelineCommand(cmd, parsed, workingDir, orchestrator, logger, runner)
        }
    }

    private fun dispatchPipelineCommand(
        cmd: String,
        parsed: ParsedCli,
        workingDir: File,
        orchestrator: PipelineOrchestrator,
        logger: CliLogger,
        runner: ProcessRunner,
    ) {
        val loaded = loadConfig(parsed, workingDir)
        val release = parsed.hasFlag("--release")
        val sandboxed = parsed.hasFlag("--sandboxed")
        when (cmd) {
            "check-runtime" -> orchestrator.resolveJdk(loaded)
            "suggest-modules" -> {
                val (javaHome, jdkInfo) = orchestrator.resolveJdk(loaded)
                val prepared = orchestrator.prepareJars(loaded, release = false, sandboxed = false)
                NucleusPackaging.suggestRuntimeModules(
                    request =
                        SuggestModulesRequest(
                            javaHome = javaHome,
                            jdkFeatureVersion = jdkInfo.featureVersion,
                            jars = prepared.jars,
                        ),
                    services = CoreBridge.asPackagingServices(logger, runner),
                )
            }
            "app-properties" -> orchestrator.generateAppProperties(loaded)
            "prepare-jars" -> orchestrator.prepareJars(loaded, release = release, sandboxed = sandboxed)
            "uber-jar" -> orchestrator.createUberJar(loaded, release = release, sandboxed = sandboxed)
            "runtime-image" -> orchestrator.createRuntimeImage(loaded)
            "app-image" -> orchestrator.createAppImage(loaded, release = release, sandboxed = sandboxed)
            "aot-cache" -> orchestrator.generateAotCache(loaded, release)
            "package" -> orchestrator.packageDistributions(loaded, release, parsePublishMode(parsed.opt("--publish")))
            "run-distributable" -> orchestrator.runDistributable(loaded, release, parsed.passthroughArgs)
            else -> throw NucleusCliException("Unknown command '$cmd'. Run 'nucleus help' to see available commands.")
        }
    }

    private fun handleSchema(
        parsed: ParsedCli,
        workingDir: File,
        logger: CliLogger,
    ) {
        val schema = JsonSchemaGenerator.generate()
        val out = parsed.opt("--out", "--output-dir")
        if (out != null) {
            val file = resolvePath(workingDir, out)
            file.parentFile?.mkdirs()
            file.writeText(schema)
            logger.lifecycle("Wrote JSON Schema to ${file.absolutePath}")
        } else {
            println(schema)
        }
    }

    private fun handleNotarize(
        parsed: ParsedCli,
        workingDir: File,
        logger: CliLogger,
        runner: ProcessRunner,
    ) {
        val loaded = loadConfig(parsed, workingDir)
        val explicitFile = parsed.opt("--file")?.let { resolvePath(workingDir, it) }
        val targetFile =
            explicitFile ?: run {
                val outRoot = resolvePath(loaded.projectDir, loaded.config.build.outputDir)
                val pkgRoot = outRoot.resolve("packages")
                pkgRoot
                    .walkTopDown()
                    .filter { it.isFile && it.extension.lowercase(Locale.ROOT) in setOf("dmg", "pkg", "zip") }
                    .maxByOrNull { it.lastModified() }
                    ?: throw NucleusCliException(
                        "No DMG, PKG, or ZIP artifact found in ${pkgRoot.absolutePath} (or pass --file <path>)",
                    )
            }
        NucleusPackaging.notarize(
            config = loaded.config.application,
            request =
                NotarizeRequest(
                    packageFile = targetFile,
                    projectDir = loaded.projectDir,
                ),
            services = CoreBridge.asPackagingServices(logger, runner),
        )
    }

    private fun handleUpdateYml(
        sub: String?,
        parsed: ParsedCli,
        workingDir: File,
        logger: CliLogger,
    ) {
        val dirs = resolveUpdateDirs(parsed, workingDir)
        when (sub) {
            "merge" -> {
                val outDir =
                    parsed.opt("--out", "--output-dir")?.let { resolvePath(workingDir, it) }
                        ?: workingDir.resolve("build/nucleus/packages/merged-update-yml")
                val uploadS3 = parsed.hasFlag("--upload-s3")
                val config =
                    if (uploadS3) loadConfig(parsed, workingDir).config.application else PackagingConfig()
                NucleusPackaging.mergeUpdateYml(
                    config = config,
                    request =
                        MergeUpdateYmlRequest(
                            inputDirs = dirs,
                            outputDir = outDir,
                            uploadToS3 = uploadS3,
                            failWhenEmpty = true,
                        ),
                    services = PackagingServices(logger = logger),
                )
            }
            "serve" -> serveUpdateFeed(dirs, parsed, logger)
            else -> throw NucleusCliException("Usage: nucleus update-yml <merge|serve> [options]")
        }
    }

    private fun resolveUpdateDirs(
        parsed: ParsedCli,
        workingDir: File,
    ): List<File> {
        val explicit = parsed.optList("--dir").map { resolvePath(workingDir, it) }
        if (explicit.isNotEmpty()) return explicit
        val loaded = runCatching { loadConfig(parsed, workingDir) }.getOrNull()
        val pkgDir =
            if (loaded != null) {
                resolvePath(loaded.projectDir, loaded.config.build.outputDir).resolve("packages")
            } else {
                workingDir.resolve("build/nucleus/packages")
            }
        val subDirs = pkgDir.listFiles { f -> f.isDirectory && f.name != "merged-update-yml" }?.toList().orEmpty()
        return if (subDirs.isNotEmpty()) subDirs else listOf(pkgDir)
    }

    private fun handleFlathub(
        sub: String?,
        parsed: ParsedCli,
        workingDir: File,
        logger: CliLogger,
    ) {
        if (sub != "generate") {
            throw NucleusCliException("Usage: nucleus flathub generate [--local-archive <tar.gz>] [--out <dir>]")
        }
        val loaded = loadConfig(parsed, workingDir)
        val dist = loaded.config.application.nativeDistributions
        val outDir =
            parsed.opt("--out", "--output-dir")?.let { resolvePath(workingDir, it) }
                ?: dist.linux.flathub.outputDir?.let { resolvePath(loaded.projectDir, it) }
                ?: resolvePath(loaded.projectDir, loaded.config.build.outputDir).resolve("flathub")
        val localArchive = parsed.opt("--local-archive")?.let { resolvePath(workingDir, it) }
        val execName = AppIdentityResolver.resolveLinuxExecutableName(dist)
        NucleusPackaging.generateFlathubRepository(
            config = loaded.config.application,
            request =
                FlathubRepositoryRequest(
                    outputDir = outDir,
                    fallbackExecutableName = execName,
                    localArchive = localArchive,
                ),
            services = PackagingServices(logger = logger),
        )
    }

    private fun handleGraalvm(
        sub: String?,
        parsed: ParsedCli,
        workingDir: File,
        orchestrator: PipelineOrchestrator,
    ) {
        val loaded = loadConfig(parsed, workingDir)
        when (sub) {
            "analyze-metadata" -> orchestrator.graalvmAnalyzeMetadata(loaded)
            "build" -> orchestrator.graalvmBuild(loaded, quickBuild = parsed.hasFlag("--quick"))
            "package" -> orchestrator.graalvmPackage(loaded, parsePublishMode(parsed.opt("--publish")))
            "run" -> orchestrator.graalvmRun(loaded, parsed.passthroughArgs)
            "run-agent" -> orchestrator.graalvmRunAgent(loaded, parsed.opt("--metadata-dir"), parsed.passthroughArgs)
            "pgo" -> orchestrator.graalvmPgo(loaded, parsed.passthroughArgs)
            else ->
                throw NucleusCliException(
                    "Usage: nucleus graalvm <analyze-metadata|build|package|run|run-agent|pgo> [options]",
                )
        }
    }

    private fun loadConfig(
        parsed: ParsedCli,
        workingDir: File,
    ): LoadedConfig {
        val formatsRaw =
            parsed
                .optList("--format")
                .flatMap { it.split(',') }
                .map(String::trim)
                .filter(String::isNotEmpty)
        val formats = if (formatsRaw.isNotEmpty()) formatsRaw.map(TargetFormat::parse) else null
        val overrides =
            CliOverrides(
                mainClass = parsed.opt("--main-class"),
                mainJar = parsed.opt("--main-jar"),
                classpathDir = parsed.opt("--classpath-dir", "--jars-dir"),
                classpathFile = parsed.opt("--classpath-file"),
                uberJar = parsed.opt("--uber-jar"),
                appResourcesDir = parsed.opt("--app-resources"),
                outputDir = parsed.opt("--output-dir"),
                javaHome = parsed.opt("--java-home"),
                version = parsed.opt("--version"),
                packageName = parsed.opt("--package-name"),
                targetFormats = formats,
                release = parsed.hasFlag("--release"),
                publishMode = parsePublishMode(parsed.opt("--publish")),
                skipBuild = parsed.hasFlag("--skip-build"),
                graalvmHeadless = if (parsed.hasFlag("--headless")) true else null,
            )
        return ConfigLoader.load(parsed.opt("-c", "--config"), workingDir, overrides)
    }

    private fun parsePublishMode(raw: String?): PublishMode? {
        if (raw.isNullOrBlank()) return null
        val valid = PublishMode.entries.joinToString { it.id }
        return PublishMode.entries.firstOrNull {
            it.id.equals(raw, ignoreCase = true) || it.name.equals(raw, ignoreCase = true)
        } ?: throw NucleusCliException("Unknown publish mode '$raw'. Valid: $valid")
    }

    private val HELP_TEXT =
        """
        Nucleus Packaging CLI (v${CliBuildConfig.VERSION}) — Gradle-free desktop packaging for any JVM/Kotlin build system

        USAGE:
          nucleus <command> [options] [-- <app-args...>]

        COMMANDS:
          init [--format toml|yaml|json] [--force]   Auto-detect Maven/Amper/Bazel/Mill/sbt & scaffold config
          doctor                                     Check JDK, Node.js, GraalVM, and host packaging tools
          schema [--out <file>]                      Print or write JSON Schema Draft 2020-12 for nucleus config
          check-runtime                              Validate JDK runtime (version, jlink, jpackage)
          suggest-modules                            Analyze JARs with jdeps and suggest JPMS modules
          app-properties                             Generate nucleus/nucleus-app.properties & metadata JAR
          prepare-jars [--release] [--sandboxed]     Run transforms, native cleanup, sandbox rewrite, ProGuard
          uber-jar [--release]                       Flatten prepared JARs into a single uber JAR
          runtime-image                              Build minimized custom JRE via jlink
          app-image [--release] [--sandboxed]        Build jpackage app-image (+ AOT cache when enabled)
          aot-cache [--release]                      Generate JDK 25+ Project Leyden app.aot cache
          package [--format f1,f2] [--release]       Build native installers via electron-builder
          notarize [--file <dmg|pkg|zip>]            Notarize & staple macOS package via xcrun notarytool
          run-distributable [--release] [-- args]    Build and launch the packaged app-image binary
          update-yml merge [--dir d] [--upload-s3]   Merge per-format latest-*.yml update manifests
          update-yml serve [--port 8421] [--timeout] Serve local loopback HTTP update feed (supports Range)
          flathub generate [--local-archive <tgz>]   Generate Flathub <appId>.yml & flathub.json repository
          graalvm analyze-metadata                   Run L1+L2+L3+ASM static GraalVM metadata analysis
          graalvm build [--quick]                    Compile GraalVM native-image & stage distributable
          graalvm package [--format f1,f2]           Compile GraalVM native-image & package installers
          graalvm run [-- args]                      Fast -Ob GraalVM compile and run
          graalvm run-agent [--metadata-dir d]       Run app under GraalVM tracing agent
          graalvm pgo [-- args]                      Oracle GraalVM PGO instrument -> run -> optimize
          version | help                             Show version or this help message

        GLOBAL OPTIONS:
          -c, --config <path|->         Config file (nucleus.toml|yaml|json, or '-' for JSON stdin)
          --version <ver>               Override packageVersion
          --format <f1,f2,...>          Override targetFormats (deb,rpm,AppImage,flatpak,snap,dmg,pkg,nsis,msi,appx,tar.gz,zip,7z)
          --main-class <fqn>            Override application.mainClass
          --jars-dir, --classpath-dir   Override build.classpathDir
          --classpath-file <path>       Override build.classpathFile
          --uber-jar <path>             Override build.uberJar
          --java-home <path>            Override application.javaHome
          --output-dir <path>           Override build.outputDir
          --publish <mode>              Override publishMode (never|onTag|onTagOrDraft|always)
          --skip-build                  Skip build.command pre-packaging hook
          -v, --verbose / -q, --quiet   Adjust log verbosity
        """.trimIndent()
}

private fun serveUpdateFeed(
    dirs: List<File>,
    parsed: ParsedCli,
    logger: CliLogger,
) {
    try {
        NucleusPackaging.serveUpdateFeed(
            request =
                ServeUpdateFeedRequest(
                    inputDirs = dirs,
                    port = parsed.opt("--port")?.toIntOrNull() ?: 8421,
                    throttleBytesPerSecond = parsed.opt("--throttle")?.toLongOrNull(),
                    latencyMillis = parsed.opt("--latency")?.toLongOrNull(),
                    timeoutSeconds = parsed.opt("--timeout")?.toLongOrNull(),
                ),
            services = PackagingServices(logger = logger),
        )
    } catch (e: IllegalStateException) {
        cliFail(e.message ?: "Failed to serve update feed")
    }
}
