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
import java.io.File
import java.util.zip.ZipFile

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
 * allowlisted & filtered by exclusions), user `.pro` files, and `joinOutputJars` support.
 */
internal object ProguardProcessor {
    private val allowedConsumerDirectives =
        setOf(
            "-keep",
            "-keepclassmembers",
            "-keepclasseswithmembers",
            "-keepnames",
            "-keepclassmembernames",
            "-keepclasseswithmembernames",
            "-if",
            "-dontwarn",
            "-dontnote",
            "-keepattributes",
            "-assumenosideeffects",
            "-assumenoexternalsideeffects",
            "-assumenoexternalreturnvalues",
        )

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
                val consumerFile = pgWorkDir.resolve("consumer-rules.pro")
                consumerFile.writeText(extractConsumerRules(jars, config.consumerRulesExclusions))
                w.appendLine("-include '${consumerFile.absolutePath}'")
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
    internal fun extractConsumerRules(
        jars: List<File>,
        exclusions: List<String>,
    ): String {
        val out = StringBuilder()
        val serviceProviders = linkedSetOf<String>()

        for (jar in jars) {
            if (exclusions.none { matchesExclusion(jar.name, it) }) {
                scanJarForConsumerRules(jar, out, serviceProviders)
            }
        }

        if (serviceProviders.isNotEmpty()) {
            out.appendLine("# META-INF/services providers")
            for (provider in serviceProviders) {
                out.appendLine("-keep class $provider { <init>(); }")
            }
        }
        return out.toString()
    }

    private fun scanJarForConsumerRules(
        jar: File,
        out: StringBuilder,
        serviceProviders: MutableSet<String>,
    ) {
        ZipFile(jar).use { zip ->
            for (entry in zip.entries()) {
                if (entry.isDirectory) continue
                val name = entry.name
                when {
                    name.startsWith("META-INF/proguard/") ||
                        name.startsWith("META-INF/com.android.tools/proguard/") -> {
                        val content = zip.getInputStream(entry).bufferedReader(Charsets.UTF_8).use { it.readText() }
                        val filtered = filterAllowlistedRules(content)
                        if (filtered.isNotBlank()) {
                            out.appendLine("# From ${jar.name}:$name")
                            out.appendLine(filtered)
                        }
                    }
                    name.startsWith("META-INF/services/") && !name.endsWith("/") -> {
                        zip
                            .getInputStream(entry)
                            .bufferedReader(Charsets.UTF_8)
                            .use { it.readLines() }
                            .map { it.substringBefore('#').trim() }
                            .filter { it.isNotEmpty() && it.matches(Regex("[A-Za-z0-9_.$]+")) }
                            .forEach { serviceProviders += it }
                    }
                }
            }
        }
    }

    private fun filterAllowlistedRules(content: String): String {
        val out = StringBuilder()
        var keepingBlock = false
        for (line in content.lines()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
            if (trimmed.startsWith("-")) {
                val directive = trimmed.substringBefore(' ').substringBefore(',')
                keepingBlock = directive in allowedConsumerDirectives
            }
            if (keepingBlock) {
                out.appendLine(line)
            }
        }
        return out.toString()
    }

    private fun matchesExclusion(
        jarName: String,
        pattern: String,
    ): Boolean {
        val regex = Regex(pattern.replace(".", "\\.").replace("*", ".*"), RegexOption.IGNORE_CASE)
        return regex.containsMatchIn(jarName)
    }
}
