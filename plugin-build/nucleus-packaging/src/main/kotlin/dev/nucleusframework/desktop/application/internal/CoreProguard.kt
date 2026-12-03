package dev.nucleusframework.desktop.application.internal

import dev.nucleusframework.packaging.ProcessExecutor
import dev.nucleusframework.desktop.application.internal.files.isJarFile
import dev.nucleusframework.desktop.application.internal.files.mangledName
import dev.nucleusframework.desktop.application.internal.files.normalizedPath
import dev.nucleusframework.internal.utils.jvmToolPath
import java.io.File

/** Mapping of input JARs to ProGuard output JARs alongside non-JAR entries to copy verbatim. */
public data class ProguardJarPlan(
    val inputToOutputJars: Map<File, File>,
    val outputJars: List<File>,
)

/**
 * Shared ProGuard configuration and JDK `-libraryjars` resolver (including the JEP 493
 * `jimage extract` fallback for JDK 25+ distributions without `jmods/`) for the Gradle plugin
 * and standalone CLI.
 */
public object CoreProguard {
    /**
     * Maps every JAR in [inputFiles] (plus [mainJar] mapped to [destinationMainJar]) to a unique
     * mangled output path in [destinationDir], copying any non-JAR files directly into [destinationDir].
     */
    public fun planJarMappings(
        inputFiles: Iterable<File>,
        mainJar: File,
        destinationMainJar: File,
        destinationDir: File,
        joinOutputJars: Boolean,
        preserveMainJarCanonically: Boolean = false,
    ): ProguardJarPlan {
        val inputToOutput = LinkedHashMap<File, File>()
        if (!preserveMainJarCanonically) {
            inputToOutput[mainJar] = destinationMainJar
        }
        val mainCanonical = if (preserveMainJarCanonically) mainJar.canonicalFile else null
        for (inputFile in inputFiles) {
            if (inputFile.isJarFile) {
                val out =
                    if (mainCanonical != null && inputFile.canonicalFile == mainCanonical) {
                        destinationMainJar
                    } else {
                        destinationDir.resolve(inputFile.mangledName())
                    }
                inputToOutput.putIfAbsent(inputFile, out)
            } else if (inputFile.isFile) {
                inputFile.copyTo(destinationDir.resolve(inputFile.name), overwrite = true)
            }
        }
        val outputs =
            if (joinOutputJars) {
                listOf(destinationMainJar)
            } else {
                inputToOutput.values.toList()
            }
        return ProguardJarPlan(inputToOutputJars = inputToOutput, outputJars = outputs)
    }

    /**
     * Resolves `-libraryjars` lines covering [javaHome]'s JDK classes (`jmods/` or JEP 493
     * `lib/modules` extracted via `jimage extract`).
     */
    public fun resolveLibraryJarsConfig(
        javaHome: File,
        modulesExtractDir: File,
        exec: ProcessExecutor,
    ): List<String> {
        val jmodsDir = javaHome.resolve("jmods")
        val jmods =
            jmodsDir
                .walk()
                .filter { it.isFile && it.path.endsWith("jmod", ignoreCase = true) }
                .sortedBy { it.name }
                .toList()
        if (jmods.isNotEmpty()) {
            return jmods.map { "-libraryjars '${it.normalizedPath()}'(!**.jar;!module-info.class)" }
        }

        val runtimeImage = javaHome.resolve("lib").resolve("modules")
        check(runtimeImage.isFile) {
            "Cannot resolve the JDK classes required by ProGuard: neither '$jmodsDir' nor " +
                "'$runtimeImage' exists. Point the application's javaHome at a JDK."
        }

        val jimage = jvmToolPath("jimage", javaHome)
        val result =
            exec.exec(
                listOf(
                    jimage.absolutePath,
                    "extract",
                    "--dir",
                    modulesExtractDir.normalizedPath(),
                    runtimeImage.normalizedPath(),
                ),
                workingDir = null,
                environment = emptyMap(),
            )
        check(result.succeeded) {
            "Failed to extract '$runtimeImage' with jimage (exit ${result.exitCode}): ${result.output}"
        }

        val moduleDirs = modulesExtractDir.listFiles().orEmpty().filter { it.isDirectory }
        check(moduleDirs.isNotEmpty()) {
            "Extracting '$runtimeImage' produced no modules in '$modulesExtractDir'."
        }
        return moduleDirs.map { "-libraryjars '${it.normalizedPath()}'(!module-info.class,**.class)" }
    }

    /** Writes `jars-config.pro` with `-injars`, `-outjars`, and `-libraryjars` entries. */
    public fun writeJarsConfig(
        file: File,
        plan: ProguardJarPlan,
        destinationMainJar: File,
        joinOutputJars: Boolean,
        libraryJarsConfig: List<String>,
    ) {
        file.parentFile?.mkdirs()
        file.bufferedWriter(Charsets.UTF_8).use { writer ->
            for ((input, output) in plan.inputToOutputJars.entries) {
                writer.appendLine("-injars '${input.normalizedPath()}'")
                if (!joinOutputJars) {
                    writer.appendLine("-outjars '${output.normalizedPath()}'")
                }
            }
            if (joinOutputJars) {
                writer.appendLine("-outjars '${destinationMainJar.normalizedPath()}'")
            }
            for (libraryJar in libraryJarsConfig) {
                writer.appendLine(libraryJar)
            }
        }
    }

    /** Writes `root-config.pro` keeping [mainClass]`#main` and including [includeFiles]. */
    public fun writeRootConfig(
        file: File,
        mainClass: String,
        dontObfuscate: Boolean,
        dontOptimize: Boolean,
        includeFiles: List<File>,
    ) {
        file.parentFile?.mkdirs()
        file.bufferedWriter(Charsets.UTF_8).use { writer ->
            if (dontObfuscate) {
                writer.appendLine("-dontobfuscate")
            }
            if (dontOptimize) {
                writer.appendLine("-dontoptimize")
            }
            writer.appendLine(
                """
                -keep public class $mainClass {
                    public static void main(java.lang.String[]);
                }
                """.trimIndent(),
            )
            for (configFile in includeFiles) {
                writer.appendLine("-include '${configFile.normalizedPath()}'")
            }
        }
    }

    /** Builds the JVM command arguments to invoke `proguard.ProGuard`. */
    public fun buildJvmArgs(
        maxHeapSize: String?,
        proguardClasspath: List<File>,
        rootConfigFile: File,
        verbose: Boolean = false,
        useAtArgFile: Boolean = false,
    ): List<String> =
        buildList {
            if (!maxHeapSize.isNullOrBlank()) {
                add("-Xmx$maxHeapSize")
            }
            add("-cp")
            add(proguardClasspath.joinToString(File.pathSeparator) { it.normalizedPath() })
            add("proguard.ProGuard")
            if (verbose) {
                add("-verbose")
            }
            if (useAtArgFile) {
                add("@${rootConfigFile.absolutePath}")
            } else {
                add("-include")
                add(rootConfigFile.normalizedPath())
            }
        }
}
