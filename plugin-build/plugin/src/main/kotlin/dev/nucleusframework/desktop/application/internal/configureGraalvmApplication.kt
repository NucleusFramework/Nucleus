// The GraalVM pipeline: DSL-to-config mapping and Gradle task wiring onto NucleusPackaging.
@file:Suppress("ktlint:standard:filename", "TooManyFunctions")

package dev.nucleusframework.desktop.application.internal

import dev.nucleusframework.desktop.application.dsl.GraalvmSettings
import dev.nucleusframework.desktop.application.dsl.NativeImageMarch
import dev.nucleusframework.desktop.application.dsl.PackagingBackend
import dev.nucleusframework.desktop.application.dsl.TargetFormat
import dev.nucleusframework.desktop.application.internal.files.nucleusNativeDir
import dev.nucleusframework.desktop.application.internal.files.skikoEntriesDroppedFromImage
import dev.nucleusframework.desktop.application.tasks.AbstractAssembleSandboxedGraalvmMacAppTask
import dev.nucleusframework.desktop.application.tasks.AbstractCompileGraalvmStubsTask
import dev.nucleusframework.desktop.application.tasks.AbstractElectronBuilderPackageTask
import dev.nucleusframework.desktop.application.tasks.AbstractGenerateGraalvmPlatformMetadataTask
import dev.nucleusframework.desktop.application.tasks.AbstractGenerateGraalvmWindowsResourcesTask
import dev.nucleusframework.desktop.application.tasks.AbstractNotarizationTask
import dev.nucleusframework.desktop.application.tasks.AbstractPackageGraalvmDistributableTask
import dev.nucleusframework.desktop.application.tasks.AbstractPrepareAppResourcesTask
import dev.nucleusframework.desktop.application.tasks.AbstractStripNativeLibsFromJarsTask
import dev.nucleusframework.desktop.application.tasks.AbstractExtractNativeLibsTask
import dev.nucleusframework.desktop.application.tasks.AbstractUnpackNucleusNativesTask
import dev.nucleusframework.desktop.tasks.AbstractUnpackDefaultApplicationResourcesTask
import dev.nucleusframework.internal.kotlinJvmExtOrNull
import dev.nucleusframework.internal.mppExtOrNull
import dev.nucleusframework.internal.utils.Arch
import dev.nucleusframework.internal.utils.OS
import dev.nucleusframework.internal.utils.currentArch
import dev.nucleusframework.internal.utils.currentOS
import dev.nucleusframework.internal.utils.executableName
import dev.nucleusframework.internal.utils.javaExecutable
import dev.nucleusframework.internal.utils.uppercaseFirstChar
import dev.nucleusframework.packaging.GraalvmAgentMergeRequest
import dev.nucleusframework.packaging.GraalvmCompileArgsRequest
import dev.nucleusframework.packaging.NucleusPackaging
import dev.nucleusframework.packaging.TargetArch
import dev.nucleusframework.packaging.TargetOs
import org.gradle.api.DefaultTask
import org.gradle.api.Project
import org.gradle.api.Task
import org.gradle.api.artifacts.ProjectDependency
import org.gradle.api.file.Directory
import org.gradle.api.file.FileCollection
import org.gradle.api.file.RegularFile
import org.gradle.api.plugins.JavaPluginExtension
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.Exec
import org.gradle.api.tasks.JavaExec
import org.gradle.api.tasks.Sync
import org.gradle.api.tasks.TaskProvider
import org.gradle.jvm.tasks.Jar
import org.gradle.jvm.toolchain.JavaLanguageVersion
import org.gradle.jvm.toolchain.JavaLauncher
import org.gradle.jvm.toolchain.JavaToolchainService
import org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType
import java.io.File
import java.util.concurrent.Callable

private fun currentTargetOs(): TargetOs = TargetOs.current()

private fun currentTargetArch(): TargetArch = TargetArch.current()

// The GraalVM native app folder, placed under `compose/binaries/<appDirName>/graalvm-app`
// to mirror the JVM distributable layout (`compose/binaries/<appDirName>/app`).
private val JvmApplicationContext.graalvmOutputDir: Provider<Directory>
    get() = app.nativeDistributions.outputBaseDir.map { it.dir("$appDirName/graalvm-app") }

private fun JvmApplicationContext.prepareAppResourcesTask(): TaskProvider<AbstractPrepareAppResourcesTask> =
    project.tasks.named(
        "prepare${buildType.classifier.uppercaseFirstChar()}AppResources",
        AbstractPrepareAppResourcesTask::class.java,
    )

@Suppress("LongMethod", "CyclomaticComplexMethod")
internal fun JvmApplicationContext.configureGraalvmApplication() {
    val graalvm = app.graalvm
    val packagingConfig = app.toPackagingConfig()
    val hostTargetOs = currentTargetOs()
    val hostTargetArch = currentTargetArch()

    val graalvmDistribution = graalvm.toolchain.distribution.get()
    if (graalvmDistribution.isOracle) {
        project.logger.warn(
            "[graalvm] Using Oracle GraalVM instead of the default Community Edition. It is " +
                "governed by the GraalVM Free Terms and Conditions (GFTC), which permit production " +
                "and commercial use but only allow redistributing the Program \"provided that You " +
                "do not charge Your licensees any fees associated with such distribution or use\". " +
                "Nucleus copies GraalVM runtime libraries (libjvm, libawt, …) next to the packaged " +
                "executable, so review the GFTC before shipping a paid application. Revert with " +
                "graalvm { toolchain { distribution = GraalvmDistribution.COMMUNITY } }.",
        )
    }

    val graalvmHome: Provider<String>
    val graalvmJavaLauncher: Provider<JavaLauncher>
    if (graalvm.toolchain.autoDownload.get()) {
        graalvmHome =
            project.providers.of(GraalvmToolchainValueSource::class.java) { spec ->
                spec.parameters.distribution.set(graalvmDistribution)
                spec.parameters.version.set(
                    graalvm.toolchain.version.orNull
                        ?: graalvm.toolchain.channel
                            .get()
                            .defaultVersion,
                )
                spec.parameters.macosIntelFallback.set(graalvm.toolchain.macosIntelFallback.get())
                spec.parameters.installBaseDir.set(
                    (
                        graalvm.toolchain.installDir.orNull
                            ?.asFile
                            ?: project.gradle.gradleUserHomeDir.resolve("nucleus/graalvm")
                    ).absolutePath,
                )
            }
        val objects = project.objects
        graalvmJavaLauncher =
            graalvmHome.map { home ->
                ExternalJavaLauncher(
                    javaBinary = File(javaExecutable(home)),
                    javaHome = File(home),
                    objects = objects,
                )
            }
    } else {
        val javaToolchains = project.extensions.getByType(JavaToolchainService::class.java)
        val graalvmLauncher =
            javaToolchains.launcherFor { spec ->
                spec.languageVersion.set(JavaLanguageVersion.of(graalvm.javaLanguageVersion.get()))
                if (graalvm.jvmVendor.isPresent) {
                    spec.vendor.set(graalvm.jvmVendor)
                }
            }
        graalvmHome =
            graalvmLauncher.map { launcher ->
                launcher.metadata.installationPath.asFile.absolutePath
            }
        graalvmJavaLauncher = graalvmLauncher
    }

    val nativeImageConfigDir = graalvm.nativeImageConfigBaseDir
    val defaultConfigDir =
        project.layout.projectDirectory
            .dir("graalvm")
            .asFile
    val mainClassName = app.mainClass

    val pgoProfileFile: File =
        graalvm.pgo.profile.orNull?.asFile
            ?: project.layout.projectDirectory
                .file("graalvm/pgo/default.iprof")
                .asFile
    val pgoInstrumentTaskName = "run${buildType.classifier.uppercaseFirstChar()}WithPgoInstrument"
    val pgoMode: String =
        run {
            val instrumentRunRequested =
                project.gradle.startParameter.taskNames.any {
                    it.substringAfterLast(':').equals(pgoInstrumentTaskName, ignoreCase = true)
                }
            if (instrumentRunRequested) {
                "instrument"
            } else {
                NucleusProperties.graalvmPgoMode(project.providers).orNull ?: "auto"
            }
        }

    val quickBuildRunTaskName = "run${buildType.classifier.uppercaseFirstChar()}GraalvmNative"
    val quickBuildRequested =
        project.gradle.startParameter.taskNames.any {
            it.substringAfterLast(':').equals(quickBuildRunTaskName, ignoreCase = true)
        }

    val missingRegistrationModeName =
        NucleusProperties.graalvmMissingRegistration(project.providers).orNull
    val exactPackages =
        NucleusPackaging.resolveGraalvmExactReachabilityPackages(packagingConfig, mainClassName)

    val uberJarTaskName = "package${buildType.classifier.uppercaseFirstChar()}UberJarForCurrentOS"
    val packageUberJar = project.tasks.named(uberJarTaskName, Jar::class.java)

    val unpackNucleusNatives =
        tasks.register<AbstractUnpackNucleusNativesTask>(
            taskNameAction = "unpack",
            taskNameObject = "graalvmNucleusNatives",
        ) {
            uberJar.set(packageUberJar.flatMap { it.archiveFile })
            platformDir.set(nucleusNativeDir(currentOS, currentArch))
            droppedEntries.set(skikoEntriesDroppedFromImage(currentOS, graalvm.headless.get()))
            strippedJar.set(appTmpDir.map { it.file("graalvm/nucleus-natives/app.jar") })
            libsDir.set(appTmpDir.map { it.dir("graalvm/nucleus-natives/libs") })
        }

    // ── runWithNativeAgent ──

    val agentTempDir = appTmpDir.map { it.dir("graalvm/agentOutput") }

    tasks.register<JavaExec>(
        taskNameAction = "run",
        taskNameObject = "withNativeAgent",
    ) {
        description = "Run the app with the GraalVM native-image-agent to collect reflection metadata"

        mainClass.set(app.mainClass)
        javaLauncher.set(graalvmJavaLauncher)

        useAppRuntimeFiles { (runtimeJars, _) ->
            classpath = runtimeJars
        }

        val prepareAppResources = prepareAppResourcesTask()
        dependsOn(prepareAppResources)

        jvmArgs =
            NucleusPackaging.graalvmAgentJvmArgs(
                config = packagingConfig,
                appResourcesDir = prepareAppResources.get().destinationDir.get().asFile,
                agentOutputDir = agentTempDir.get().asFile,
                fallbackAppName = project.name,
                targetOs = hostTargetOs,
            )
        args = app.args

        val resolvedTargetDir: File =
            if (nativeImageConfigDir.isPresent) {
                nativeImageConfigDir.get().asFile
            } else {
                defaultConfigDir
            }
        val resolvedAgentDir: File = agentTempDir.get().asFile
        val resolvedMainClass: String? = mainClassName
        val resolvedRepoDirsFile: File = appTmpDir.get().file("graalvm/metadataRepoDirs.txt").asFile
        val resolvedStaticDir: File = appTmpDir.get().dir("graalvm/staticAnalysis").asFile
        val resolvedLibraryMetadataDir: File = appTmpDir.get().dir("graalvm/libraryMetadata").asFile

        doLast {
            val extraDirs =
                buildList {
                    if (resolvedRepoDirsFile.exists()) {
                        resolvedRepoDirsFile
                            .readLines()
                            .filter { it.isNotBlank() }
                            .mapTo(this, ::File)
                    }
                    if (resolvedStaticDir.isDirectory) add(resolvedStaticDir)
                    if (resolvedLibraryMetadataDir.isDirectory) add(resolvedLibraryMetadataDir)
                }
            NucleusPackaging.mergeAndDeduplicateGraalvmAgentMetadata(
                request =
                    GraalvmAgentMergeRequest(
                        agentOutputDir = resolvedAgentDir,
                        targetDir = resolvedTargetDir,
                        runtimeClasspath = classpath.files.toList(),
                        targetOs = hostTargetOs,
                        mainClass = resolvedMainClass,
                        extraMetadataDirs = extraDirs,
                    ),
                services = logger.asPackagingServices(),
            )
        }
    }

    // ── Platform-specific pre-compile tasks ──

    val nativeCompileDir = appTmpDir.map { it.dir("graalvm/nativeCompile") }
    val imageName = graalvm.imageName.orElse(packageNameProvider)
    val binaryName = imageName.map { executableName(it) }

    val compileStubs =
        if (currentOS == OS.MacOS) {
            tasks.register<AbstractCompileGraalvmStubsTask>(
                taskNameAction = "compile",
                taskNameObject = "graalvmStubs",
            ) {
                description = "Compile C stubs for symbols referenced by AWT flat-namespace dylibs"
                cStubsSrc.set(graalvm.macOS.cStubsSrc)
                outputObjFile.set(appTmpDir.map { it.file("graalvm/cursor_stub.o") })
            }
        } else {
            null
        }

    val unpackDefaultResources =
        project.tasks.named(
            "unpackDefaultComposeDesktopJvmApplicationResources",
            AbstractUnpackDefaultApplicationResourcesTask::class.java,
        )

    val generateWindowsResources =
        if (currentOS == OS.Windows) {
            val winDisplayName =
                provider {
                    app.nativeDistributions.appName
                        ?: app.nativeDistributions.packageName
                        ?: packageNameProvider.get()
                }
            tasks.register<AbstractGenerateGraalvmWindowsResourcesTask>(
                taskNameAction = "generate",
                taskNameObject = "graalvmWindowsResources",
            ) {
                dependsOn(unpackDefaultResources)
                description =
                    "Generate and compile Windows resource file (.rc -> .res) for native image icon and version info"
                packageName.set(packageNameProvider)
                packageVersion.set(packageVersionFor(TargetFormat.Exe))
                copyright.set(provider { app.nativeDistributions.copyright.orEmpty() })
                displayName.set(winDisplayName)
                this.imageName.set(imageName)
                iconFile.set(
                    app.nativeDistributions.windows.iconFile
                        .orElse(unpackDefaultResources.flatMap { it.resources.windowsIcon }),
                )
                targetArch.set(hostTargetArch)
                outputResFile.set(appTmpDir.map { it.file("graalvm/icon.res") })
            }
        } else {
            null
        }

    // ── Metadata tasks (L1 / L2 / L3 / Static / Resources / Cleanup) ──

    val platformMetadataDir = appTmpDir.map { it.dir("graalvm/platformMetadata") }
    val generatePlatformMetadata =
        tasks.register<AbstractGenerateGraalvmPlatformMetadataTask>(
            taskNameAction = "generate",
            taskNameObject = "graalvmPlatformMetadata",
        ) {
            description = "Generate platform-specific GraalVM metadata for AWT/Java2D and main class"
            headless.set(graalvm.headless)
            mainClass.set(mainClassName.orEmpty())
            targetOs.set(hostTargetOs)
            outputDir.set(platformMetadataDir)
        }

    val metadataRepoDirsFile = appTmpDir.map { it.file("graalvm/metadataRepoDirs.txt") }
    val metadataRepoOutputDir = appTmpDir.map { it.dir("graalvm/metadataRepository") }
    val metadataZipDep =
        project.dependencies.create(
            "org.graalvm.buildtools:graalvm-reachability-metadata:" +
                "${graalvm.metadataRepository.version.get()}:repository@zip",
        )
    val metadataZipConfig =
        project.configurations
            .detachedConfiguration(metadataZipDep)
            .apply { isTransitive = false }

    val runtimeCfg =
        project.configurations.findByName("jvmRuntimeClasspath")
            ?: project.configurations.findByName("desktopRuntimeClasspath")
            ?: project.configurations.findByName("runtimeClasspath")

    val resolveReachabilityMetadata =
        project.tasks
            .register(
                "resolveGraalvmReachabilityMetadata",
                ResolveReachabilityMetadataTask::class.java,
            ).apply {
                configure { task ->
                    task.description =
                        "Resolve GraalVM reachability metadata from Oracle repository for runtime dependencies"
                    task.group = NUCLEUS_TASK_GROUP
                    task.repoEnabled.set(graalvm.metadataRepository.enabled)
                    task.repoVersion.set(graalvm.metadataRepository.version)
                    task.excludedModules.set(graalvm.metadataRepository.excludedModules)
                    task.moduleToConfigVersion.set(graalvm.metadataRepository.moduleToConfigVersion)
                    task.outputDirsFile.set(metadataRepoDirsFile.map { it.asFile })
                    task.extractionDir.set(metadataRepoOutputDir.map { it.asFile })
                    task.metadataZipFiles.from(metadataZipConfig)
                    if (runtimeCfg != null) {
                        task.runtimeClasspath.from(runtimeCfg)
                    }
                }
            }

    val staticMetadataDir = appTmpDir.map { it.dir("graalvm/staticAnalysis") }
    val analyzeStaticMetadata =
        project.tasks
            .register(
                "analyzeGraalvmStaticMetadata",
                AnalyzeStaticMetadataTask::class.java,
            ).apply {
                configure { task ->
                    task.description =
                        "Statically analyze bytecode to detect GraalVM reflection/JNI/resource metadata"
                    task.group = NUCLEUS_TASK_GROUP
                    task.outputDir.set(staticMetadataDir)
                    task.detectOrphanProjectClasses.set(graalvm.detectOrphanProjectClasses)
                    task.reflectionForProjectClasses.set(graalvm.reflectionForProjectClasses)
                    task.targetJavaVersion.set(graalvmJavaLauncher.map(::javaFeatureVersion))
                    if (runtimeCfg != null) {
                        task.runtimeClasspath.from(runtimeCfg)
                    }
                    wireProjectClassOutputs(task)
                }
            }

    val libraryMetadataDir = appTmpDir.map { it.dir("graalvm/libraryMetadata") }
    val filterLibraryMetadata =
        project.tasks
            .register(
                "filterGraalvmLibraryMetadata",
                FilterLibraryMetadataTask::class.java,
            ).apply {
                configure { task ->
                    task.description =
                        "Filter and merge per-library GraalVM metadata based on runtime classpath"
                    task.group = NUCLEUS_TASK_GROUP
                    task.outputDir.set(libraryMetadataDir)
                    task.headless.set(graalvm.headless)
                    task.targetJavaVersion.set(graalvmJavaLauncher.map(::javaFeatureVersion))
                    if (runtimeCfg != null) {
                        task.runtimeClasspath.from(runtimeCfg)
                    }
                }
            }

    val projectResourceMetadataDir = appTmpDir.map { it.dir("graalvm/projectResources") }
    val generateProjectResourceMetadata =
        if (graalvm.autoIncludeResources.get()) {
            val resolvedResourceDirs = collectProjectResourceDirs(runtimeCfg?.name)
            project.tasks
                .register(
                    "generateGraalvmProjectResourceMetadata",
                    GenerateProjectResourceMetadataTask::class.java,
                ).apply {
                    configure { task ->
                        task.description =
                            "Register the project's own resources for inclusion in the GraalVM native image"
                        task.group = NUCLEUS_TASK_GROUP
                        task.resourceDirs.from(resolvedResourceDirs)
                        task.dependsOn(Callable { collectNativeBuildTasks(runtimeCfg?.name) })
                        task.outputDir.set(projectResourceMetadataDir)
                    }
                }
        } else {
            null
        }

    project.tasks
        .register(
            "cleanupGraalvmMetadata",
            CleanupGraalvmMetadataTask::class.java,
        ).configure { task ->
            task.description =
                "Remove entries from manual reachability-metadata.json that are already managed by Nucleus " +
                    "(and report unresolvable types; remove with -Pnucleus.graalvm.cleanup.removeUnresolvable=true)"
            task.group = NUCLEUS_TASK_GROUP
            task.dependsOn(resolveReachabilityMetadata, analyzeStaticMetadata, filterLibraryMetadata)

            if (runtimeCfg != null) {
                task.runtimeClasspath.from(runtimeCfg)
            }
            task.targetJavaVersion.set(graalvmJavaLauncher.map(::javaFeatureVersion))
            task.metadataRepoDirsFile.set(project.layout.file(metadataRepoDirsFile.map { it.asFile }))
            task.staticAnalysisDir.from(staticMetadataDir, libraryMetadataDir)
            task.platformName.set(hostTargetOs.id)
            task.mainClass.set(mainClassName.orEmpty())
            task.configDir.set(
                if (nativeImageConfigDir.isPresent) nativeImageConfigDir.get().asFile else defaultConfigDir,
            )
            task.removeUnresolvable.set(NucleusProperties.graalvmCleanupRemoveUnresolvable(project.providers))
            task.dryRun.set(NucleusProperties.graalvmCleanupDryRun(project.providers))
            task.exactReachabilityPackages.set(exactPackages)
        }

    // ── nativeImageCompile ──

    fun registerNativeImageCompile(
        taskNameObject: String,
        taskDescription: String,
        uberJarFile: Provider<RegularFile>,
        compileDir: Provider<Directory>,
        extraClasspath: Provider<RegularFile>? = null,
        extraArgs: List<String> = emptyList(),
        extraDependency: TaskProvider<*>? = null,
    ): TaskProvider<Exec> =
        tasks.register<Exec>(
            taskNameAction = "nativeImage",
            taskNameObject = taskNameObject,
        ) {
            description = taskDescription

            dependsOn(unpackNucleusNatives)
            extraDependency?.let { dependsOn(it) }
            dependsOn(
                generatePlatformMetadata,
                resolveReachabilityMetadata,
                analyzeStaticMetadata,
                filterLibraryMetadata,
            )
            generateProjectResourceMetadata?.let { dependsOn(it) }
            compileStubs?.let { dependsOn(it) }
            generateWindowsResources?.let { dependsOn(it) }

            val outputDir = compileDir.get().asFile
            outputs.dir(outputDir)

            val nativeImageExe =
                graalvmHome.map { home ->
                    val binDir = File(home).resolve("bin")
                    if (currentOS == OS.Windows) {
                        val cmd = binDir.resolve("native-image.cmd")
                        if (cmd.exists()) cmd.absolutePath else binDir.resolve("native-image.exe").absolutePath
                    } else {
                        binDir.resolve("native-image").absolutePath
                    }
                }
            doFirst { executable = nativeImageExe.get() }

            if (currentOS == OS.MacOS) {
                environment("MACOSX_DEPLOYMENT_TARGET", graalvm.macOS.minimumSystemVersion.get())
            }

            val resolvedConfigDir =
                if (nativeImageConfigDir.isPresent) nativeImageConfigDir.get().asFile else defaultConfigDir
            val resolvedLibraryMetadataDir = libraryMetadataDir.get().asFile
            val resolvedPlatformMetadataDir = platformMetadataDir.get().asFile
            val resolvedStaticMetadataDir = staticMetadataDir.get().asFile
            val resolvedProjectResourceMetadataDir =
                if (generateProjectResourceMetadata != null) projectResourceMetadataDir.get().asFile else null
            val resolvedMetadataRepoDirsFile = metadataRepoDirsFile.get().asFile
            val resolvedMarch =
                (
                    graalvm.march.orNull ?: if (currentOS == OS.MacOS && currentArch == Arch.Arm64) {
                        NativeImageMarch.NATIVE
                    } else {
                        NativeImageMarch.COMPATIBILITY
                    }
                ).flag
            val resolvedQuickBuild = quickBuildRequested
            val resolvedOptimizationFlag =
                if (resolvedQuickBuild) "-Ob" else graalvm.optimization.orNull?.flag
            val resolvedImageName = imageName.get()
            val resolvedUberJar = uberJarFile.get().asFile
            val resolvedExtraClasspath = extraClasspath?.get()?.asFile
            val resolvedStubObjFile = compileStubs?.flatMap { it.outputObjFile }?.get()?.asFile
            val resolvedResFile = generateWindowsResources?.flatMap { it.outputResFile }?.get()?.asFile

            inputs.file(uberJarFile)
            extraClasspath?.let { inputs.file(it).withPropertyName("extraClasspath") }
            if (extraArgs.isNotEmpty()) inputs.property("extraArgs", extraArgs)
            inputs.files(project.fileTree(resolvedConfigDir)).withPropertyName("nativeImageConfigDir")
            inputs.dir(filterLibraryMetadata.flatMap { it.outputDir }).withPropertyName("libraryMetadataDir")
            inputs.dir(generatePlatformMetadata.flatMap { it.outputDir }).withPropertyName("platformMetadataDir")
            inputs.dir(analyzeStaticMetadata.flatMap { it.outputDir }).withPropertyName("staticMetadataDir")
            generateProjectResourceMetadata?.let { producer ->
                inputs.dir(producer.flatMap { it.outputDir }).withPropertyName("projectResourceMetadataDir")
            }
            inputs.files(project.layout.files(metadataRepoDirsFile)).withPropertyName("metadataRepoDirsFile")
            inputs
                .files(metadataRepoOutputDir.map { project.fileTree(it.asFile) })
                .withPropertyName("metadataRepositoryDir")
            resolvedStubObjFile?.let { inputs.files(project.layout.files(it)).withPropertyName("cursorStubObj") }
            resolvedResFile?.let { inputs.files(project.layout.files(it)).withPropertyName("windowsIconRes") }
            inputs.files(project.files(pgoProfileFile)).withPropertyName("pgoProfile")
            inputs.property("quickBuild", resolvedQuickBuild)
            inputs.property("optimization", resolvedOptimizationFlag.orEmpty())
            inputs.property("advancedObfuscation", graalvm.advancedObfuscation.get())
            inputs.property(
                "exactReachabilityMetadata",
                if (resolvedQuickBuild) exactPackages.joinToString(",") else "off",
            )
            inputs.property("maxHeapSize", graalvm.maxHeapSize.orNull.orEmpty())
            inputs.property("maxHeapSizePercent", graalvm.maxHeapSizePercent.get())
            inputs.property("garbageCollector", graalvm.garbageCollector.orNull?.name.orEmpty())
            inputs.property("march", resolvedMarch)
            inputs.property("allCharsets", graalvm.allCharsets.get())
            inputs.property("mlProfileInference", graalvm.mlProfileInference.get())
            inputs.property("buildArgs", graalvm.buildArgs.get())
            inputs.property("pgoMode", pgoMode)
            inputs.property("pgoEnabled", graalvm.pgo.enabled.get())
            inputs.property("imageName", resolvedImageName)
            inputs.property("headless", graalvm.headless.get())
            if (currentOS == OS.MacOS) {
                inputs.property("macOsMinVersion", graalvm.macOS.minimumSystemVersion.get())
            }

            doFirst {
                outputDir.mkdirs()
                val resolvedConfigDirs =
                    buildList {
                        if (resolvedConfigDir.exists()) add(resolvedConfigDir)
                        add(resolvedLibraryMetadataDir)
                        add(resolvedPlatformMetadataDir)
                        if (resolvedStaticMetadataDir.exists()) add(resolvedStaticMetadataDir)
                        if (resolvedProjectResourceMetadataDir != null && resolvedProjectResourceMetadataDir.exists()) {
                            add(resolvedProjectResourceMetadataDir)
                        }
                        if (resolvedMetadataRepoDirsFile.exists()) {
                            resolvedMetadataRepoDirsFile
                                .readLines()
                                .filter { it.isNotBlank() }
                                .mapTo(this, ::File)
                        }
                    }
                val builtArgs =
                    NucleusPackaging.buildGraalvmNativeImageArgs(
                        config = packagingConfig,
                        request =
                            GraalvmCompileArgsRequest(
                                uberJar = resolvedUberJar,
                                outputBinary = File(outputDir, resolvedImageName),
                                graalvmHome = File(graalvmHome.get()),
                                configDirs = resolvedConfigDirs,
                                extraClasspath = resolvedExtraClasspath,
                                mainClass = mainClassName,
                                quickBuild = resolvedQuickBuild,
                                pgoMode = pgoMode,
                                pgoProfile = pgoProfileFile,
                                macOsStubObjFile = resolvedStubObjFile,
                                windowsResFile = resolvedResFile,
                                missingRegistrationMode = missingRegistrationModeName,
                                extraArgs = extraArgs,
                                includeNoFallback = false,
                                targetOs = hostTargetOs,
                                targetArch = hostTargetArch,
                            ),
                        services = logger.asPackagingServices(),
                    )
                val argFile = File(outputDir, "native-image-args.txt")
                args = NucleusPackaging.formatGraalvmNativeImageCommandArgs(builtArgs, argFile, hostTargetOs)
            }
        }

    val nativeImageCompile =
        registerNativeImageCompile(
            taskNameObject = "compile",
            taskDescription = "Compile the application into a GraalVM native image",
            uberJarFile = unpackNucleusNatives.flatMap { it.strippedJar },
            compileDir = nativeCompileDir,
        )

    // ── Platform distributable staging (macOS / Windows / Linux) ──

    val prepareAppResources = prepareAppResourcesTask()
    val packageGraalvmNative =
        tasks.register<AbstractPackageGraalvmDistributableTask>(
            taskNameAction = "package",
            taskNameObject = "graalvmNative",
        ) {
            description = "Build native image and package distributable for the current OS"
            dependsOn(nativeImageCompile, packageUberJar, unpackNucleusNatives, prepareAppResources)

            compiledBinary.set(nativeCompileDir.zip(binaryName) { dir, bin -> dir.file(bin) })
            uberJar.set(packageUberJar.flatMap { it.archiveFile })
            unpackedNativesDir.set(unpackNucleusNatives.flatMap { it.libsDir })
            appResourcesDir.set(prepareAppResources.flatMap { it.destinationDir })
            this.graalvmHome.set(graalvmHome)
            fallbackAppName.set(project.name)
            packageName.set(resolvedPackageNameProvider())
            appName.set(app.nativeDistributions.appName)
            this.imageName.set(imageName)
            packageVersion.set(packageVersionFor(TargetFormat.RawAppImage))
            copyright.set(app.nativeDistributions.copyright)
            headless.set(graalvm.headless)
            targetOs.set(hostTargetOs)
            targetArch.set(hostTargetArch)

            val mac = app.nativeDistributions.macOS
            macBundleName.set(resolvedMacBundleNameProvider())
            macPackageName.set(mac.packageName)
            macBuildVersion.set(mac.packageBuildVersion)
            macBundleId.set(mac.bundleID)
            macMinimumSystemVersion.set(graalvm.macOS.minimumSystemVersion)
            macSdkVersion.set(graalvm.macOS.macOsSdkVersion)
            macExtraPlistKeysRawXml.set(mac.infoPlistSettings.extraKeysRawXml)
            mac.infoPlistSettings.localizationsDir?.takeIf { it.isDirectory }?.let {
                macInfoPlistLocalizationsDir.set(it)
            }
            macInfoPlistLocalizedStrings.set(packagingConfig.nativeDistributions.macOS.infoPlistLocalizedStrings)
            val associations = mac.fileAssociations.toList()
            macFileAssociations.set(associations)
            fileAssociationIconFiles.from(associations.mapNotNull { it.iconFile?.takeIf(File::exists) })
            urlProtocols.set(app.nativeDistributions.protocols.toList())
            if (currentOS == OS.MacOS) {
                dependsOn(unpackDefaultResources)
                macIconFile.set(mac.iconFile.orElse(unpackDefaultResources.flatMap { it.resources.macIcon }))
                val extensions = macAppExtensionsWithWidgets()
                macAppExtensions.set(extensions)
                macAppExtensionFiles.from(
                    mac.appExtensions.extensions.flatMap {
                        listOfNotNull(it.appex, it.entitlements, it.provisioningProfile)
                    },
                )
                macWidgetsExtension()?.let { widgets ->
                    dependsOn(widgets.task)
                    macAppExtensionFiles.from(widgets.task)
                }
            }

            windowsBundleCRuntime.set(graalvm.windows.bundleCRuntime)
            windowsDlls.set(graalvm.windows.dlls)
            windowsCrtSourceDir.set(graalvm.windows.sourceDir)
            outputRootDir.set(graalvmOutputDir)
        }

    // ── Sandboxed (Mac App Store) variant ──

    val createSandboxedGraalvmApp =
        if (currentOS == OS.MacOS && hasMacAppStoreFormat()) {
            registerSandboxedMacGraalvmApp(
                graalvm,
                unpackNucleusNatives,
                unpackDefaultResources,
                packageGraalvmNative,
                imageName,
                ::registerNativeImageCompile,
            )
        } else {
            null
        }

    // ── Run the native image ──

    val packagedBinaryFile =
        when (currentOS) {
            OS.MacOS -> {
                graalvmOutputDir.map {
                    it.dir("${resolvedMacBundleNameProvider().get()}.app/Contents/MacOS").file(imageName.get())
                }
            }
            OS.Windows -> {
                graalvmOutputDir.map {
                    it.dir(resolvedPackageNameProvider().get()).file(binaryName.get())
                }
            }
            OS.Linux -> {
                graalvmOutputDir.map {
                    it.dir(resolvedPackageNameProvider().get()).file(imageName.get())
                }
            }
        }

    tasks.register<DefaultTask>(
        taskNameAction = "create",
        taskNameObject = "graalvmNativeDistributable",
    ) {
        description = "Create the GraalVM native app distributable (self-contained folder) for the current OS"
        dependsOn(packageGraalvmNative)
    }

    tasks.register<DefaultTask>(
        taskNameAction = "package",
        taskNameObject = "graalvmNativeDistributionForCurrentOS",
    ) {
        description = "Package the GraalVM native app distribution for the current OS"
        dependsOn(packageGraalvmNative)
    }

    tasks.register<Exec>(
        taskNameAction = "run",
        taskNameObject = "graalvmNativeDistributable",
    ) {
        description = "Build and run the GraalVM native app distributable (configured optimization, full packaging)"
        dependsOn(packageGraalvmNative)
        executable = packagedBinaryFile.get().asFile.absolutePath
        args = app.args
    }

    tasks.register<Exec>(
        taskNameAction = "run",
        taskNameObject = "graalvmNative",
    ) {
        description =
            "Build and run the GraalVM native image in quick-build mode (-Ob) for fast dev iteration " +
                "(exact reachability metadata scoped to the app packages)"
        dependsOn(packageGraalvmNative)
        executable = packagedBinaryFile.get().asFile.absolutePath
        val exactRuntimeArgs =
            NucleusPackaging.graalvmExactRuntimeArgs(
                config = packagingConfig,
                mainClass = mainClassName,
                missingRegistrationMode = missingRegistrationModeName,
            )
        args = exactRuntimeArgs + app.args
    }

    if (graalvmDistribution.isOracle) {
        tasks.register<Exec>(
            taskNameAction = "run",
            taskNameObject = "withPgoInstrument",
        ) {
            description = "Build and run an instrumented native image to record a PGO profile"
            dependsOn(packageGraalvmNative)
            executable = packagedBinaryFile.get().asFile.absolutePath
            args = listOf("-XX:ProfilesDumpFile=${pgoProfileFile.absolutePath}") + app.args

            val resolvedInstrumenting = pgoMode == "instrument"
            val resolvedProfile = pgoProfileFile
            val resolvedTaskName = pgoInstrumentTaskName
            doFirst {
                check(resolvedInstrumenting) {
                    "The native image was not built with PGO instrumentation. Invoke the task by its " +
                        "full name (./gradlew $resolvedTaskName) or pass " +
                        "-P${NucleusProperties.GRAALVM_PGO_MODE}=instrument."
                }
                resolvedProfile.parentFile.mkdirs()
            }
            doLast {
                logger.lifecycle("PGO profile recorded to: $resolvedProfile")
                logger.lifecycle(
                    "Subsequent native image builds apply it automatically (--pgo). " +
                        "Delete the file or pass -P${NucleusProperties.GRAALVM_PGO_MODE}=off to opt out.",
                )
            }
        }
    }

    // ── Electron-builder integration ──

    configureGraalvmElectronBuilderPackaging(
        packageGraalvmNative,
        unpackDefaultResources,
        imageName,
        createSandboxedGraalvmApp,
    )
}

/** A macOS App Store PKG among the target formats: the one sandboxed format the GraalVM pipeline builds. */
private fun JvmApplicationContext.hasMacAppStoreFormat(): Boolean =
    app.nativeDistributions.targetFormats.any {
        app.nativeDistributions.isSandboxed(it) && it.isCompatibleWith(OS.MacOS)
    }

/** Registers a native-image compile task; see `registerNativeImageCompile` in [configureGraalvmApplication]. */
private typealias NativeImageCompileRegistration = (
    taskNameObject: String,
    taskDescription: String,
    uberJarFile: Provider<RegularFile>,
    compileDir: Provider<Directory>,
    extraClasspath: Provider<RegularFile>?,
    extraArgs: List<String>,
    extraDependency: TaskProvider<*>?,
) -> TaskProvider<Exec>

private val JvmApplicationContext.sandboxedGraalvmOutputDir: Provider<Directory>
    get() = app.nativeDistributions.outputBaseDir.map { it.dir("$appDirName/graalvm-app-sandboxed") }

@Suppress("LongParameterList")
private fun JvmApplicationContext.registerSandboxedMacGraalvmApp(
    graalvm: GraalvmSettings,
    unpackNucleusNatives: TaskProvider<AbstractUnpackNucleusNativesTask>,
    unpackDefaultResources: TaskProvider<AbstractUnpackDefaultApplicationResourcesTask>,
    packageGraalvmNative: TaskProvider<out DefaultTask>,
    imageName: Provider<String>,
    registerNativeImageCompile: NativeImageCompileRegistration,
): TaskProvider<AbstractAssembleSandboxedGraalvmMacAppTask> {
    val sandboxedJar = unpackNucleusNatives.flatMap { it.strippedJar }
    val stripNativeLibs =
        tasks.register<AbstractStripNativeLibsFromJarsTask>(
            taskNameAction = "strip",
            taskNameObject = "graalvmNativeLibsForSandboxing",
        ) {
            inputJars.from(sandboxedJar)
            mainJarName.set(sandboxedJar.map { it.asFile.name })
            outputDir.set(appTmpDir.map { it.dir("graalvm/sandboxed/rewritten-jars") })
            manifestOutputDir.set(appTmpDir.map { it.dir("graalvm/sandboxed/manifest") })
            keepNativeLibsInJar.set(emptySet())
            val kept = app.nativeDistributions.sandboxing.keepNativeLibsInJars
            if (kept.isNotEmpty()) {
                logger.warn(
                    "sandboxing.keepNativeLibsInJars ({}) does not apply to the GraalVM native image: it is " +
                        "compiled from a single uber JAR, so every native library is redirected to " +
                        "Contents/Frameworks.",
                    kept.joinToString(),
                )
            }
        }
    val compileJarsDir = appTmpDir.map { it.dir("graalvm/sandboxed/compile-jars") }
    val stageSandboxedJars =
        tasks.register<Sync>(
            taskNameAction = "stage",
            taskNameObject = "graalvmSandboxedJars",
        ) {
            from(stripNativeLibs.flatMap { it.outputDir }) {
                it.include("*.jar")
                it.exclude(SandboxMarkers.SHIM_JAR_NAME)
                it.rename { "app.jar" }
            }
            from(stripNativeLibs.flatMap { it.outputDir }) {
                it.include(SandboxMarkers.SHIM_JAR_NAME)
            }
            into(compileJarsDir)
        }
    val extractNativeLibs =
        tasks.register<AbstractExtractNativeLibsTask>(
            taskNameAction = "extract",
            taskNameObject = "graalvmNativeLibsForSandboxing",
        ) {
            inputJars.from(sandboxedJar)
            targetOs.set("macos")
            targetArch.set(if (currentArch == Arch.Arm64) "arm64" else "x64")
            outputDir.set(appTmpDir.map { it.dir("graalvm/sandboxed/native-libs") })
        }

    val sandboxedCompileDir = appTmpDir.map { it.dir("graalvm/nativeCompileSandboxed") }
    val compileSandboxed =
        registerNativeImageCompile(
            "compileSandboxed",
            "Compile the sandboxed (Mac App Store) GraalVM native image",
            compileJarsDir.map { it.file("app.jar") },
            sandboxedCompileDir,
            compileJarsDir.map { it.file(SandboxMarkers.SHIM_JAR_NAME) },
            listOf("-R:-EnableSignalHandling"),
            stageSandboxedJars,
        )

    val mac = app.nativeDistributions.macOS
    val assemble =
        tasks.register<AbstractAssembleSandboxedGraalvmMacAppTask>(
            taskNameAction = "create",
            taskNameObject = "sandboxedGraalvmNativeDistributable",
        ) {
            description = "Create the sandboxed (Mac App Store) GraalVM native app distributable"
            dependsOn(packageGraalvmNative, compileSandboxed, extractNativeLibs, stripNativeLibs)
            regularAppRoot.set(graalvmOutputDir)
            bundleName.set(resolvedMacBundleNameProvider().map { "$it.app" })
            executableName.set(imageName)
            sandboxedBinary.set(sandboxedCompileDir.zip(imageName) { dir, name -> dir.file(name) })
            nativeLibsDir.set(extractNativeLibs.flatMap { it.outputDir })
            sandboxManifest.set(stripNativeLibs.flatMap { it.manifestOutputDir.file(SandboxMarkers.MANIFEST_FILENAME) })
            entitlementsFile.set(
                mac.entitlementsFile.orElse(unpackDefaultResources.flatMap { it.resources.defaultSandboxEntitlements }),
            )
            provisioningProfile.set(mac.provisioningProfile)
            minimumSystemVersion.set(graalvm.macOS.minimumSystemVersion)
            sdkVersion.set(graalvm.macOS.macOsSdkVersion)
            destinationDir.set(sandboxedGraalvmOutputDir)
        }

    tasks.register<Exec>(
        taskNameAction = "run",
        taskNameObject = "sandboxedGraalvmNativeDistributable",
    ) {
        description = "Build and run the sandboxed (Mac App Store) GraalVM native app"
        dependsOn(assemble)
        val binary =
            sandboxedGraalvmOutputDir.map {
                it.file("${resolvedMacBundleNameProvider().get()}.app/Contents/MacOS/${imageName.get()}")
            }
        executable = binary.get().asFile.absolutePath
        args = app.args
    }
    return assemble
}

// ═══════════════════════════════════════════════════════════════════
// Electron-builder integration
// ═══════════════════════════════════════════════════════════════════

private fun JvmApplicationContext.configureGraalvmElectronBuilderPackaging(
    packageGraalvmNative: TaskProvider<out DefaultTask>,
    unpackDefaultResources: TaskProvider<AbstractUnpackDefaultApplicationResourcesTask>,
    imageName: Provider<String>,
    sandboxedMacApp: TaskProvider<AbstractAssembleSandboxedGraalvmMacAppTask>?,
) {
    val formats = app.nativeDistributions.targetFormats
    val ebFormats =
        formats.filter { it.backend == PackagingBackend.ELECTRON_BUILDER && !app.nativeDistributions.isSandboxed(it) }
    val macStoreFormats =
        if (sandboxedMacApp != null) {
            formats.filter { app.nativeDistributions.isSandboxed(it) && it.isCompatibleWith(OS.MacOS) }
        } else {
            emptyList()
        }

    val droppedStoreFormats =
        formats.filter {
            app.nativeDistributions.isSandboxed(it) && it.isCompatibleWithCurrentOS && it !in macStoreFormats
        }
    if (droppedStoreFormats.isNotEmpty()) {
        project.logger.info(
            "GraalVM native image builds no sandboxed package but the Mac App Store PKG, so no " +
                "packageGraalvm task is registered for ${droppedStoreFormats.joinToString { it.name }}; " +
                "the JVM package task still builds it.",
        )
    }

    fun registerPackage(
        targetFormat: TargetFormat,
        appRoot: Provider<Directory>,
        appTask: TaskProvider<out DefaultTask>,
        sandboxed: Boolean,
    ) {
        val packageFormat =
            tasks.register<AbstractElectronBuilderPackageTask>(
                taskNameAction = "packageGraalvm",
                taskNameObject = targetFormat.name,
                args = listOf(targetFormat),
            ) {
                enabled = targetFormat.isCompatibleWithCurrentOS
                dependsOn(appTask, unpackDefaultResources)

                appImageRoot.set(appRoot)
                destinationDir.set(
                    app.nativeDistributions.outputBaseDir.map {
                        it.dir("$appDirName/graalvm-${targetFormat.outputDirName}")
                    },
                )
                packageName.set(resolvedPackageNameProvider())
                macBundleName.set(resolvedMacBundleNameProvider())
                packageVersion.set(packageVersionFor(targetFormat))

                configureGraalvmPlatformPackageSettings(this, targetFormat, unpackDefaultResources, sandboxed)

                executableName.set(imageName)
                runtimeAppId.set(resolvedAppIdProvider())
                configureFlathubMetadata(this, targetFormat)
                customNodePath.set(NucleusProperties.electronBuilderNodePath(project.providers))
                configureNodeJs(project, app.nativeDistributions.nodejs)
                publishMode.set(NucleusProperties.electronBuilderPublishMode(project.providers))
                linuxAfterInstall.set(app.nativeDistributions.linux.afterInstall)
                linuxAfterRemove.set(app.nativeDistributions.linux.afterRemove)
                linuxBeforeInstall.set(app.nativeDistributions.linux.beforeInstall)
                linuxBeforeRemove.set(app.nativeDistributions.linux.beforeRemove)
                distributions = app.nativeDistributions
            }

        if (targetFormat.isCompatibleWith(OS.MacOS)) {
            tasks.register<AbstractNotarizationTask>(
                taskNameAction = "notarizeGraalvm",
                taskNameObject = targetFormat.name,
                args = listOf(targetFormat),
            ) {
                dependsOn(packageFormat)
                inputDir.set(packageFormat.flatMap { it.destinationDir })
                configureCommonNotarizationSettings(this)
            }
        }
    }

    for (targetFormat in ebFormats) {
        registerPackage(targetFormat, graalvmOutputDir, packageGraalvmNative, sandboxed = false)
    }
    if (sandboxedMacApp != null) {
        for (targetFormat in macStoreFormats) {
            registerPackage(targetFormat, sandboxedGraalvmOutputDir, sandboxedMacApp, sandboxed = true)
        }
    }
}

/** Wires the icons, entitlements and signing settings of the current OS into an electron-builder [task]. */
private fun JvmApplicationContext.configureGraalvmPlatformPackageSettings(
    task: AbstractElectronBuilderPackageTask,
    targetFormat: TargetFormat,
    unpackDefaultResources: TaskProvider<AbstractUnpackDefaultApplicationResourcesTask>,
    sandboxed: Boolean,
) {
    when (currentOS) {
        OS.Linux -> {
            task.linuxIconFile.set(
                app.nativeDistributions.linux.iconFile
                    .orElse(unpackDefaultResources.flatMap { it.resources.linuxIcon }),
            )
            val startupWMClass =
                app.nativeDistributions.linux.startupWMClass
                    ?.takeIf { it.isNotBlank() }
                    ?: app.mainClass?.replace('.', '-')
            if (startupWMClass != null) {
                task.startupWMClass.set(startupWMClass)
            }
        }
        OS.Windows -> {
            task.windowsIconFile.set(
                app.nativeDistributions.windows.iconFile
                    .orElse(unpackDefaultResources.flatMap { it.resources.windowsIcon }),
            )
            if (targetFormat == TargetFormat.AppX) {
                val appx = app.nativeDistributions.windows.appx
                task.appxStoreLogo.set(appx.storeLogo)
                task.appxSquare44x44Logo.set(appx.square44x44Logo)
                task.appxSquare150x150Logo.set(appx.square150x150Logo)
                task.appxWide310x150Logo.set(appx.wide310x150Logo)
                task.linuxIconFile.set(
                    app.nativeDistributions.linux.iconFile
                        .orElse(unpackDefaultResources.flatMap { it.resources.linuxIcon }),
                )
            }
        }
        OS.MacOS -> {
            val mac = app.nativeDistributions.macOS
            task.nonValidatedMacSigningSettings = mac.signing
            task.nonValidatedMacBundleID.set(mac.bundleID)
            task.macAppStore.set(sandboxed)
            if (targetFormat == TargetFormat.Pkg) {
                task.macPkgPreInstall.set(mac.pkg.preInstall)
                task.macPkgPostInstall.set(mac.pkg.postInstall)
            }
            val defaultEntitlements =
                unpackDefaultResources.flatMap {
                    if (sandboxed) it.resources.defaultSandboxEntitlements else it.resources.defaultEntitlements
                }
            task.macEntitlementsFile.set(mac.entitlementsFile.orElse(defaultEntitlements))
            task.macRuntimeEntitlementsFile.set(mac.runtimeEntitlementsFile.orElse(defaultEntitlements))
            task.macProvisioningProfile.set(mac.provisioningProfile)
            task.macAppLinkHosts.set(provider { app.nativeDistributions.appLinkHosts })
            task.macAppExtensions.set(macAppExtensionsWithWidgets())
            task.macAppExtensionFiles.from(
                mac.appExtensions.extensions.flatMap {
                    listOfNotNull(it.appex, it.entitlements, it.provisioningProfile)
                },
            )
            macWidgetsExtension()?.let { task.macAppExtensionFiles.from(it.task) }
        }
    }
}

// ═══════════════════════════════════════════════════════════════════
// Project resource & class discovery (Gradle wiring)
// ═══════════════════════════════════════════════════════════════════

private fun JvmApplicationContext.collectProjectResourceProjects(runtimeConfigName: String?): Set<Project> {
    val projects = linkedSetOf(project)

    fun visit(
        owner: Project,
        configNames: List<String>,
    ) {
        configNames
            .mapNotNull { owner.configurations.findByName(it) }
            .flatMap { it.allDependencies.withType(ProjectDependency::class.java) }
            .forEach { dep ->
                val dependency = runCatching { owner.project(dep.path) }.getOrNull() ?: return@forEach
                if (projects.add(dependency)) visit(dependency, jvmRuntimeConfigurationNames(dependency))
            }
    }
    visit(project, listOfNotNull(runtimeConfigName))
    return projects
}

private fun jvmRuntimeConfigurationNames(p: Project): List<String> {
    val multiplatform =
        runCatching {
            p.mppExtOrNull
                ?.targets
                ?.filter { it.platformType == KotlinPlatformType.jvm }
                ?.mapNotNull { it.compilations.findByName("main")?.runtimeDependencyConfigurationName }
        }.getOrNull()
    return multiplatform?.takeIf { it.isNotEmpty() } ?: listOf("runtimeClasspath")
}

private fun JvmApplicationContext.collectProjectResourceDirs(runtimeConfigName: String?): List<FileCollection> =
    listOf(
        project.files(
            Callable { collectProjectResourceProjects(runtimeConfigName).flatMap { resourceSrcDirsOf(it) } },
        ),
    )

private fun JvmApplicationContext.collectNativeBuildTasks(runtimeConfigName: String?): List<Any> =
    collectProjectResourceProjects(runtimeConfigName).flatMap(::buildNativeTasksOf)

internal fun buildNativeTasksOf(p: Project): List<TaskProvider<Task>> =
    p.tasks.names.filter { it.startsWith("buildNative") }.map(p.tasks::named)

private fun JvmApplicationContext.wireProjectClassOutputs(task: AnalyzeStaticMetadataTask) {
    val provider = app.jvmApplicationRuntimeFilesProvider
    val classDirs: FileCollection
    val taskDeps: Array<Any>
    if (provider != null) {
        classDirs = provider.projectClassDirs(project)
        taskDeps = provider.projectClassTaskDependencies(project)
    } else {
        classDirs = project.files(discoverProjectClassDirCollections(project))
        taskDeps = discoverProjectClassTaskDependencies(project)
    }
    task.runtimeClasspath.from(classDirs)
    task.projectClassDirs.from(classDirs)
    if (taskDeps.isNotEmpty()) {
        task.dependsOn(taskDeps.asList())
    }
}

internal fun discoverProjectClassDirCollections(project: Project): List<FileCollection> {
    val collections = mutableListOf<FileCollection>()

    runCatching {
        project.mppExtOrNull
            ?.targets
            ?.filter { it.platformType == KotlinPlatformType.jvm }
            ?.forEach { target ->
                target.compilations.findByName("main")?.output?.classesDirs?.let(collections::add)
            }
    }

    runCatching {
        project.kotlinJvmExtOrNull
            ?.target
            ?.compilations
            ?.findByName("main")
            ?.output
            ?.classesDirs
            ?.let(collections::add)
    }

    runCatching {
        project.extensions
            .findByType(JavaPluginExtension::class.java)
            ?.sourceSets
            ?.findByName("main")
            ?.output
            ?.classesDirs
            ?.let(collections::add)
    }

    return collections
}

internal fun discoverProjectClassTaskDependencies(project: Project): Array<Any> {
    val deps = mutableListOf<Any>()

    runCatching {
        project.mppExtOrNull
            ?.targets
            ?.filter { it.platformType == KotlinPlatformType.jvm }
            ?.forEach { target ->
                target.compilations.findByName("main")?.compileAllTaskName?.let(deps::add)
            }
    }

    runCatching {
        project.kotlinJvmExtOrNull
            ?.target
            ?.compilations
            ?.findByName("main")
            ?.compileAllTaskName
            ?.let(deps::add)
    }

    runCatching {
        project.extensions
            .findByType(JavaPluginExtension::class.java)
            ?.sourceSets
            ?.findByName("main")
            ?.classesTaskName
            ?.let(deps::add)
    }

    return deps.toTypedArray()
}

private fun resourceSrcDirsOf(p: Project): List<FileCollection> {
    val collections = mutableListOf<FileCollection>()

    runCatching {
        p.mppExtOrNull
            ?.targets
            ?.filter { it.platformType == KotlinPlatformType.jvm }
            ?.forEach { target ->
                target.compilations.findByName("main")?.allKotlinSourceSets?.forEach { sourceSet ->
                    collections.add(sourceSet.resources.sourceDirectories)
                }
            }
    }

    runCatching {
        p.kotlinJvmExtOrNull?.sourceSets?.findByName("main")?.resources?.sourceDirectories?.let(collections::add)
    }

    runCatching {
        p.extensions
            .findByType(JavaPluginExtension::class.java)
            ?.sourceSets
            ?.findByName("main")
            ?.resources
            ?.sourceDirectories
            ?.let(collections::add)
    }

    return collections
}
