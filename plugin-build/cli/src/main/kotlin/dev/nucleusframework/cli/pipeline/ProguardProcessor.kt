package dev.nucleusframework.cli.pipeline

import dev.nucleusframework.cli.config.ProguardConfig
import dev.nucleusframework.cli.core.CliLogger
import dev.nucleusframework.cli.core.CoreBridge
import dev.nucleusframework.cli.core.EmbeddedResources
import dev.nucleusframework.cli.core.LogMode
import dev.nucleusframework.cli.core.ProcessRunner
import dev.nucleusframework.cli.core.ProcessSpec
import dev.nucleusframework.cli.toolchains.ProguardProvisioner
import dev.nucleusframework.desktop.application.internal.ConsumerProguardRules
import dev.nucleusframework.desktop.application.internal.CoreProguard
import dev.nucleusframework.desktop.application.internal.files.cleanDir
import dev.nucleusframework.desktop.application.internal.files.resolvePath
import dev.nucleusframework.internal.utils.jvmToolPath
import java.io.File

/** Result of running ProGuard on the application classpath. */
data class ProguardResult(
    val outputJars: List<File>,
    val mainJar: File,
)

/** Input parameters for [ProguardProcessor.process]. */
internal data class ProguardRequest(
    val jars: List<File>,
    val mainJar: File,
    val mainClass: String,
    val config: ProguardConfig,
    val forceJoinOutputJars: Boolean,
    val javaHome: File,
    val projectDir: File,
    val workDir: File,
)

/**
 * Runs standalone ProGuard with full Nucleus plugin parity via `:core`'s [CoreProguard] and
 * [ConsumerProguardRules] (including JEP 493 `jimage` fallback on JDK 25+ without `jmods/`).
 */
internal object ProguardProcessor {
    /** Runs ProGuard on [request] and returns the shrunk/optimized output JARs. */
    fun process(
        request: ProguardRequest,
        logger: CliLogger,
        runner: ProcessRunner,
    ): ProguardResult {
        val jars = request.jars
        val mainJar = request.mainJar
        val config = request.config
        val outDir = cleanDir(request.workDir.resolve("proguard-out"))
        val pgWorkDir = cleanDir(request.workDir.resolve("proguard-work"))
        val proguardClasspath = ProguardProvisioner.resolveClasspath(config, request.projectDir, logger)

        val defaultRules =
            EmbeddedResources.extractTo(
                EmbeddedResources.DEFAULT_PROGUARD_RULES,
                pgWorkDir.resolve("default-compose-rules.pro"),
            )
        val obfuscationSafety =
            EmbeddedResources.extractTo(
                EmbeddedResources.OBFUSCATION_SAFETY_RULES,
                pgWorkDir.resolve("obfuscation-safety.pro"),
            )

        val join = config.joinOutputJars || request.forceJoinOutputJars
        val targetMainJar = outDir.resolve(mainJar.name)
        val jarPlan =
            CoreProguard.planJarMappings(
                inputFiles = jars,
                mainJar = mainJar,
                destinationMainJar = targetMainJar,
                destinationDir = outDir,
                joinOutputJars = join,
                preserveMainJarCanonically = true,
            )
        val libraryJarsConfig =
            CoreProguard.resolveLibraryJarsConfig(
                javaHome = request.javaHome,
                modulesExtractDir = pgWorkDir.resolve("jdk-modules"),
                exec = CoreBridge.asCoreExec(runner),
            )
        val jarsConfig = pgWorkDir.resolve("jars-config.pro")
        CoreProguard.writeJarsConfig(
            file = jarsConfig,
            plan = jarPlan,
            destinationMainJar = targetMainJar,
            joinOutputJars = join,
            libraryJarsConfig = libraryJarsConfig,
        )

        val includeFiles =
            buildList {
                add(jarsConfig)
                add(defaultRules)
                if (config.obfuscate) add(obfuscationSafety)
                if (config.consumerRules) {
                    val consumerDir = pgWorkDir.resolve("consumer-rules")
                    val extracted =
                        ConsumerProguardRules.extract(
                            jars = jars,
                            destinationDir = consumerDir,
                            isExcluded = { jar ->
                                ConsumerProguardRules.isExcluded(jar.name, config.consumerRulesExclusions)
                            },
                        )
                    for (skipped in extracted.skipped) {
                        logger.warn(
                            "Skipping consumer ProGuard rule '${skipped.entry}' in ${skipped.jar.name}: " +
                                skipped.reason,
                        )
                    }
                    addAll(extracted.files)
                }
                for (userRule in config.configurationFiles) {
                    add(resolvePath(request.projectDir, userRule))
                }
            }

        val rootConfig = pgWorkDir.resolve("root-config.pro")
        CoreProguard.writeRootConfig(
            file = rootConfig,
            mainClass = request.mainClass,
            dontObfuscate = !config.obfuscate,
            dontOptimize = !config.optimize,
            includeFiles = includeFiles,
        )

        val jvmArgs =
            CoreProguard.buildJvmArgs(
                maxHeapSize = config.maxHeapSize,
                proguardClasspath = proguardClasspath,
                rootConfigFile = rootConfig,
                verbose = logger.verbose,
                useAtArgFile = true,
            )

        logger.lifecycle(
            "Running ProGuard ${config.version} on ${jars.size} JARs (join=$join, obfuscate=${config.obfuscate})",
        )
        runner.run(
            ProcessSpec(
                executable = jvmToolPath("java", request.javaHome),
                args = jvmArgs,
                logMode = LogMode.OnlyWhenVerbose,
            ),
        )

        return ProguardResult(outputJars = jarPlan.outputJars, mainJar = targetMainJar)
    }
}
