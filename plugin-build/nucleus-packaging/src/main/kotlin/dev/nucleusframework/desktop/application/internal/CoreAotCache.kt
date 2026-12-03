@file:Suppress("TooManyFunctions")

package dev.nucleusframework.desktop.application.internal

import dev.nucleusframework.packaging.NucleusLogger
import dev.nucleusframework.internal.utils.OS
import dev.nucleusframework.internal.utils.currentOS
import dev.nucleusframework.internal.utils.executableName
import dev.nucleusframework.internal.utils.jvmToolPath
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.jar.Attributes
import java.util.jar.JarEntry
import java.util.jar.JarFile
import java.util.jar.JarOutputStream
import java.util.jar.Manifest

/** Parsed launcher `.cfg` metadata required to execute an AOT training run. */
public data class AotParsedCfg(
    val classpath: String,
    val javaOptions: List<String>,
    val mainClass: String,
)

/** A resolved or temporarily provisioned `java` binary inside the bundled runtime. */
public data class ProvisionedAotJavaLauncher(
    val javaExecutable: File,
    val createdFiles: List<File>,
    val createdBinDir: File?,
    val provisionedInRuntime: Boolean,
) {
    /** Removes any temporarily copied launcher binary/DLLs and empty bin dir. */
    public fun cleanup() {
        createdFiles.forEach { it.delete() }
        if (createdBinDir != null && createdBinDir.listFiles().isNullOrEmpty()) {
            createdBinDir.delete()
        }
    }
}

/**
 * Shared JDK 25+ Project Leyden AOT cache helpers used by both `AbstractGenerateAotCacheTask`
 * and the standalone CLI `AotCacheEngine`.
 */
public object CoreAotCache {
    public const val AOT_CACHE_FILENAME: String = "app.aot"
    public const val MIN_AOT_JDK_VERSION: Int = 25
    public const val MIN_AOT_CPU_FEATURE_CHECK_JDK_VERSION: Int = 27
    public const val DEFAULT_SAFETY_TIMEOUT_SECONDS: Long = 300L
    public const val AOT_CHILD_OPTIONS_ENV: String = "JDK_AOT_VM_OPTIONS"
    public const val JVMCI_ADD_MODULES: String = "--add-modules=jdk.internal.vm.ci"

    private const val UNLOCK_DIAGNOSTIC_VM_OPTIONS = "-XX:+UnlockDiagnosticVMOptions"
    private val JVMCI_ENABLED_FLAG = Regex("""\bbool\s+EnableJVMCI\s+=\s+true\b""")
    private val WINDOWS_ESSENTIAL_DLLS = setOf("jli.dll", "vcruntime140.dll", "msvcp140.dll", "ucrtbase.dll")

    /** Builds the Java launcher argument list for AOT training (excluding the java executable path). */
    public fun buildAotJavaArgs(
        classpath: String,
        javaOptions: List<String>,
        mainClass: String,
        aotCacheFile: File,
        tuningArgs: List<String> = emptyList(),
    ): List<String> =
        buildList {
            add("-XX:AOTCacheOutput=${aotCacheFile.absolutePath}")
            addAll(tuningArgs)
            add("-Dnucleus.aot.mode=training")
            add("-Dnucleus.tao.fatalErrorDialog=false")
            add("-cp")
            add(classpath)
            addAll(javaOptions)
            add(mainClass)
        }

    /** Flags disabling cached machine-code adapters so the cache remains portable across CPUs. */
    public fun buildAotAdapterCachingArgs(adapterCaching: Boolean): List<String> =
        if (adapterCaching) {
            emptyList()
        } else {
            listOf(UNLOCK_DIAGNOSTIC_VM_OPTIONS, "-XX:-AOTAdapterCaching")
        }

    /** Assembles training-run tuning args (portability flags first, then user args). */
    public fun buildAotTrainingTuningArgs(
        adapterCachingArgs: List<String>,
        extraArgs: List<String>,
    ): List<String> = adapterCachingArgs + extraArgs

    /** Returns ordered, de-duplicated candidate directories for AOT temp arg/log files. */
    public fun buildAotTempFileCandidateDirs(
        appDir: File,
        aotCacheFile: File,
        tmpDirPath: String? = System.getProperty("java.io.tmpdir"),
    ): List<File> =
        listOfNotNull(
            tmpDirPath?.takeIf { it.isNotBlank() }?.let(::File),
            appDir,
            aotCacheFile.parentFile,
        ).map { it.absoluteFile }.distinctBy { it.path }

    /** Creates a temp file in the first writable directory from [candidateDirs]. */
    public fun createAotTempFileWithFallback(
        prefix: String,
        suffix: String,
        candidateDirs: List<File>,
    ): File {
        var firstFailure: IOException? = null
        val attemptedDirs = mutableListOf<String>()
        for (dir in candidateDirs) {
            attemptedDirs += dir.absolutePath
            try {
                return File.createTempFile(prefix, suffix, dir).also { it.deleteOnExit() }
            } catch (e: IOException) {
                if (firstFailure == null) firstFailure = e else firstFailure.addSuppressed(e)
            }
        }
        throw IllegalStateException(
            "Failed to create temporary file '$prefix*$suffix' in candidate directories: " +
                attemptedDirs.joinToString(", "),
            firstFailure,
        )
    }

    /** Locates the single packaged app directory under [baseDir]. */
    public fun findAppDir(baseDir: File): File {
        val children =
            baseDir
                .listFiles()
                ?.filter { it.isDirectory && it.name != ".DS_Store" }
                .orEmpty()
        return when {
            children.isEmpty() -> error("Distributable app directory not found under $baseDir")
            children.size == 1 -> children.single()
            else -> error("Expected a single app directory under $baseDir, found: ${children.joinToString { it.name }}")
        }
    }

    /** Locates the `app/` JAR payload directory inside [appDir]. */
    public fun findAppJarDir(appDir: File): File =
        listOf(
            File(appDir, "Contents/app"),
            File(appDir, "app"),
            File(appDir, "lib/app"),
        ).firstOrNull { it.exists() }
            ?: error("app/ subdirectory not found in $appDir")

    /** Locates the bundled JRE home directory inside [appDir], or returns null if absent. */
    public fun findBundledRuntimeHome(appDir: File): File? =
        listOf(
            File(appDir, "Contents/runtime/Contents/Home"),
            File(appDir, "runtime"),
            File(appDir, "lib/runtime"),
        ).firstOrNull { it.exists() }

    /** Resolves or temporarily copies `bin/java` (and essential Windows DLLs) into the bundled runtime. */
    public fun provisionJavaLauncher(
        appDir: File,
        javaHome: File,
        logger: NucleusLogger,
    ): ProvisionedAotJavaLauncher {
        val toolchainJava = jvmToolPath("java", javaHome)
        val runtimeHome = findBundledRuntimeHome(appDir)
        if (runtimeHome == null) {
            logger.warn("[aotCache] Bundled runtime not found, using toolchain java")
            return ProvisionedAotJavaLauncher(toolchainJava, emptyList(), null, provisionedInRuntime = false)
        }

        val runtimeBinDir = File(runtimeHome, "bin")
        val provisionedJava = File(runtimeBinDir, executableName("java"))
        if (provisionedJava.exists()) {
            return ProvisionedAotJavaLauncher(provisionedJava, emptyList(), null, provisionedInRuntime = false)
        }

        val createdBinDir = if (!runtimeBinDir.exists()) runtimeBinDir else null
        runtimeBinDir.mkdirs()
        val createdFiles = mutableListOf<File>()
        toolchainJava.copyTo(provisionedJava, overwrite = true)
        provisionedJava.setExecutable(true)
        createdFiles += provisionedJava

        if (currentOS == OS.Windows) {
            toolchainJava.parentFile
                ?.listFiles()
                ?.filter {
                    val name = it.name.lowercase(Locale.ROOT)
                    it.extension.lowercase(Locale.ROOT) == "dll" && name in WINDOWS_ESSENTIAL_DLLS
                }
                ?.forEach { dll ->
                    val target = File(runtimeBinDir, dll.name)
                    if (!target.exists()) {
                        dll.copyTo(target, overwrite = false)
                        createdFiles += target
                    }
                }
        }

        logger.lifecycle("[aotCache] Provisioned java launcher at ${provisionedJava.absolutePath}")
        return ProvisionedAotJavaLauncher(provisionedJava, createdFiles, createdBinDir, provisionedInRuntime = true)
    }

    /** Parses classpath, JVM options, and `app.mainclass` from a jpackage `.cfg` file. */
    public fun parseCfgFile(
        cfgFile: File,
        appJarDir: File,
    ): AotParsedCfg {
        val cpEntries = mutableListOf<String>()
        val javaOptions = mutableListOf<String>()
        var mainClass = ""
        var inClasspath = false
        var inJavaOptions = false

        for (line in cfgFile.readLines()) {
            val trimmed = line.trim()
            when {
                trimmed == "[JavaOptions]" -> {
                    inJavaOptions = true
                    inClasspath = false
                }
                trimmed == "[ClassPath]" -> {
                    inClasspath = true
                    inJavaOptions = false
                }
                trimmed == "[Application]" || trimmed == "[ArgOptions]" -> {
                    inClasspath = false
                    inJavaOptions = false
                }
                trimmed.startsWith("app.mainclass=") -> mainClass = trimmed.substringAfter("app.mainclass=").trim()
                trimmed.startsWith("app.classpath=") -> cpEntries += trimmed.substringAfter("app.classpath=").trim()
                trimmed.startsWith("[") -> {
                    inClasspath = false
                    inJavaOptions = false
                }
                inClasspath && trimmed.isNotEmpty() -> cpEntries += trimmed
                inJavaOptions && trimmed.isNotEmpty() -> {
                    val opt =
                        if (trimmed.startsWith("java-options=")) {
                            trimmed.substringAfter("java-options=")
                        } else {
                            trimmed
                        }
                    if (!opt.contains("AOTCache")) {
                        javaOptions += opt.replace("\$APPDIR", appJarDir.absolutePath)
                    }
                }
            }
        }

        val classpath =
            cpEntries.joinToString(File.pathSeparator) { entry ->
                File(entry.replace("\$APPDIR", appJarDir.absolutePath)).absolutePath
            }
        return AotParsedCfg(classpath, javaOptions, mainClass)
    }

    /** Injects `-XX:AOTCache=$APPDIR/app.aot` and [runtimeTuningArgs] under `[JavaOptions]` in [cfgFile]. */
    public fun injectAotCacheIntoCfg(
        cfgFile: File,
        runtimeTuningArgs: List<String>,
        logger: NucleusLogger,
    ) {
        val content = cfgFile.readText()
        if (content.contains("AOTCache")) return
        val injectedOptions = runtimeTuningArgs + "-XX:AOTCache=\$APPDIR/$AOT_CACHE_FILENAME"
        val updatedContent =
            content.replace(
                "[JavaOptions]",
                injectedOptions.joinToString(separator = "\n", prefix = "[JavaOptions]\n") { "java-options=$it" },
            )
        cfgFile.writeText(updatedContent)
        logger.lifecycle("[aotCache] Injected AOTCache into ${cfgFile.name}")
    }

    /** Strips `Sealed: true` from `jbr-api*` JARs so AOT pre-linked platform classes do not throw SecurityException. */
    public fun unsealConflictingJars(
        appJarDir: File,
        logger: NucleusLogger,
    ) {
        val jars =
            appJarDir.listFiles().orEmpty().filter {
                it.extension == "jar" && it.name.lowercase(Locale.ROOT).startsWith("jbr-api")
            }
        for (jar in jars) {
            logger.lifecycle("[aotCache] Unsealing ${jar.name} to prevent AOT sealing violation")
            unsealJar(jar)
        }
    }

    private fun unsealJar(jar: File) {
        val tmpFile = File(jar.parentFile, "${jar.name}.tmp")
        val manifest =
            JarFile(jar).use { jf ->
                Manifest(jf.manifest).apply {
                    mainAttributes.remove(Attributes.Name.SEALED)
                    entries.values.forEach { it.remove(Attributes.Name.SEALED) }
                }
            }
        JarFile(jar).use { input ->
            JarOutputStream(tmpFile.outputStream(), manifest).use { output ->
                for (entry in input.entries()) {
                    if (entry.name == JarFile.MANIFEST_NAME) continue
                    output.putNextEntry(JarEntry(entry.name))
                    input.getInputStream(entry).use { it.copyTo(output) }
                    output.closeEntry()
                }
            }
        }
        tmpFile.renameTo(jar)
    }

    /** Checks whether JVMCI is enabled for the training JVM (e.g. GraalVM) so `jdk.internal.vm.ci` is forwarded. */
    public fun isJvmciEnabled(
        javaExe: String,
        jvmOptions: List<String>,
    ): Boolean =
        runCatching {
            val process =
                ProcessBuilder(listOf(javaExe) + jvmOptions + listOf("-XX:+PrintFlagsFinal", "-version"))
                    .redirectErrorStream(true)
                    .start()
            val output = process.inputStream.bufferedReader().use { it.readText() }
            process.waitFor()
            JVMCI_ENABLED_FLAG.containsMatchIn(output)
        }.getOrDefault(false)

    /** Finds `jspawnhelper` inside a macOS app-image runtime if present. */
    public fun findJspawnhelper(appDir: File): File? {
        if (currentOS != OS.MacOS) return null
        val jspawnhelper = File(appDir, "Contents/runtime/Contents/Home/lib/jspawnhelper")
        return jspawnhelper.takeIf { it.exists() }
    }

    /** Ad-hoc re-signs `jspawnhelper` without sandbox entitlements for AOT training, or restores [entitlementsFile]. */
    @Suppress("TooGenericExceptionCaught")
    public fun resignJspawnhelper(
        jspawnhelper: File,
        entitlementsFile: File?,
        logger: NucleusLogger,
    ) {
        val args =
            buildList {
                add("codesign")
                add("--force")
                add("--sign")
                add("-")
                if (entitlementsFile != null) {
                    add("--entitlements")
                    add(entitlementsFile.absolutePath)
                }
                add(jspawnhelper.absolutePath)
            }
        val action =
            if (entitlementsFile != null) {
                "Re-signing jspawnhelper with runtime entitlements"
            } else {
                "Temporarily re-signing jspawnhelper without sandbox for AOT training"
            }
        logger.lifecycle("[aotCache] $action")
        try {
            val process = ProcessBuilder(args).redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().readText()
            val exitCode = process.waitFor()
            if (exitCode != 0) {
                logger.warn("[aotCache] codesign failed (exit $exitCode): $output")
            }
        } catch (e: Exception) {
            logger.warn("[aotCache] codesign failed: ${e.message}")
        }
    }
}
