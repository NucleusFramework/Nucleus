package dev.nucleusframework.cli.pipeline

import dev.nucleusframework.cli.config.ProguardConfig
import dev.nucleusframework.cli.core.CliLogger
import dev.nucleusframework.cli.core.EmbeddedResources
import dev.nucleusframework.cli.core.FileUtils
import dev.nucleusframework.cli.core.LogMode
import dev.nucleusframework.cli.core.OsUtils
import dev.nucleusframework.cli.core.ProcessRunner
import dev.nucleusframework.cli.core.ProcessSpec
import dev.nucleusframework.cli.toolchains.ProguardProvisioner
import dev.nucleusframework.desktop.application.internal.ConsumerProguardRules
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
 * Runs standalone ProGuard with full Nucleus plugin parity: default Compose rules, obfuscation
 * safety rules, optional library consumer rules (`META-INF/proguard/` + `META-INF/services/`
 * validated by `:core`'s [ConsumerProguardRules]), user `.pro` files, and `joinOutputJars` support.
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
        val outDir = FileUtils.cleanDir(request.workDir.resolve("proguard-out"))
        val pgWorkDir = FileUtils.cleanDir(request.workDir.resolve("proguard-work"))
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
        val rootConfig = pgWorkDir.resolve("root-config.pro")
        val outputJars = mutableListOf<File>()
        val targetMainJar = outDir.resolve(mainJar.name)

        rootConfig.bufferedWriter(Charsets.UTF_8).use { w ->
            if (join) {
                for (jar in jars) w.appendLine("-injars '${jar.absolutePath}'")
                w.appendLine("-outjars '${targetMainJar.absolutePath}'")
                outputJars += targetMainJar
            } else {
                for (jar in jars) {
                    val outJar =
                        if (jar.canonicalFile == mainJar.canonicalFile) {
                            targetMainJar
                        } else {
                            outDir.resolve(FileUtils.mangledJarName(jar))
                        }
                    w.appendLine("-injars '${jar.absolutePath}'")
                    w.appendLine("-outjars '${outJar.absolutePath}'")
                    outputJars += outJar
                }
            }

            val jmods = request.javaHome.resolve("jmods")
            if (jmods.isDirectory) {
                jmods
                    .listFiles { f -> f.isFile && f.extension == "jmod" }
                    ?.sortedBy { it.name }
                    ?.forEach { jmod ->
                        w.appendLine("-libraryjars '${jmod.absolutePath}'(!**.jar;!module-info.class)")
                    }
            } else {
                w.appendLine("-libraryjars '${request.javaHome.absolutePath}'")
            }

            w.appendLine("-keep public class ${request.mainClass} { public static void main(java.lang.String[]); }")
            w.appendLine("-include '${defaultRules.absolutePath}'")
            if (config.obfuscate) {
                w.appendLine("-include '${obfuscationSafety.absolutePath}'")
            } else {
                w.appendLine("-dontobfuscate")
            }
            if (!config.optimize) w.appendLine("-dontoptimize")

            if (config.consumerRules) {
                val consumerDir = pgWorkDir.resolve("consumer-rules")
                val extracted = extractConsumerRuleFiles(jars, consumerDir, config.consumerRulesExclusions)
                for (skipped in extracted.skipped) {
                    logger.warn(
                        "Skipping consumer ProGuard rule '${skipped.entry}' in ${skipped.jar.name}: ${skipped.reason}",
                    )
                }
                for (ruleFile in extracted.files) {
                    w.appendLine("-include '${ruleFile.absolutePath}'")
                }
            }

            for (userRule in config.configurationFiles) {
                val f = FileUtils.resolvePath(request.projectDir, userRule)
                w.appendLine("-include '${f.absolutePath}'")
            }
        }

        val jvmArgs = mutableListOf<String>()
        config.maxHeapSize?.takeIf { it.isNotBlank() }?.let { jvmArgs += "-Xmx$it" }
        jvmArgs += listOf("-cp", proguardClasspath.joinToString(File.pathSeparator) { it.absolutePath })
        jvmArgs += "proguard.ProGuard"
        jvmArgs += listOf("@${rootConfig.absolutePath}")

        logger.lifecycle(
            "Running ProGuard ${config.version} on ${jars.size} JARs (join=$join, obfuscate=${config.obfuscate})",
        )
        runner.run(
            ProcessSpec(
                executable = OsUtils.jvmTool(request.javaHome, "java"),
                args = jvmArgs,
                logMode = LogMode.OnlyWhenVerbose,
            ),
        )

        return ProguardResult(outputJars = outputJars, mainJar = targetMainJar)
    }

    /** Extracts allowlisted `META-INF/proguard/` rules and `META-INF/services/` keep rules from [jars]. */
    internal fun extractConsumerRuleFiles(
        jars: List<File>,
        destinationDir: File,
        exclusions: List<String>,
    ): ConsumerProguardRules.Result =
        ConsumerProguardRules.extract(
            jars = jars,
            destinationDir = destinationDir,
            isExcluded = { jar -> ConsumerProguardRules.isExcluded(jar.name, exclusions) },
        )
}
