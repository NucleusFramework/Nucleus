/*
 * Copyright 2020-2022 JetBrains s.r.o. and respective authors and developers.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

package dev.nucleusframework.desktop.application.tasks

import dev.nucleusframework.desktop.application.dsl.WindowsSigningSettings
import dev.nucleusframework.desktop.application.internal.AotJarTimestamps
import dev.nucleusframework.desktop.application.internal.JvmRuntimeProperties
import dev.nucleusframework.desktop.application.internal.WindowsAppImageSigner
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
import java.io.IOException

internal const val AOT_CACHE_FILENAME = "app.aot"
private const val MIN_AOT_JDK_VERSION = 25
private const val MIN_AOT_CPU_FEATURE_CHECK_JDK_VERSION = 27
private const val DEFAULT_SAFETY_TIMEOUT_SECONDS = 300L
private const val UNLOCK_DIAGNOSTIC_VM_OPTIONS = "-XX:+UnlockDiagnosticVMOptions"
private const val BYTES_PER_KIB = 1024
private const val MILLIS_PER_SECOND = 1000L
private const val XVFB_STARTUP_DELAY_MS = 1000L
private const val TRAINING_POLL_INTERVAL_MS = 500L
private const val TRAINING_OUTPUT_TAIL_CHARS = 3000
private const val CRASH_LOG_HEAD_CHARS = 2000

/** Extra options the JDK hands to the cache assembly JVM it forks in the single-step workflow. */
private const val AOT_CHILD_OPTIONS_ENV = "JDK_AOT_VM_OPTIONS"
private const val JVMCI_ADD_MODULES = "--add-modules=jdk.internal.vm.ci"
private val JVMCI_ENABLED_FLAG = Regex("""\bbool\s+EnableJVMCI\s+=\s+true\b""")

/**
 * Builds the Java launcher argument list for AOT training (excluding the java executable path).
 */
internal fun buildAotJavaArgs(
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
        // Training is unattended: a crash must exit with the SEVERE log, not
        // block in the Tao fatal-error dialog (#622) until the safety timeout
        // kills the run.
        add("-Dnucleus.tao.fatalErrorDialog=false")
        add("-cp")
        add(classpath)
        addAll(javaOptions)
        add(mainClass)
    }

/**
 * Flags disabling the cached machine-code (adapter) region of the AOT cache.
 *
 * The region is generated for the CPU features of the training machine, so a cache built in CI
 * and shipped to end users crashes with `EXCEPTION_ILLEGAL_INSTRUCTION` / `SIGILL` inside
 * `~AdapterBlob` on any narrower CPU (issue #400). Class metadata — the bulk of the startup win —
 * is unaffected and stays fully portable.
 *
 * Must be passed to both the training run and the shipped launcher so the JVM never tries to
 * consume an adapter region.
 */
internal fun buildAotAdapterCachingArgs(adapterCaching: Boolean): List<String> =
    if (adapterCaching) {
        emptyList()
    } else {
        listOf(UNLOCK_DIAGNOSTIC_VM_OPTIONS, "-XX:-AOTAdapterCaching")
    }

/**
 * Assembles the training-run tuning args: the portability flags first, then the user escape hatch.
 *
 * A diagnostic flag added through `extraTrainingJvmArgs` needs its own
 * `-XX:+UnlockDiagnosticVMOptions` when the portability flags did not already emit one, since the
 * JVM rejects a diagnostic flag whose unlock option does not precede it.
 */
internal fun buildAotTrainingTuningArgs(
    adapterCachingArgs: List<String>,
    extraArgs: List<String>,
): List<String> = adapterCachingArgs + extraArgs

/**
 * Writes Java launcher arguments as a UTF-8 argument file (`@argfile`), one argument per line.
 */
internal fun writeJavaArgFile(
    file: File,
    args: List<String>,
) {
    val content =
        args
            .joinToString(separator = System.lineSeparator()) { arg -> escapeArgForArgFile(arg) } +
            System.lineSeparator()
    file.writeText(content, Charsets.UTF_8)
}

/**
 * Escapes a single Java launcher argument for `@argfile`.
 *
 * The argument is quoted when it contains whitespace, quotes, backslashes, or is empty.
 * Newline characters are rejected because each argfile line encodes one argument.
 */
internal fun escapeArgForArgFile(arg: String): String {
    require('\n' !in arg && '\r' !in arg) {
        "Java @argfile argument must not contain newline characters"
    }
    val requiresQuotes = arg.isEmpty() || arg.any { it.isWhitespace() || it == '"' || it == '\\' }
    if (!requiresQuotes) return arg
    val escaped =
        arg
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
    return "\"$escaped\""
}

/** How the training run ended, kept to explain a missing cache. */
internal data class AotTrainingOutcome(
    val exitCode: Int,
    val timedOut: Boolean,
    val outputTail: String,
)

/**
 * Explains why no AOT cache was written. The usual cause is an application that never exits during
 * training (#1089): the safety timeout then kills it, and a killed JVM dumps nothing. The training
 * output is included so a crash can be read without `--info`.
 */
internal fun buildMissingAotCacheMessage(
    aotCacheFile: File,
    outcome: AotTrainingOutcome,
    safetyTimeoutSeconds: Long,
): String =
    buildString {
        append("AOT cache file was not created at ${aotCacheFile.absolutePath}.")
        if (outcome.timedOut) {
            append(
                "\nThe application was still running after the ${safetyTimeoutSeconds}s safety timeout and was " +
                    "killed: a killed JVM writes no cache. The training run must exit on its own: call " +
                    "aotTraining() in the nucleusApplication { } block or, without nucleusApplication, " +
                    "exit when AotRuntime.isTraining() is true. " +
                    "See https://nucleusframework.dev/en/docs/performance/aot-cache/#write-a-training-run",
            )
        } else {
            append("\nThe training run exited with code ${outcome.exitCode} without writing it.")
        }
        if (outcome.outputTail.isNotBlank()) {
            append("\nLast training output:\n")
            append(outcome.outputTail.trimEnd())
        }
    }

/**
 * Builds candidate directories for AOT argument/log temp files.
 *
 * Preference order:
 * 1. `java.io.tmpdir`
 * 2. app directory
 * 3. AOT cache output directory
 */
internal fun buildAotTempFileCandidateDirs(
    appDir: File,
    aotCacheFile: File,
    tmpDirPath: String? = System.getProperty("java.io.tmpdir"),
): List<File> =
    listOfNotNull(
        tmpDirPath?.takeIf { it.isNotBlank() }?.let(::File),
        appDir,
        aotCacheFile.parentFile,
    ).map { it.absoluteFile }.distinctBy { it.path }

/**
 * Creates a temp file under candidate directories in order.
 *
 * This avoids hard dependency on `java.io.tmpdir` writability.
 */
internal fun createAotTempFileWithFallback(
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
            if (firstFailure == null) {
                firstFailure = e
            } else {
                firstFailure.addSuppressed(e)
            }
        }
    }

    throw GradleException(
        "Failed to create temporary file '$prefix*$suffix' in candidate directories: " +
            attemptedDirs.joinToString(", "),
        firstFailure,
    )
}

/**
 * Generates a JDK 25+ AOT cache for a Compose Desktop distributable.
 *
 * This task:
 * 1. Locates the distributable app directory (platform-specific layout)
 * 2. Provisions a java launcher in the bundled runtime (if missing)
 * 3. Parses the `.cfg` file for classpath, JVM options, and main class
 * 4. Runs the app with `-XX:AOTCacheOutput` (single-step AOT, JDK 25+)
 * 5. Injects `-XX:AOTCache=$APPDIR/app.aot` into the `.cfg` file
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
            set(DEFAULT_SAFETY_TIMEOUT_SECONDS)
        }

    /**
     * Whether the cache may contain CPU-specific adapter code. `false` (the default) keeps the
     * cache portable across CPUs. See [buildAotAdapterCachingArgs].
     */
    @get:Input
    val adapterCaching: Property<Boolean> =
        objects.notNullProperty<Boolean>().apply {
            set(false)
        }

    /**
     * Windows signing settings, read to sign the DLLs inside JARs before training: see
     * [signJarLibrariesBeforeTraining].
     */
    @get:Internal
    internal var windowsSigning: WindowsSigningSettings? = null

    /** Description stamped on those signatures, the product name electron-builder uses. */
    @get:Internal
    internal val windowsSigningDescription: Property<String> = objects.nullableProperty()

    /**
     * Whether DLLs inside JARs are signed before training: on Windows, with `signing.enabled` and
     * `signNativeLibraries`, and never for a dev run (`runDistributable` only), which ships nothing
     * and must not need signtool, the CI certificate or a timestamp server. An input, so turning
     * signing on, or packaging after a dev run, trains again on the signed JARs: a cache trained on
     * unsigned ones would be invalidated when the package task signs them.
     */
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
        val appDir = findAppDir(baseDir)

        logger.lifecycle("[aotCache] Processing ${appDir.name}")

        val appJarDir = findAppJarDir(appDir)
        val (javaExe, _) = provisionJavaLauncher(appDir)

        val cfgFile =
            appJarDir.listFiles()?.firstOrNull { it.extension == "cfg" }
                ?: throw GradleException("No .cfg file found in $appJarDir")
        val (classpath, javaOptions, mainClass) = parseCfgFile(cfgFile, appJarDir)

        signJarLibrariesBeforeTraining(appDir)

        val runtimeTuningArgs = buildAotAdapterCachingArgs(adapterCaching.get())
        val aotCacheFile = File(appJarDir, AOT_CACHE_FILENAME)
        val spec =
            TrainingSpec(
                classpath = classpath,
                javaOptions = javaOptions,
                mainClass = mainClass,
                tuningArgs =
                    buildAotTrainingTuningArgs(
                        adapterCachingArgs = runtimeTuningArgs,
                        extraArgs = extraTrainingJvmArgs.get(),
                    ),
            )

        generateAotCache(javaExe, appDir, appJarDir, aotCacheFile, spec)

        injectAotCacheIntoCfg(cfgFile, runtimeTuningArgs)

        val cacheSizeKib = aotCacheFile.length() / BYTES_PER_KIB
        logger.lifecycle("[aotCache] Complete: ${aotCacheFile.absolutePath} (${cacheSizeKib}KB)")
    }

    /**
     * Signs the DLLs packed inside the image's JARs before the cache is trained. The cache records
     * each classpath JAR's size and modification time and is refused at startup when either changes,
     * so the package task, which signs the image afterwards, must find nothing left to rewrite in them.
     */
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
        if (props.majorVersion < MIN_AOT_JDK_VERSION) {
            throw GradleException(
                "AOT cache generation requires JDK $MIN_AOT_JDK_VERSION or newer, " +
                    "but the configured JDK has major version ${props.majorVersion}. " +
                    "Set enableAotCache = false or configure a JDK $MIN_AOT_JDK_VERSION+ runtime.",
            )
        }
        warnIfCachedCodeIsUnvalidated(props.majorVersion)
    }

    /**
     * Cached machine code is only guarded by a CPU-feature check from
     * [MIN_AOT_CPU_FEATURE_CHECK_JDK_VERSION] onwards (`AOTCodeCache::verify_cpu_features`).
     *
     * On JDK 25 the AOT code cache header records the GC, compressed-oops and debug-VM
     * configuration but no ISA information at all, so a cache trained on a wide CPU is mapped and
     * executed on a narrower one and crashes with an illegal instruction instead of being
     * rejected (issue #400).
     */
    private fun warnIfCachedCodeIsUnvalidated(majorVersion: Int) {
        if (!adapterCaching.get() || majorVersion >= MIN_AOT_CPU_FEATURE_CHECK_JDK_VERSION) return
        logger.warn(
            "[aotCache] WARNING: compatibility = NATIVE caches machine code, but JDK $majorVersion " +
                "does not validate CPU features when loading it. The application will crash with an " +
                "illegal instruction on any CPU narrower than this build machine. Use the default " +
                "COMPATIBILITY profile, or a JDK $MIN_AOT_CPU_FEATURE_CHECK_JDK_VERSION+ runtime " +
                "where the JVM disables the cached code instead of crashing.",
        )
    }

    private fun findAppDir(baseDir: File): File {
        val children =
            baseDir
                .listFiles()
                ?.filter { it.isDirectory && it.name != ".DS_Store" }
                .orEmpty()
        return when {
            children.isEmpty() -> throw GradleException("Distributable app directory not found under $baseDir")
            children.size == 1 -> children.single()
            else -> throw GradleException(
                "Expected a single app directory under $baseDir, found: ${children.joinToString { it.name }}",
            )
        }
    }

    private fun findAppJarDir(appDir: File): File =
        listOf(
            File(appDir, "Contents/app"), // macOS
            File(appDir, "app"), // Windows
            File(appDir, "lib/app"), // Linux
        ).firstOrNull { it.exists() }
            ?: throw GradleException("app/ subdirectory not found in $appDir")

    private fun provisionJavaLauncher(appDir: File): Pair<String, Boolean> {
        val toolchainJavaExe =
            File(javaHome.get()).resolve("bin").let { binDir ->
                val exeName = if (isWindows()) "java.exe" else "java"
                binDir.resolve(exeName).absolutePath
            }

        val runtimeHome =
            listOf(
                File(appDir, "Contents/runtime/Contents/Home"), // macOS
                File(appDir, "runtime"), // Windows
                File(appDir, "lib/runtime"), // Linux
            ).firstOrNull { it.exists() }

        if (runtimeHome == null) {
            logger.warn("[aotCache] Bundled runtime not found, using toolchain java")
            return toolchainJavaExe to false
        }

        val runtimeBinDir = File(runtimeHome, "bin")
        val exeName = if (isWindows()) "java.exe" else "java"
        val provisionedJava = File(runtimeBinDir, exeName)

        if (provisionedJava.exists()) {
            return provisionedJava.absolutePath to false
        }

        runtimeBinDir.mkdirs()
        File(toolchainJavaExe).copyTo(provisionedJava, overwrite = true)
        provisionedJava.setExecutable(true)

        if (isWindows()) {
            copyWindowsDlls(File(toolchainJavaExe).parentFile, runtimeBinDir)
        }

        logger.lifecycle("[aotCache] Provisioned java launcher at ${provisionedJava.absolutePath}")
        return provisionedJava.absolutePath to true
    }

    private fun copyWindowsDlls(
        toolchainBinDir: File,
        runtimeBinDir: File,
    ) {
        val essentialDlls = setOf("jli.dll", "vcruntime140.dll", "msvcp140.dll", "ucrtbase.dll")
        toolchainBinDir
            .listFiles()
            ?.filter { it.extension.lowercase() == "dll" && it.name.lowercase() in essentialDlls }
            ?.forEach { dll ->
                val target = File(runtimeBinDir, dll.name)
                if (!target.exists()) {
                    dll.copyTo(target, overwrite = false)
                }
            }
    }

    private data class CfgParseResult(
        val classpath: String,
        val javaOptions: List<String>,
        val mainClass: String,
    )

    private fun parseCfgFile(
        cfgFile: File,
        appJarDir: File,
    ): CfgParseResult {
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

        return CfgParseResult(classpath, javaOptions, mainClass)
    }

    /**
     * Removes the `Sealed: true` manifest attribute from JARs whose sealed packages
     * conflict with JBR platform modules.
     *
     * `jbr-api` is sealed (`Sealed: true` in MANIFEST.MF) and contains `com.jetbrains`
     * classes that are also defined in the JBR platform class loader. When the AOT cache
     * loads these pre-linked classes, the JVM tries to seal the `com.jetbrains` package
     * but it is already defined by the platform → fatal `SecurityException`:
     *   "sealing violation: can't seal package com.jetbrains: already defined"
     *
     * Unsealing the JAR keeps the classes available on the classpath (needed for both
     * training and runtime) while preventing the sealing conflict.
     */
    private fun unsealConflictingJars(appJarDir: File) {
        val jars =
            appJarDir.listFiles().orEmpty().filter {
                it.extension == "jar" && it.name.lowercase().startsWith("jbr-api")
            }
        for (jar in jars) {
            logger.lifecycle("[aotCache] Unsealing ${jar.name} to prevent AOT sealing violation")
            unsealJar(jar)
        }
    }

    private fun unsealJar(jarFile: File) {
        val tmpFile = File(jarFile.parentFile, "${jarFile.name}.tmp")
        val manifest = readAndUnsealManifest(jarFile)
        writeUnsealedJar(jarFile, tmpFile, manifest)
        tmpFile.renameTo(jarFile)
    }

    private fun readAndUnsealManifest(jarFile: File): java.util.jar.Manifest =
        java.util.jar.JarFile(jarFile).use { jar ->
            java.util.jar.Manifest(jar.manifest).apply {
                mainAttributes.remove(java.util.jar.Attributes.Name.SEALED)
                entries.values.forEach { it.remove(java.util.jar.Attributes.Name.SEALED) }
            }
        }

    private fun writeUnsealedJar(
        source: File,
        target: File,
        manifest: java.util.jar.Manifest,
    ) {
        val input = java.util.jar.JarFile(source)
        val output = java.util.jar.JarOutputStream(target.outputStream(), manifest)
        try {
            for (entry in input.entries()) {
                if (entry.name == java.util.jar.JarFile.MANIFEST_NAME) continue
                // Keeps a stored entry stored (nucleusOptimization { storedJars }): the installer compresses it.
                val copy =
                    java.util.jar.JarEntry(entry.name).apply {
                        if (entry.method == java.util.zip.ZipEntry.STORED) {
                            method = java.util.zip.ZipEntry.STORED
                            size = entry.size
                            compressedSize = entry.size
                            crc = entry.crc
                        }
                    }
                output.putNextEntry(copy)
                input.getInputStream(entry).use { it.copyTo(output) }
                output.closeEntry()
            }
        } finally {
            output.close()
            input.close()
        }
    }

    /** Everything the training run needs beyond the file layout. */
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
        unsealConflictingJars(appJarDir)
        // Last change to the JARs before training. The NSIS installer resets every file's
        // modification time and pins the JARs back to this same instant, so the cache trained
        // against them stays valid once installed.
        if (currentOS == OS.Windows) AotJarTimestamps.normalize(appJarDir)

        val jspawnhelper = findJspawnhelper(appDir)
        if (jspawnhelper != null) {
            unsandboxJspawnhelper(jspawnhelper)
        }

        if (spec.tuningArgs.isNotEmpty()) {
            logger.lifecycle("[aotCache] Tuning: ${spec.tuningArgs.joinToString(" ")}")
        }
        logger.lifecycle("[aotCache] Training – waiting for the application to exit...")
        val outcome =
            try {
                runAotCacheCreation(javaExe, appDir, aotCacheFile, spec)
            } finally {
                if (jspawnhelper != null) {
                    resandboxJspawnhelper(jspawnhelper)
                }
            }

        if (!aotCacheFile.exists()) {
            throw GradleException(
                buildMissingAotCacheMessage(aotCacheFile, outcome, safetyTimeoutSeconds.get()),
            )
        }
    }

    private fun runAotCacheCreation(
        javaExe: String,
        appDir: File,
        aotCacheFile: File,
        spec: TrainingSpec,
    ): AotTrainingOutcome {
        val javaArgs =
            buildAotJavaArgs(
                classpath = spec.classpath,
                javaOptions = spec.javaOptions,
                mainClass = spec.mainClass,
                aotCacheFile = aotCacheFile,
                tuningArgs = spec.tuningArgs,
            )
        val candidateDirs = buildAotTempFileCandidateDirs(appDir, aotCacheFile)
        var argFile: File? = null
        try {
            val javaLauncherArgs =
                try {
                    argFile = createAotTempFileWithFallback("nucleus-aot-", ".args", candidateDirs)
                    writeJavaArgFile(requireNotNull(argFile), javaArgs)
                    listOf(javaExe, "@${requireNotNull(argFile).absolutePath}")
                } catch (e: GradleException) {
                    if (isWindows()) {
                        throw GradleException(
                            "Failed to create AOT @argfile on Windows. " +
                                "Cannot safely fall back to command-line arguments due to CreateProcess length limits.",
                            e,
                        )
                    }
                    logger.warn("[aotCache] Failed to create @argfile, falling back to direct Java args: ${e.message}")
                    listOf(javaExe) + javaArgs
                }

            val logFile = createAotTempFileWithFallback("nucleus-aot-", ".log", candidateDirs)
            var xvfbProcess: Process? = null
            try {
                val processBuilder =
                    ProcessBuilder(javaLauncherArgs)
                        .directory(appDir)
                        .redirectErrorStream(true)
                        .redirectOutput(logFile)
                if (isJvmciEnabled(javaExe, spec.tuningArgs + spec.javaOptions)) {
                    val env = processBuilder.environment()
                    env[AOT_CHILD_OPTIONS_ENV] =
                        listOfNotNull(env[AOT_CHILD_OPTIONS_ENV], JVMCI_ADD_MODULES).joinToString(" ")
                    logger.lifecycle("[aotCache] JVMCI is on: handing $JVMCI_ADD_MODULES to the assembly JVM")
                }

                val isLinux = System.getProperty("os.name").lowercase().contains("linux")
                val needsXvfb = isLinux && System.getenv("DISPLAY").isNullOrEmpty()
                if (needsXvfb) {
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
                val timedOut = process.isAlive
                if (timedOut) {
                    logger.warn("[aotCache] App did not self-terminate within safety timeout, forcing kill")
                    process.destroyForcibly()
                }

                val exitCode = process.waitFor()

                val output = logFile.readText().takeLast(TRAINING_OUTPUT_TAIL_CHARS)
                if (output.isNotBlank()) {
                    logger.lifecycle("[aotCache] Output (exit $exitCode):\n$output")
                }

                // Clean up JVM crash dumps
                appDir.listFiles()?.filter { it.name.startsWith("hs_err_pid") }?.forEach { hsErr ->
                    logger.lifecycle("[aotCache] JVM crash dump: ${hsErr.name}")
                    // Only read text-based .log files; .mdmp files are binary minidumps
                    // that can be hundreds of MB and would cause OOM with readText()
                    if (hsErr.extension == "log") {
                        logger.lifecycle(hsErr.readText().take(CRASH_LOG_HEAD_CHARS))
                    }
                    hsErr.delete()
                }
                return AotTrainingOutcome(exitCode = exitCode, timedOut = timedOut, outputTail = output)
            } finally {
                xvfbProcess?.destroyForcibly()
                logFile.delete()
            }
        } finally {
            argFile?.delete()
        }
    }

    /**
     * Whether JVMCI is on for the training run (GraalVM enables it by default), which implicitly adds
     * `jdk.internal.vm.ci` to the module graph. The single-step workflow's assembly JVM is only
     * handed the explicit options, so it dumps the cache without that module and every launch then
     * reports a `jdk.module.addmods` mismatch and drops the archived module graph. The module is
     * therefore passed to the assembly JVM explicitly through [AOT_CHILD_OPTIONS_ENV].
     */
    private fun isJvmciEnabled(
        javaExe: String,
        jvmOptions: List<String>,
    ): Boolean =
        runCatching {
            // The app's own options count: `-XX:-EnableJVMCI` there must not get the module added.
            val process =
                ProcessBuilder(listOf(javaExe) + jvmOptions + listOf("-XX:+PrintFlagsFinal", "-version"))
                    .redirectErrorStream(true)
                    .start()
            val output = process.inputStream.bufferedReader().use { it.readText() }
            process.waitFor()
            JVMCI_ENABLED_FLAG.containsMatchIn(output)
        }.getOrDefault(false)

    private fun injectAotCacheIntoCfg(
        cfgFile: File,
        runtimeTuningArgs: List<String>,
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

    private fun isWindows(): Boolean = System.getProperty("os.name").lowercase().contains("windows")

    private fun isMacOS(): Boolean = System.getProperty("os.name").lowercase().contains("mac")

    /**
     * Finds jspawnhelper in the bundled macOS runtime.
     * jspawnhelper is used by the JVM to fork/exec child processes (needed for AOT cache assembly).
     */
    private fun findJspawnhelper(appDir: File): File? {
        if (!isMacOS()) return null
        val runtimeHome = File(appDir, "Contents/runtime/Contents/Home")
        if (!runtimeHome.exists()) return null
        val jspawnhelper = File(runtimeHome, "lib/jspawnhelper")
        return if (jspawnhelper.exists()) jspawnhelper else null
    }

    /**
     * Ad-hoc re-signs jspawnhelper without sandbox entitlements so it can spawn
     * child processes during AOT training. Completely removing the signature
     * causes macOS to SIGKILL the binary; ad-hoc signing avoids this.
     */
    private fun unsandboxJspawnhelper(jspawnhelper: File) {
        logger.lifecycle("[aotCache] Temporarily re-signing jspawnhelper without sandbox for AOT training")
        runCodesign(listOf("codesign", "--force", "--sign", "-", jspawnhelper.absolutePath))
    }

    /**
     * Re-signs jspawnhelper with the runtime entitlements after AOT training,
     * restoring the app-sandbox entitlement required for Mac App Store.
     */
    private fun resandboxJspawnhelper(jspawnhelper: File) {
        val entitlementsFile = macRuntimeEntitlementsFile.orNull?.asFile
        val args = mutableListOf("codesign", "--force", "--sign", "-")
        if (entitlementsFile != null) {
            args += listOf("--entitlements", entitlementsFile.absolutePath)
        }
        args += jspawnhelper.absolutePath
        logger.lifecycle("[aotCache] Re-signing jspawnhelper with runtime entitlements")
        runCodesign(args)
    }

    @Suppress("TooGenericExceptionCaught")
    private fun runCodesign(args: List<String>) {
        try {
            val process =
                ProcessBuilder(args)
                    .redirectErrorStream(true)
                    .start()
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
