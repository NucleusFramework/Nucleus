package dev.nucleusframework.packaging

import dev.nucleusframework.desktop.application.internal.ConsumerProguardRules
import dev.nucleusframework.desktop.application.internal.CoreProguard
import dev.nucleusframework.desktop.application.internal.NativeLibArchDetector
import dev.nucleusframework.desktop.application.internal.NucleusBundledResources
import dev.nucleusframework.desktop.application.internal.PreparedProguardInputs
import dev.nucleusframework.desktop.application.internal.ProguardMultiRelease
import dev.nucleusframework.desktop.application.internal.SandboxJarRewriter
import dev.nucleusframework.desktop.application.internal.SandboxMarkers
import dev.nucleusframework.desktop.application.internal.files.CoreJarFlattenOptions
import dev.nucleusframework.desktop.application.internal.files.CoreJarFlattener
import dev.nucleusframework.desktop.application.internal.files.cleanDir
import dev.nucleusframework.desktop.application.internal.files.mangledName
import dev.nucleusframework.desktop.application.internal.files.resolvePath
import dev.nucleusframework.desktop.application.internal.nativeArchFor
import dev.nucleusframework.desktop.application.internal.nativeOsFor
import dev.nucleusframework.desktop.application.internal.transforms.ComposeBytecodePatcher
import dev.nucleusframework.desktop.application.internal.transforms.ComposeBytecodePatcher.PartialRedrawOutcome
import dev.nucleusframework.internal.utils.jvmToolPath
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Properties
import java.util.zip.ZipFile

/**
 * Inputs for [NucleusPackaging.prepareSandboxedJars], which replaces embedded native libraries in
 * dependency JARs with deterministic markers, rewrites `System.load`/`Runtime.load` call sites to
 * route through the runtime sandbox shim, injects the shim JAR, and writes the redirect manifest.
 */
@ExperimentalNucleusPackagingApi
public data class SandboxJarsRequest(
    /** Input classpath JARs (and optional non-JAR files) to process. */
    val jars: List<File>,
    /** Optional main application JAR reference, tracked to its rewritten output path. */
    val mainJar: File? = null,
    /** Optional simple filename of the main JAR (used when [mainJar] is not passed directly). */
    val mainJarName: String? = mainJar?.name,
    /** Destination directory receiving rewritten JARs and the injected sandbox shim JAR. */
    val outputDir: File,
    /** Destination directory receiving `nucleus-sandbox-manifest.properties`. */
    val manifestOutputDir: File,
    /** Optional directory where original native library bytes are extracted alongside the manifest. */
    val extractNativesDir: File? = null,
    /** JAR simple-name substrings whose native libraries are kept verbatim without rewriting. */
    val keepNativeLibsInJar: List<String> = emptyList(),
    /** Whether to strip JAR signature files (`META-INF` `.SF`, `.DSA`, `.RSA`) from rewritten JARs. */
    val stripSignatures: Boolean = true,
    /**
     * When `true`, writes `.classpath-order` and `.main-jar-name` metadata files into [outputDir]
     * so directory-based consumers preserve the input classpath order and locate the mangled main JAR.
     */
    val writeClasspathMetadata: Boolean = false,
)

/** Output of [NucleusPackaging.prepareSandboxedJars]. */
@ExperimentalNucleusPackagingApi
public data class SandboxJarsResult(
    /** Rewritten JARs plus the injected sandbox runtime shim JAR. */
    val rewrittenJars: List<File>,
    /** Rewritten path corresponding to [SandboxJarsRequest.mainJar] / [SandboxJarsRequest.mainJarName], if found. */
    val mainJar: File?,
    /** Directory where native libraries were extracted, or `null` if extraction was not requested. */
    val extractedNativesDir: File?,
    /** Generated `nucleus-sandbox-manifest.properties` file. */
    val manifestFile: File,
    /** Number of native library entries replaced with markers. */
    val markedNativeLibs: Int,
    /** Number of class files whose `System.load` / `Runtime.load` call sites were rewritten. */
    val rewrittenClasses: Int,
    /** Number of native libraries preserved verbatim due to [SandboxJarsRequest.keepNativeLibsInJar]. */
    val keptNativeLibs: Int,
)

/**
 * Inputs for [NucleusPackaging.runProguard], shrinking, optimizing, and optionally obfuscating the
 * application classpath using ProGuard (including JEP 493 `jimage` library extraction on JDK 25+).
 */
@ExperimentalNucleusPackagingApi
public data class ProguardStepRequest(
    /** All input classpath files (JARs and optional non-JAR files). */
    val jars: List<File>,
    /** Primary application JAR. */
    val mainJar: File,
    /** Fully qualified entry-point class whose `main` method is kept. */
    val mainClass: String,
    /** ProGuard behavior settings (obfuscation, optimization, consumer rules, heap size, rules files). */
    val config: ProguardConfig,
    /** JDK home used to execute ProGuard and resolve standard library JARs / `jmods`. */
    val javaHome: File,
    /** Resolved ProGuard tool JARs placed on ProGuard's own runtime classpath. */
    val proguardClasspath: List<File>,
    /** Destination directory receiving ProGuard output JARs. */
    val destinationDir: File,
    /** Scratch working directory for generated `.pro` configs, consumer rules, and extracted JDK modules. */
    val workingDir: File,
    /** Optional explicit output path for the main JAR (defaults to `destinationDir.resolve(mainJar.name)`). */
    val destinationMainJar: File? = null,
    /** Forces joining all outputs into the main JAR (e.g. when `optimization.singleJar` is active). */
    val forceJoinOutputJars: Boolean = false,
    /**
     * Optional pre-extracted default Compose ProGuard rules file; falls back to bundled rules when
     * [includeDefaultRules] is `true`.
     */
    val defaultComposeRulesFile: File? = null,
    /** Whether to include the bundled default Compose rules when [defaultComposeRulesFile] is `null`. */
    val includeDefaultRules: Boolean = true,
    /** Whether to include the bundled obfuscation safety rules when `config.obfuscate` is `true`. */
    val includeObfuscationSafetyRules: Boolean = config.obfuscate,
    /** Optional project root used to resolve relative paths in `config.configurationFiles`. */
    val projectDir: File? = null,
    /** Additional pre-resolved ProGuard configuration files appended after `config.configurationFiles`. */
    val additionalConfigurationFiles: List<File> = emptyList(),
    /**
     * Optional map of normalized absolute JAR path -> `group:module` (or project path) used to
     * match `config.consumerRulesExclusions`. When empty and [matchExclusionsByJarName] is `true`,
     * exclusions are matched against JAR filenames instead.
     */
    val artifactCoordinates: Map<String, String> = emptyMap(),
    /** Whether to match `consumerRulesExclusions` against JAR filenames when [artifactCoordinates] is empty. */
    val matchExclusionsByJarName: Boolean = true,
    /** Enables ProGuard `-verbose` logging. */
    val verbose: Boolean = false,
    /** Writes JVM classpath & options into a temporary `@argfile` (avoids Windows command-line limits). */
    val useAtArgFile: Boolean = true,
    /** Matches [mainJar] by canonical path when planning output JAR mappings. */
    val preserveMainJarCanonically: Boolean = true,
)

/** Output of [NucleusPackaging.runProguard]. */
@ExperimentalNucleusPackagingApi
public data class ProguardStepResult(
    /** All output JARs written into [ProguardStepRequest.destinationDir]. */
    val outputJars: List<File>,
    /** Output main JAR file. */
    val mainJar: File,
)

/** Inputs for [NucleusPackaging.flattenJars], merging multiple JARs into one self-contained JAR. */
@ExperimentalNucleusPackagingApi
public data class FlattenJarsRequest(
    /** Input JARs to merge in order. */
    val jars: List<File>,
    /** Destination flattened JAR file. */
    val outputJar: File,
    /** Optional `Main-Class` manifest attribute written when [preserveManifest] is `false`. */
    val mainClass: String? = null,
    /** Optional loose files to copy directly into [outputJar]. */
    val plainFiles: List<File> = emptyList(),
    /** Entry paths excluded from the output JAR. */
    val dropEntries: Set<String> = emptySet(),
    /** Drops JAR signature files (`META-INF` `.SF`, `.DSA`, `.RSA`). */
    val stripSignatures: Boolean = true,
    /** Drops `module-info.class` and versioned `META-INF/versions/.../module-info.class` entries. */
    val stripModuleInfo: Boolean = true,
    /** Preserves the first input JAR's manifest instead of synthesizing a clean one with [mainClass]. */
    val preserveManifest: Boolean = false,
    /** Deduplicates merged `META-INF/services/` entries while preserving encounter order. */
    val deduplicateServices: Boolean = true,
    /** Preserves entry modification timestamps from input JARs. */
    val preserveTimestamps: Boolean = false,
)

/**
 * High-level inputs for [NucleusPackaging.prepareJars], executing the complete Nucleus JAR
 * preparation pipeline (app properties metadata JAR, Compose bytecode transforms, foreign native
 * library cleanup, optional store sandboxing, optional ProGuard, and optional `singleJar` flatten).
 */
@ExperimentalNucleusPackagingApi
public data class PrepareJarsRequest(
    /** Input runtime classpath JARs. */
    val runtimeJars: List<File>,
    /** Primary application JAR (must be among [runtimeJars] or resolve to the same canonical file). */
    val mainJar: File,
    /** Fully qualified entry-point class name. */
    val mainClass: String,
    /** Fallback application name used when `packageName` / `appName` are unset. */
    val fallbackAppName: String,
    /** Working directory receiving staged outputs of each JAR preparation sub-step. */
    val workDir: File,
    /** Optional project root used to resolve relative ProGuard configuration paths. */
    val projectDir: File? = null,
    /** Enables release-mode processing (runs ProGuard when `config.buildTypes.release.proguard.isEnabled`). */
    val release: Boolean = false,
    /** Enables store sandbox JAR rewriting, native extraction, and runtime shim injection. */
    val sandboxed: Boolean = false,
    /** Target operating system for app properties and native library cleanup. */
    val targetOs: TargetOs = TargetOs.current(),
    /** Target CPU architecture for native library cleanup. */
    val targetArch: TargetArch = TargetArch.current(),
    /** Generates and injects `nucleus-app-metadata.jar` onto the prepared classpath. */
    val generateAppProperties: Boolean = true,
    /** Applies the Windows LCD/ClearType text default Compose bytecode patch. */
    val enableLcdTextPatch: Boolean = System.getProperty("nucleus.text.lcd.patch") != "false",
    /** JDK home required only when ProGuard executes (`release && proguard.isEnabled`). */
    val javaHome: File? = null,
    /** Resolved ProGuard tool classpath required only when ProGuard executes. */
    val proguardClasspath: List<File> = emptyList(),
    /** Enables verbose ProGuard output when ProGuard runs. */
    val verbose: Boolean = false,
)

/** Output of [NucleusPackaging.prepareJars]. */
@ExperimentalNucleusPackagingApi
public data class PrepareJarsResult(
    /** Final prepared runtime classpath JARs ready for `jpackage`, uber-JAR, or GraalVM native-image. */
    val jars: List<File>,
    /** Final prepared main application JAR. */
    val mainJar: File,
    /** Generated `nucleus-app-metadata.jar`, or `null` if [PrepareJarsRequest.generateAppProperties] was `false`. */
    val metadataJar: File?,
    /** Directory containing extracted sandbox native libraries and manifest, or `null` if not sandboxed. */
    val sandboxNativesDir: File?,
)

@OptIn(ExperimentalNucleusPackagingApi::class)
internal object PrepareJarsStep {
    private const val BYTES_PER_KIB = 1024L
    private const val MAIN_JAR_META_FILE = ".main-jar-name"
    private const val CLASSPATH_ORDER_FILE = ".classpath-order"

    fun transformComposeBytecode(
        jars: List<File>,
        outputDir: File,
        enableLcdText: Boolean,
        enablePartialRedraw: Boolean,
        services: PackagingServices,
    ): List<File> {
        if (!enableLcdText && !enablePartialRedraw) return jars
        outputDir.mkdirs()

        return jars.map { jar ->
            var resultJar = jar
            if (enableLcdText) {
                var target: File? = null
                val patched =
                    ComposeBytecodePatcher.patchLcdTextIfApplicable(
                        resultJar,
                        requireCompanionClass = true,
                    ) { name ->
                        outputDir.resolve(name).also { target = it }
                    }
                val patchedTarget = target
                if (patched && patchedTarget != null) {
                    services.logger.debug("Patched Compose LCD text default in ${jar.name}")
                    resultJar = patchedTarget
                }
            }
            if (enablePartialRedraw) {
                var target: File? = null
                when (
                    ComposeBytecodePatcher.patchPartialRedrawIfApplicable(resultJar) { name ->
                        outputDir.resolve(name).also { target = it }
                    }
                ) {
                    PartialRedrawOutcome.PATCHED -> {
                        services.logger.debug("Patched Compose partial redraw hooks in ${jar.name}")
                        resultJar = target ?: resultJar
                    }
                    PartialRedrawOutcome.INCOMPATIBLE ->
                        services.logger.warn(
                            "Nucleus partialRedraw: ${jar.name} does not match expected Compose methods",
                        )
                    PartialRedrawOutcome.NOT_APPLICABLE -> Unit
                }
            }
            resultJar
        }
    }

    fun cleanNativeLibs(
        jars: List<File>,
        outputDir: File,
        targetOs: TargetOs,
        targetArch: TargetArch,
        services: PackagingServices,
    ): List<File> {
        outputDir.mkdirs()
        val expectedOs = nativeOsFor(targetOs.toInternalOs())
        val expectedArch = nativeArchFor(targetArch.toInternalArch())

        var strippedTotal = 0
        val out =
            jars.map { jar ->
                if (!jar.name.endsWith(".jar", ignoreCase = true)) {
                    jar
                } else {
                    val toRemove = NativeLibArchDetector.collectForeignNativeEntries(jar, expectedOs, expectedArch)
                    if (toRemove.isEmpty()) {
                        jar
                    } else {
                        strippedTotal += toRemove.size
                        val cleaned = outputDir.resolve(jar.name)
                        NativeLibArchDetector.copyJarWithout(jar, cleaned, toRemove)
                        cleaned
                    }
                }
            }
        if (strippedTotal > 0) {
            services.logger.info("Stripped $strippedTotal foreign native library entries across ${jars.size} JARs")
        }
        return out
    }

    fun extractNativeLibs(
        jars: List<File>,
        outputDir: File,
        targetOs: TargetOs,
        targetArch: TargetArch,
        services: PackagingServices,
    ): List<File> {
        val outDir = cleanDir(outputDir)
        val expectedOs = nativeOsFor(targetOs.toInternalOs())
        val expectedArch = nativeArchFor(targetArch.toInternalArch())
        val extractedNames = mutableSetOf<String>()
        val extractedFiles = mutableListOf<File>()

        for (jarFile in jars) {
            if (jarFile.name.endsWith(".jar", ignoreCase = true) && jarFile.isFile) {
                extractMatchingNativesFromJar(
                    jarFile = jarFile,
                    outDir = outDir,
                    expectedOs = expectedOs,
                    expectedArch = expectedArch,
                    extractedNames = extractedNames,
                    extractedFiles = extractedFiles,
                    services = services,
                )
            }
        }

        if (extractedFiles.isEmpty()) {
            services.logger.lifecycle("Sandboxing: no native libraries found to extract from dependency JARs")
        } else {
            services.logger.lifecycle("Sandboxing: extracted ${extractedFiles.size} native lib(s) to $outDir")
        }
        return extractedFiles
    }

    @Suppress("LongParameterList")
    private fun extractMatchingNativesFromJar(
        jarFile: File,
        outDir: File,
        expectedOs: NativeLibArchDetector.NativeOs,
        expectedArch: NativeLibArchDetector.NativeArch,
        extractedNames: MutableSet<String>,
        extractedFiles: MutableList<File>,
        services: PackagingServices,
    ) {
        ZipFile(jarFile).use { zip ->
            val candidates =
                zip
                    .entries()
                    .asSequence()
                    .filter { !it.isDirectory && NativeLibArchDetector.isNativeLib(it.name) }
                    .filter { entry ->
                        val info =
                            NativeLibArchDetector.detectEntry(entry.name) {
                                zip.getInputStream(entry).use { NativeLibArchDetector.readHeaderBytes(it) }
                            }
                        val matchesOs = info.os == expectedOs || info.os == NativeLibArchDetector.NativeOs.UNKNOWN
                        val matchesArch =
                            info.arch == expectedArch ||
                                info.arch == NativeLibArchDetector.NativeArch.UNIVERSAL ||
                                info.arch == NativeLibArchDetector.NativeArch.UNKNOWN
                        matchesOs &&
                            matchesArch &&
                            info.os != NativeLibArchDetector.NativeOs.OTHER &&
                            info.arch != NativeLibArchDetector.NativeArch.OTHER &&
                            !(
                                info.os == NativeLibArchDetector.NativeOs.UNKNOWN &&
                                    info.arch == NativeLibArchDetector.NativeArch.UNKNOWN
                            )
                    }.toList()
            for (entry in candidates) {
                val fileName = entry.name.substringAfterLast('/')
                if (!extractedNames.add(fileName)) {
                    services.logger.warn(
                        "Sandboxing: skipping duplicate native lib '$fileName' from ${jarFile.name} " +
                            "(already extracted from another JAR)",
                    )
                    continue
                }
                val destFile = outDir.resolve(fileName)
                destFile.parentFile.mkdirs()
                zip.getInputStream(entry).use { input ->
                    Files.copy(input, destFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
                }
                extractedFiles += destFile
                services.logger.lifecycle("Sandboxing: extracted '$fileName' from ${jarFile.name}")
            }
        }
    }

    @Suppress("CyclomaticComplexMethod", "LoopWithTooManyJumpStatements")
    fun prepareSandboxedJars(
        request: SandboxJarsRequest,
        services: PackagingServices,
    ): SandboxJarsResult {
        val outDir = cleanDir(request.outputDir)
        val manifestDir =
            if (request.manifestOutputDir.canonicalFile == outDir.canonicalFile) {
                outDir
            } else {
                cleanDir(request.manifestOutputDir)
            }
        val extractNativesDir =
            request.extractNativesDir?.let { dir ->
                if (dir.canonicalFile == manifestDir.canonicalFile) {
                    manifestDir
                } else {
                    cleanDir(dir)
                }
            }

        val manifest = Properties()
        var markedCount = 0
        var keptCount = 0
        var rewrittenClassCount = 0

        val shimJar = SandboxJarRewriter.injectShimJar(outDir)
        val outJars = mutableListOf(shimJar)
        val classpathOrder = mutableListOf(SandboxMarkers.SHIM_JAR_NAME)
        services.logger.lifecycle("Sandboxing: injected runtime shim JAR '${SandboxMarkers.SHIM_JAR_NAME}'")

        val mainJarCanonical = request.mainJar?.canonicalFile
        var resolvedMainJar: File? = null

        for (file in request.jars) {
            if (!file.exists()) continue

            val outputFileName = file.mangledName()
            val outputFile = outDir.resolve(outputFileName)
            classpathOrder += outputFileName

            val isMain =
                (mainJarCanonical != null && file.canonicalFile == mainJarCanonical) ||
                    (request.mainJarName != null && file.name == request.mainJarName)
            if (isMain) {
                resolvedMainJar = outputFile
                if (request.writeClasspathMetadata) {
                    outDir.resolve(MAIN_JAR_META_FILE).writeText(outputFileName)
                }
            }

            if (!file.name.endsWith(".jar", ignoreCase = true)) {
                file.copyTo(outputFile, overwrite = true)
                outJars += outputFile
                continue
            }

            val keepReal = request.keepNativeLibsInJar.any { pattern -> file.name.contains(pattern) }
            if (keepReal) {
                file.copyTo(outputFile, overwrite = true)
                keptCount += SandboxJarRewriter.countNativeLibs(file)
                services.logger.lifecycle("Sandboxing: kept native libs verbatim in ${file.name} (escape hatch)")
                outJars += outputFile
                continue
            }

            val result =
                SandboxJarRewriter.rewriteJar(
                    inputJar = file,
                    outputFile = outputFile,
                    jarMangledName = outputFileName,
                    keepReal = false,
                    logger = services.logger,
                    extractNativesDir = extractNativesDir,
                    stripSignatures = request.stripSignatures,
                )
            for ((sha, bundledName) in result.manifest) {
                manifest.setProperty(sha, bundledName)
            }
            markedCount += result.markedLibs
            rewrittenClassCount += result.rewrittenClasses
            outJars += outputFile
        }

        if (request.writeClasspathMetadata) {
            outDir.resolve(CLASSPATH_ORDER_FILE).writeText(classpathOrder.joinToString("\n", postfix = "\n"))
        }

        val manifestFile = manifestDir.resolve(SandboxMarkers.MANIFEST_FILENAME)
        manifestFile.outputStream().buffered().use { out ->
            manifest.store(
                out,
                "Nucleus sandbox native-lib redirect manifest: sha256(marker or original lib)=bundledLibName",
            )
        }

        services.logger.lifecycle(
            "Sandboxing: marked $markedCount native lib(s), rewrote $rewrittenClassCount class(es), " +
                "kept $keptCount lib(s) verbatim; manifest at $manifestFile",
        )
        return SandboxJarsResult(
            rewrittenJars = outJars,
            mainJar = resolvedMainJar,
            extractedNativesDir = extractNativesDir,
            manifestFile = manifestFile,
            markedNativeLibs = markedCount,
            rewrittenClasses = rewrittenClassCount,
            keptNativeLibs = keptCount,
        )
    }

    fun runProguard(
        request: ProguardStepRequest,
        services: PackagingServices,
    ): ProguardStepResult {
        val destination = cleanDir(request.destinationDir).absoluteFile
        val workDir = cleanDir(request.workingDir)
        val config = request.config
        val join = config.joinOutputJars || request.forceJoinOutputJars
        val targetMainJar = request.destinationMainJar ?: destination.resolve(request.mainJar.name)

        val jarPlan =
            CoreProguard.planJarMappings(
                inputFiles = request.jars,
                mainJar = request.mainJar,
                destinationMainJar = targetMainJar,
                destinationDir = destination,
                joinOutputJars = join,
                preserveMainJarCanonically = request.preserveMainJarCanonically,
            )

        val prepared =
            ProguardMultiRelease.prepare(jarPlan, request.mainJar, request.javaHome, workDir, services.logger)

        val libraryJarsConfig =
            prepared.extraLibraryJarsConfig +
                CoreProguard.resolveLibraryJarsConfig(
                    javaHome = request.javaHome,
                    modulesExtractDir = workDir.resolve("jdk-modules"),
                    exec = services.processExecutor,
                )

        val jarsConfig = workDir.resolve("jars-config.pro")
        CoreProguard.writeJarsConfig(
            file = jarsConfig,
            plan = prepared.plan,
            destinationMainJar = targetMainJar,
            joinOutputJars = join,
            libraryJarsConfig = libraryJarsConfig,
        )

        val defaultRulesFile =
            request.defaultComposeRulesFile
                ?: if (request.includeDefaultRules) {
                    NucleusBundledResources.extractTo(
                        NucleusBundledResources.DEFAULT_PROGUARD_RULES,
                        workDir.resolve("default-compose-rules.pro"),
                    )
                } else {
                    null
                }

        val obfuscationSafetyFile =
            if (request.includeObfuscationSafetyRules && config.obfuscate) {
                NucleusBundledResources.extractTo(
                    NucleusBundledResources.OBFUSCATION_SAFETY_RULES,
                    workDir.resolve("obfuscation-safety.pro"),
                )
            } else {
                null
            }

        val includeFiles =
            buildList {
                add(jarsConfig)
                defaultRulesFile?.let(::add)
                obfuscationSafetyFile?.let(::add)
                if (config.consumerRules) {
                    addAll(extractConsumerRules(prepared, workDir, request, services))
                }
                for (userRule in config.configurationFiles) {
                    val file =
                        if (request.projectDir != null) {
                            resolvePath(request.projectDir, userRule)
                        } else {
                            File(userRule)
                        }
                    add(file)
                }
                addAll(request.additionalConfigurationFiles)
            }

        val rootConfig = workDir.resolve("root-config.pro")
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
                proguardClasspath = request.proguardClasspath,
                rootConfigFile = rootConfig,
                verbose = request.verbose,
                useAtArgFile = request.useAtArgFile,
            )

        services.logger.lifecycle(
            "Running ProGuard ${config.version} on ${request.jars.size} JARs " +
                "(join=$join, obfuscate=${config.obfuscate})",
        )
        val javaBinary = jvmToolPath("java", request.javaHome)
        val execResult = services.processExecutor.exec(listOf(javaBinary.absolutePath) + jvmArgs, null, emptyMap())
        if (!execResult.succeeded) {
            error(
                "ProGuard failed with exit code ${execResult.exitCode}:\n${execResult.output.trim()}",
            )
        }

        return ProguardStepResult(outputJars = jarPlan.outputJars, mainJar = targetMainJar)
    }

    private fun extractConsumerRules(
        prepared: PreparedProguardInputs,
        workDir: File,
        request: ProguardStepRequest,
        services: PackagingServices,
    ): List<File> {
        val jars = prepared.consumerRuleJars
        val effectiveToOriginalJar = prepared.effectiveToOriginalJar
        val exclusions = request.config.consumerRulesExclusions
        val coordinates = request.artifactCoordinates
        val consumerDir = workDir.resolve("consumer-rules")

        if (exclusions.isNotEmpty() && coordinates.isEmpty() && !request.matchExclusionsByJarName) {
            services.logger.warn(
                "w: proguard.consumerRulesExclusions ignored: no Gradle coordinates are known for the input " +
                    "JARs, so none can be matched (a fromFiles application, or no external dependency).",
            )
        }

        val matched = HashSet<String>()
        val result =
            ConsumerProguardRules.extract(jars, consumerDir) { jar ->
                val original = effectiveToOriginalJar[jar] ?: jar
                if (coordinates.isNotEmpty()) {
                    val coordinate = coordinates[original.absoluteFile.normalize().path]
                    val hits = ConsumerProguardRules.matchingExclusions(coordinate, exclusions)
                    matched += hits
                    hits.isNotEmpty()
                } else if (request.matchExclusionsByJarName) {
                    ConsumerProguardRules.isExcluded(original.name, exclusions)
                } else {
                    false
                }
            }

        if (coordinates.isNotEmpty()) {
            for (pattern in exclusions - matched) {
                services.logger.warn("w: proguard.consumerRulesExclusions: '$pattern' matches no input JAR.")
            }
        }
        for (skipped in result.skipped) {
            services.logger.warn(
                "w: ProGuard rules '${skipped.entry}' of '${skipped.jar.name}' not applied (${skipped.reason}). " +
                    "Add the rules you need to proguard.configurationFiles.",
            )
        }
        services.logger.info("Applying ${result.files.size} ProGuard rule file(s) embedded in the input JARs")
        return result.files
    }

    fun flattenJars(
        request: FlattenJarsRequest,
        services: PackagingServices,
    ): File {
        CoreJarFlattener.flatten(
            jars = request.jars,
            outputJar = request.outputJar,
            plainFiles = request.plainFiles,
            options =
                CoreJarFlattenOptions(
                    mainClass = request.mainClass,
                    dropEntries = request.dropEntries,
                    stripSignatures = request.stripSignatures,
                    stripModuleInfo = request.stripModuleInfo,
                    preserveManifest = request.preserveManifest,
                    deduplicateServices = request.deduplicateServices,
                    preserveTimestamps = request.preserveTimestamps,
                ),
        )
        services.logger.info(
            "Flattened ${request.jars.size} JARs into ${request.outputJar.name} " +
                "(${request.outputJar.length() / BYTES_PER_KIB} KiB)",
        )
        return request.outputJar
    }

    fun prepareJars(
        config: PackagingConfig,
        request: PrepareJarsRequest,
        services: PackagingServices,
    ): PrepareJarsResult {
        val opt = RunJvmArgsStep.resolveOptimizations(config)
        val dist = config.nativeDistributions
        val stageDir = cleanDir(request.workDir)

        val metadataJar = generateMetadataJarIfEnabled(config, request, stageDir, services)
        var currentJars = if (metadataJar != null) request.runtimeJars + metadataJar else request.runtimeJars
        var mainJar = request.mainJar

        currentJars =
            transformComposeBytecode(
                jars = currentJars,
                outputDir = stageDir.resolve("transformed"),
                enableLcdText = request.enableLcdTextPatch,
                enablePartialRedraw = opt.partialRedraw,
                services = services,
            )

        if (dist.cleanupNativeLibs) {
            currentJars =
                cleanNativeLibs(
                    jars = currentJars,
                    outputDir = stageDir.resolve("cleaned-natives"),
                    targetOs = request.targetOs,
                    targetArch = request.targetArch,
                    services = services,
                )
        }

        var sandboxNativesDir: File? = null
        if (request.sandboxed) {
            val sbWork = stageDir.resolve("sandbox")
            val nativesDir = sbWork.resolve("sandbox-natives")
            val sbResult =
                prepareSandboxedJars(
                    request =
                        SandboxJarsRequest(
                            jars = currentJars,
                            mainJar = mainJar,
                            outputDir = sbWork.resolve("sandbox-jars"),
                            manifestOutputDir = nativesDir,
                            extractNativesDir = nativesDir,
                            keepNativeLibsInJar = dist.sandboxing.keepNativeLibsInJar,
                            stripSignatures = true,
                        ),
                    services = services,
                )
            currentJars = sbResult.rewrittenJars
            mainJar = sbResult.mainJar ?: mainJar
            sandboxNativesDir = sbResult.extractedNativesDir
        }

        val pgResult =
            runReleaseProguardIfEnabled(
                config = config,
                request = request,
                jars = currentJars,
                mainJar = mainJar,
                forceJoinOutputJars = opt.singleJar,
                stageDir = stageDir,
                services = services,
            )
        if (pgResult != null) {
            currentJars = pgResult.outputJars
            mainJar = pgResult.mainJar
        }

        if (opt.singleJar && currentJars.size > 1) {
            val packageName = dist.packageName ?: request.fallbackAppName
            val flatJar = stageDir.resolve("$packageName-single.jar")
            flattenJars(
                request =
                    FlattenJarsRequest(
                        jars = currentJars,
                        outputJar = flatJar,
                        mainClass = request.mainClass,
                    ),
                services = services,
            )
            currentJars = listOf(flatJar)
            mainJar = flatJar
        }

        services.logger.lifecycle("Prepared ${currentJars.size} JAR(s) in ${stageDir.absolutePath}")
        return PrepareJarsResult(
            jars = currentJars,
            mainJar = mainJar,
            metadataJar = metadataJar,
            sandboxNativesDir = sandboxNativesDir,
        )
    }

    private fun generateMetadataJarIfEnabled(
        config: PackagingConfig,
        request: PrepareJarsRequest,
        stageDir: File,
        services: PackagingServices,
    ): File? {
        if (!request.generateAppProperties) return null
        return requireNotNull(
            NucleusPackaging
                .generateAppProperties(
                    config = config,
                    request =
                        AppPropertiesRequest(
                            fallbackAppName = request.fallbackAppName,
                            mainClass = request.mainClass.takeIf { it.isNotBlank() },
                            targetOs = request.targetOs,
                            createMetadataJar = true,
                        ),
                    outputDir = stageDir.resolve("app-properties"),
                    services = services,
                ).metadataJar,
        )
    }

    private fun runReleaseProguardIfEnabled(
        config: PackagingConfig,
        request: PrepareJarsRequest,
        jars: List<File>,
        mainJar: File,
        forceJoinOutputJars: Boolean,
        stageDir: File,
        services: PackagingServices,
    ): ProguardStepResult? {
        val pgConfig = config.buildTypes.release.proguard
        if (!request.release || !pgConfig.isEnabled) return null
        val javaHome =
            requireNotNull(request.javaHome) {
                "PrepareJarsRequest.javaHome is required when release ProGuard is enabled"
            }
        require(request.proguardClasspath.isNotEmpty()) {
            "PrepareJarsRequest.proguardClasspath is required when release ProGuard is enabled"
        }
        val pgWork = stageDir.resolve("proguard")
        return runProguard(
            request =
                ProguardStepRequest(
                    jars = jars,
                    mainJar = mainJar,
                    mainClass = request.mainClass,
                    config = pgConfig,
                    javaHome = javaHome,
                    proguardClasspath = request.proguardClasspath,
                    destinationDir = pgWork.resolve("proguard-out"),
                    workingDir = pgWork.resolve("proguard-work"),
                    forceJoinOutputJars = forceJoinOutputJars,
                    projectDir = request.projectDir,
                    verbose = request.verbose,
                ),
            services = services,
        )
    }
}
