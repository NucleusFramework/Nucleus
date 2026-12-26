/*
 * Copyright 2020-2022 JetBrains s.r.o. and respective authors and developers.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

@file:Suppress("TooManyFunctions")

package dev.nucleusframework.desktop.application.internal

import dev.nucleusframework.desktop.application.dsl.AotCacheCompatibility
import dev.nucleusframework.desktop.application.dsl.AotCacheSettings
import dev.nucleusframework.desktop.application.dsl.PackagingBackend
import dev.nucleusframework.desktop.application.dsl.PkgSettings
import dev.nucleusframework.desktop.application.dsl.TargetFormat
import dev.nucleusframework.desktop.application.internal.files.nucleusNativeDir
import dev.nucleusframework.desktop.application.internal.transforms.configureAwtToolkitFreeTransform
import dev.nucleusframework.desktop.application.internal.transforms.configureLayerDamageTransform
import dev.nucleusframework.desktop.application.internal.transforms.configureNoJavaDesktopTransform
import dev.nucleusframework.desktop.application.internal.transforms.configureLcdTextDefaultTransform
import dev.nucleusframework.desktop.application.internal.validation.validateMacBundleName
import dev.nucleusframework.desktop.application.internal.validation.validatePackageVersions
import dev.nucleusframework.desktop.application.tasks.AbstractCheckNativeDistributionRuntime
import dev.nucleusframework.desktop.application.tasks.AbstractElectronBuilderPackageTask
import dev.nucleusframework.desktop.application.tasks.AbstractExtractNativeLibsTask
import dev.nucleusframework.desktop.application.tasks.AbstractGenerateAotCacheTask
import dev.nucleusframework.desktop.application.tasks.AbstractGenerateAppPropertiesTask
import dev.nucleusframework.desktop.application.tasks.AbstractGenerateFlathubRepositoryTask
import dev.nucleusframework.desktop.application.tasks.AbstractCheckNoJavaDesktopTask
import dev.nucleusframework.desktop.application.tasks.AbstractJLinkTask
import dev.nucleusframework.desktop.application.tasks.AbstractJPackageTask
import dev.nucleusframework.desktop.application.tasks.isForeignSkikoNative
import dev.nucleusframework.desktop.application.tasks.AbstractMergeUpdateYmlTask
import dev.nucleusframework.desktop.application.tasks.AbstractNotarizationTask
import dev.nucleusframework.desktop.application.tasks.AbstractPatchCaCertificatesTask
import dev.nucleusframework.desktop.application.tasks.AbstractPatchMacJvmTask
import dev.nucleusframework.desktop.application.tasks.AbstractProguardTask
import dev.nucleusframework.desktop.application.tasks.AbstractRunAppXTask
import dev.nucleusframework.desktop.application.tasks.AbstractRunStoreKitTask
import dev.nucleusframework.desktop.application.tasks.AbstractRunDistributableTask
import dev.nucleusframework.desktop.application.tasks.AbstractServeUpdateFeedTask
import dev.nucleusframework.desktop.application.tasks.AbstractStripNativeLibsFromJarsTask
import dev.nucleusframework.desktop.application.tasks.AbstractSuggestModulesTask
import dev.nucleusframework.desktop.tasks.AbstractJarsFlattenTask
import dev.nucleusframework.desktop.tasks.AbstractUnpackDefaultApplicationResourcesTask
import dev.nucleusframework.internal.KOTLIN_JVM_PLUGIN_ID
import dev.nucleusframework.internal.KOTLIN_MPP_PLUGIN_ID
import dev.nucleusframework.internal.javaSourceSets
import dev.nucleusframework.internal.mppExt
import dev.nucleusframework.internal.utils.Arch
import dev.nucleusframework.internal.utils.OS
import dev.nucleusframework.internal.utils.currentOS
import dev.nucleusframework.internal.utils.dependsOn
import dev.nucleusframework.internal.utils.detachedComposeGradleDependency
import dev.nucleusframework.internal.utils.detachedDependency
import dev.nucleusframework.internal.utils.dir
import dev.nucleusframework.internal.utils.excludeTransitiveDependencies
import dev.nucleusframework.internal.utils.file
import dev.nucleusframework.internal.utils.ioFile
import dev.nucleusframework.internal.utils.ioFileOrNull
import dev.nucleusframework.internal.utils.javaExecutable
import dev.nucleusframework.internal.utils.jdkArch
import dev.nucleusframework.internal.utils.provider
import org.gradle.api.DefaultTask
import org.gradle.api.file.DuplicatesStrategy
import org.gradle.api.file.RegularFile
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.JavaExec
import org.gradle.api.tasks.Sync
import org.gradle.api.tasks.TaskProvider
import org.gradle.jvm.tasks.Jar

private fun defaultJvmArgs(noJavaDesktop: Boolean): List<String> =
    buildList {
        add("-D$CONFIGURE_SWING_GLOBALS=true")
        // Nucleus runtime modules load native libraries via JNI; without this flag
        // JDK 24+ (JEP 472) emits warnings and future JDKs will refuse access.
        add("--enable-native-access=ALL-UNNAMED")
        if (currentOS == OS.MacOS && !noJavaDesktop) {
            // The decorated-window module uses reflection on java.desktop internals
            // (sun.awt.AWTAccessor) to obtain the native NSWindow pointer.
            // These --add-opens ensure setAccessible works in modular JDKs.
            add("--add-opens=java.desktop/sun.awt=ALL-UNNAMED")
            add("--add-opens=java.desktop/sun.lwawt=ALL-UNNAMED")
            add("--add-opens=java.desktop/sun.lwawt.macosx=ALL-UNNAMED")
        }
    }
internal const val NUCLEUS_TASK_GROUP = "nucleus"

// todo: file associations
// todo: use workers
internal fun JvmApplicationContext.configureJvmApplication() {
    applyNucleusOptimization(app)
    applyNucleusOptimizationJdk(project, app)
    applyJavaToolchainJdk(project, app)

    if (app.isDefaultConfigurationEnabled) {
        configureDefaultApp()
    }

    if (app.nativeDistributions.cleanupNativeLibs) {
        registerCleanNativeLibsTransform(project)
    }

    // The Nucleus Tao runtime only runs on Compose 1.13+: fail early instead
    // of a NoSuchMethodError at run time.
    configureComposeVersionCheck(project)

    // LCD / ClearType text on Windows (#875): patch Compose's hardcoded
    // grayscale PlatformDefault at build time — see LcdTextDefaultTransform.
    configureLcdTextDefaultTransform(project)

    // Keep Compose from starting the AWT toolkit (Skiko's SwingDispatcher
    // behind postDelayed, the AWT MouseWheelEvent behind wheel scrolls) — see
    // AwtToolkitFreeTransform.
    configureAwtToolkitFreeTransform(project)

    // Partial redraw on the Tao backend (#755), opt-in through
    // nucleusOptimization: give Compose's render layers the content version
    // the damage tracker reads — see LayerDamageTransform.
    if (app.optPartialRedraw) configureLayerDamageTransform(project)

    // Prototype: a runtime image without java.desktop — patch the Compose / Jewel paths that a
    // Tao app takes and that would load AWT classes (see NoJavaDesktopTransform).
    if (app.optNoJavaDesktop) configureNoJavaDesktopTransform(project)

    validatePackageVersions()
    validateMacBundleName()
    val commonTasks = configureCommonJvmDesktopTasks()
    configurePackagingTasks(commonTasks)
    copy(buildType = app.buildTypes.release).configurePackagingTasks(commonTasks)
}

@Suppress("LongParameterList")
internal class CommonJvmDesktopTasks(
    val unpackDefaultResources: TaskProvider<AbstractUnpackDefaultApplicationResourcesTask>,
    val checkRuntime: TaskProvider<AbstractCheckNativeDistributionRuntime>,
    val suggestRuntimeModules: TaskProvider<AbstractSuggestModulesTask>,
    val prepareAppResources: TaskProvider<Sync>,
    val prepareSandboxedAppResources: TaskProvider<Sync>?,
    val createRuntimeImage: TaskProvider<AbstractJLinkTask>,
    val patchCaCertificates: TaskProvider<AbstractPatchCaCertificatesTask>?,
)

@Suppress("LongMethod")
private fun JvmApplicationContext.configureCommonJvmDesktopTasks(): CommonJvmDesktopTasks {
    val unpackDefaultResources =
        tasks.register<AbstractUnpackDefaultApplicationResourcesTask>(
            taskNameAction = "unpack",
            taskNameObject = "DefaultComposeDesktopJvmApplicationResources",
        ) {}

    registerGenerateAppProperties()

    val checkRuntime =
        tasks.register<AbstractCheckNativeDistributionRuntime>(
            taskNameAction = "check",
            taskNameObject = "runtime",
        ) {
            jdkHome.set(app.javaHomeProvider)
            checkJdkVendor.set(NucleusProperties.checkJdkVendor(project.providers))
            jdkVersionProbeJar.from(
                project
                    .detachedComposeGradleDependency(
                        artifactId = "gradle-plugin-internal-jdk-version-probe",
                    ).excludeTransitiveDependencies(),
            )
        }

    val suggestRuntimeModules =
        tasks.register<AbstractSuggestModulesTask>(
            taskNameAction = "suggest",
            taskNameObject = "runtimeModules",
        ) {
            dependsOn(checkRuntime)
            javaHome.set(app.javaHomeProvider)
            modules.set(provider { runtimeModules(app) })

            useAppRuntimeFiles { (jarFiles, mainJar) ->
                files.from(jarFiles)
                launcherMainJar.set(mainJar)
            }
        }

    // noJavaDesktop prototype: report what in the runtime classpath still needs java.desktop.
    val checkNoJavaDesktop =
        if (app.optNoJavaDesktop) {
            tasks.register<AbstractCheckNoJavaDesktopTask>(
                taskNameAction = "check",
                taskNameObject = "noJavaDesktop",
            ) {
                useAppRuntimeFiles { (jarFiles, mainJar) ->
                    files.from(jarFiles)
                    files.from(mainJar)
                }
                report.set(project.layout.buildDirectory.file("nucleus/no-java-desktop-report.txt"))
            }
        } else {
            null
        }

    val extractNativeLibs =
        if (app.nativeDistributions.hasStoreFormats) {
            val osName =
                when (currentOS) {
                    OS.Windows -> "windows"
                    OS.Linux -> "linux"
                    OS.MacOS -> "macos"
                }
            val archName =
                when (targetArch) {
                    Arch.X64 -> "x64"
                    Arch.Arm64 -> "arm64"
                }

            tasks.register<AbstractExtractNativeLibsTask>(
                taskNameAction = "extract",
                taskNameObject = "nativeLibsForSandboxing",
            ) {
                targetOs.set(osName)
                targetArch.set(archName)
                outputDir.set(appTmpDir.dir("sandboxing-native-libs"))

                // Use original JARs (without cleanupNativeLibs transform) so we always
                // get the native libs for the current arch even if cleanup is also enabled.
                useAppRuntimeFiles { (runtimeJars, _) ->
                    inputJars.from(runtimeJars)
                }
            }
        } else {
            null
        }

    val prepareAppResources =
        tasks.register<Sync>(
            taskNameAction = "prepare",
            taskNameObject = "appResources",
        ) {
            val appResourcesRootDir = app.nativeDistributions.appResourcesRootDir
            if (appResourcesRootDir.isPresent) {
                from(appResourcesRootDir.dir("common"))
                from(appResourcesRootDir.dir(currentOS.id))
                from(appResourcesRootDir.dir(targetTarget.id))
            }

            into(jvmTmpDirForTask())
        }

    // Separate resources task for the sandboxed pipeline, including extracted native libs
    val prepareSandboxedAppResources =
        if (extractNativeLibs != null) {
            tasks.register<Sync>(
                taskNameAction = "prepare",
                taskNameObject = "sandboxedAppResources",
            ) {
                val appResourcesRootDir = app.nativeDistributions.appResourcesRootDir
                if (appResourcesRootDir.isPresent) {
                    from(appResourcesRootDir.dir("common"))
                    from(appResourcesRootDir.dir(currentOS.id))
                    from(appResourcesRootDir.dir(targetTarget.id))
                }

                dependsOn(extractNativeLibs)
                from(extractNativeLibs.flatMap { it.outputDir })

                into(jvmTmpDirForTask())
            }
        } else {
            null
        }

    val createRuntimeImage =
        tasks.register<AbstractJLinkTask>(
            taskNameAction = "create",
            taskNameObject = "runtimeImage",
        ) {
            dependsOn(checkRuntime)
            javaHome.set(app.javaHomeProvider)
            modules.set(provider { runtimeModules(app) })
            includeAllModules.set(provider { app.nativeDistributions.includeAllModules })
            javaRuntimePropertiesFile.set(checkRuntime.flatMap { it.javaRuntimePropertiesFile })
            stripJreFonts.set(provider { app.nativeDistributions.stripJreFonts })
            destinationDir.set(appTmpDir.dir("runtime"))
            checkNoJavaDesktop?.let { dependsOn(it) }
        }

    val patchCaCertificates =
        if (!app.nativeDistributions.trustedCertificates.isEmpty) {
            tasks.register<AbstractPatchCaCertificatesTask>(
                taskNameAction = "patch",
                taskNameObject = "CaCertificates",
            ) {
                dependsOn(createRuntimeImage)
                runtimeImageDir.set(createRuntimeImage.flatMap { it.destinationDir })
                javaHome.set(app.javaHomeProvider)
                certificates.from(app.nativeDistributions.trustedCertificates)
                destinationDir.set(appTmpDir.dir("runtime-patched"))
            }
        } else {
            null
        }

    return CommonJvmDesktopTasks(
        unpackDefaultResources,
        checkRuntime,
        suggestRuntimeModules,
        prepareAppResources,
        prepareSandboxedAppResources,
        createRuntimeImage,
        patchCaCertificates,
    )
}

/**
 * Registers the task generating `nucleus/nucleus-app.properties` and adds its output directory
 * to the main resources of the JVM target.
 */
private fun JvmApplicationContext.registerGenerateAppProperties() {
    val generateAppProperties =
        tasks.register<AbstractGenerateAppPropertiesTask>(
            taskNameAction = "generate",
            taskNameObject = "appProperties",
        ) {
            appId.set(resolvedAppIdProvider())
            val resolvedAppName = app.nativeDistributions.appName
                ?: app.nativeDistributions.packageName
                ?: project.name
            appName.set(resolvedAppName)
            // AUMID must match the electron-builder appId (used in NSIS/MSI shortcut properties)
            val resolvedAumid = app.nativeDistributions.packageName?.let { "com.app.$it" }
            resolvedAumid?.let { appAumid.set(it) }
            // The app image's version, in full: jpackage.app-version has the SemVer suffix
            // dropped on Windows and macOS, so this is the only place the app reads it from.
            appVersion.set(configuredPackageVersionFor(TargetFormat.RawAppImage))
            app.nativeDistributions.vendor?.let { appVendor.set(it) }
            app.nativeDistributions.description?.let { appDescription.set(it) }
            // Store the computed StartupWMClass so graalvm-runtime can use it as
            // WM_CLASS and GNOME can match the window to the .desktop file icon.
            val wmClass =
                app.nativeDistributions.linux.startupWMClass
                    ?.takeIf { it.isNotBlank() }
                    ?: app.mainClass?.replace('.', '-')
            wmClass?.let { startupWmClass.set(it) }
            // The Linux packages name their .desktop file after the executable
            // (`linux.packageName ?: packageName`, see `executableName` below), while the
            // jpackage launcher GTK takes its Wayland app_id from is named after the root
            // packageName. Baked so the Tao backend can send the entry's name as the app_id.
            (app.nativeDistributions.linux.packageName ?: app.nativeDistributions.packageName)
                ?.takeIf { it.isNotBlank() }
                ?.let { linuxDesktopEntryId.set(it) }
            // Resolve AppX StartupTask TaskId (MSIX auto-launch injection).
            // electron-builder hardcodes TaskId="SlackStartup" in the injected manifest
            // (legacy from its Slack origins) — this is the TaskId the runtime must use
            // to match the installed MSIX package. Custom overrides are possible but
            // require the user to patch the generated manifest themselves.
            val appxSettings = app.nativeDistributions.windows.appx
            if (appxSettings.addAutoLaunchExtension) {
                val taskId = appxSettings.startupTaskId ?: "SlackStartup"
                startupTaskId.set(taskId)
            }
            // The COM class the widgets board activates: the same CLSID the AppX manifest declares.
            windowsWidgetsClsid.set(
                project.provider {
                    val distributions = app.nativeDistributions
                    if (distributions.windows.widgets.definitions.isEmpty()) {
                        null
                    } else {
                        WindowsWidgetsPackaging.clsid(WindowsWidgetsPackaging.identity(distributions)).toString()
                    }
                },
            )
            // Native images have no launcher .cfg for the idle-GC -D flag; bake it here too.
            idleGc.set(project.provider { app.optIdleGc })
            partialRedraw.set(project.provider { app.optPartialRedraw })
            mallocArenas.set(project.provider { app.optMallocArenas })
            outputDir.set(appTmpDir.dir("app-properties"))
        }

    // Add the generated properties directory to the resource source set
    val appPropertiesOutputDir = generateAppProperties.flatMap { it.outputDir }
    if (project.plugins.hasPlugin(KOTLIN_MPP_PLUGIN_ID)) {
        project.mppExt.targets.all { target ->
            if (target is org.jetbrains.kotlin.gradle.targets.jvm.KotlinJvmTarget) {
                target.compilations
                    .getByName("main")
                    .defaultSourceSet.resources
                    .srcDir(appPropertiesOutputDir)
            }
        }
    } else if (project.plugins.hasPlugin(KOTLIN_JVM_PLUGIN_ID)) {
        project.javaSourceSets
            .getByName("main")
            .resources
            .srcDir(appPropertiesOutputDir)
    }
}

@Suppress("LongMethod")
private fun JvmApplicationContext.configurePackagingTasks(commonTasks: CommonJvmDesktopTasks) {
    // Before any packaging task: their configuration actions look it up, and cannot register it.
    registerMacWidgetsExtension()
    val runProguard =
        if (buildType.proguard.isEnabled.orNull == true) {
            tasks.register<AbstractProguardTask>(
                taskNameAction = "proguard",
                taskNameObject = "Jars",
            ) {
                configureProguardTask(this, commonTasks.unpackDefaultResources)
            }
        } else {
            null
        }

    val hasStoreFormats = app.nativeDistributions.hasStoreFormats
    val allEbFormats =
        app.nativeDistributions.targetFormats
            .filter { it.backend == PackagingBackend.ELECTRON_BUILDER }
    val nonStoreFormats = allEbFormats.filter { !app.nativeDistributions.isSandboxed(it) }
    val storeFormats = allEbFormats.filter { app.nativeDistributions.isSandboxed(it) }

    // Strip native libs from JARs for the sandboxed pipeline (store formats only).
    val stripNativeLibsFromJars = if (hasStoreFormats) registerStripNativeLibsFromJars(runProguard) else null

    // Place the sandbox manifest (sha256(marker) -> bundled lib filename) next to the extracted
    // native libs in the app resources, so the runtime shim can resolve it. The shim JAR is already
    // in the strip task's output dir → already on the app classpath via `packageTask.files`.
    // Place the sandbox manifest (sha256(marker) -> bundled lib filename) next to the extracted
    // native libs in the app resources, so the runtime shim can resolve it. The shim JAR is already
    // in the strip task's output dir → already on the app classpath via `packageTask.files`.
    //
    // `configureJvmApplication` invokes this once for the default build type and once for the
    // release build type, but both share the same `commonTasks.prepareSandboxedAppResources` Sync.
    // Wire the manifest in only for the default build type so the shared Sync gets a single
    // manifest copy (the release sandboxed path reuses the same Sync + extracted libs; when
    // proguard is off the runtime jars — and thus the marker shas — are identical, so the default
    // manifest matches the release strip output too).
    if (stripNativeLibsFromJars != null && buildType === app.buildTypes.default) {
        commonTasks.prepareSandboxedAppResources?.configure { sync ->
            sync.dependsOn(stripNativeLibsFromJars)
            sync.from(stripNativeLibsFromJars.flatMap { it.manifestOutputDir })
        }
    }

    val flattenJars =
        tasks.register<AbstractJarsFlattenTask>(
            taskNameAction = "flatten",
            taskNameObject = "Jars",
        ) {
            configureFlattenJars(this, runProguard)
        }

    // === Non-sandboxed pipeline (direct distribution formats: DMG, ZIP, NSIS, etc.) ===

    val createDistributable =
        tasks.register<AbstractJPackageTask>(
            taskNameAction = "create",
            taskNameObject = "distributable",
            args = listOf(TargetFormat.RawAppImage),
        ) {
            configurePackageTask(
                this,
                createRuntimeImage = commonTasks.createRuntimeImage,
                prepareAppResources = commonTasks.prepareAppResources,
                checkRuntime = commonTasks.checkRuntime,
                unpackDefaultResources = commonTasks.unpackDefaultResources,
                runProguard = runProguard,
                flattenJars = flattenJars,
                patchCaCertificates = commonTasks.patchCaCertificates,
                sandboxed = false,
            )
        }

    val generateAotCache =
        if (app.nativeDistributions.enableAotCache) {
            registerGenerateAotCache("AotCache", createDistributable, commonTasks, sandboxed = false)
        } else {
            null
        }

    val nonStoreNotarizeTasks = mutableListOf<TaskProvider<AbstractNotarizationTask>>()

    val nonStorePackageFormats =
        nonStoreFormats.map { targetFormat ->
            val packageFormat =
                tasks.register<AbstractElectronBuilderPackageTask>(
                    taskNameAction = "package",
                    taskNameObject = targetFormat.name,
                    args = listOf(targetFormat),
                ) {
                    configureElectronBuilderPackageTask(
                        this,
                        createDistributable = createDistributable,
                        unpackDefaultResources = commonTasks.unpackDefaultResources,
                    )
                    configureFlathubMetadata(this, targetFormat)
                    generateAotCache?.let { dependsOn(it) }
                }

            if (targetFormat.isCompatibleWith(OS.MacOS)) {
                nonStoreNotarizeTasks.add(registerNotarization(targetFormat, packageFormat))
            }

            packageFormat
        }

    // === Sandboxed pipeline (store formats: App Store PKG, Flatpak) ===

    val storeNotarizeTasks = mutableListOf<TaskProvider<AbstractNotarizationTask>>()

    val storePackageFormats =
        if (hasStoreFormats) {
            registerStorePackageFormats(
                commonTasks = commonTasks,
                storeFormats = storeFormats,
                runProguard = runProguard,
                flattenJars = flattenJars,
                stripNativeLibsFromJars = stripNativeLibsFromJars,
                generateAotCache = generateAotCache,
                storeNotarizeTasks = storeNotarizeTasks,
            )
        } else {
            emptyList()
        }

    val packageFormats = nonStorePackageFormats + storePackageFormats
    val allNotarizeTasks = nonStoreNotarizeTasks + storeNotarizeTasks

    // When several formats of the current OS publish to S3, electron-builder would have each
    // per-format run upload its own single-artifact `<channel><osSuffix>.yml` to the same key,
    // clobbering the others. Suppress those uploads (publishAutoUpdate: false) and publish one
    // merged manifest instead.
    val mergeUpdateYml: TaskProvider<AbstractMergeUpdateYmlTask>? =
        registerUpdateYmlMergeIfNeeded(nonStoreFormats, nonStorePackageFormats)

    registerServeUpdateFeedIfNeeded(nonStoreFormats, nonStorePackageFormats)
    if (buildType === app.buildTypes.default) registerFlathubRepositoryIfNeeded()

    val notarizeForCurrentOS =
        if (allNotarizeTasks.isNotEmpty()) {
            tasks.register<DefaultTask>(
                taskNameAction = "notarize",
                taskNameObject = "distributionForCurrentOS",
            ) {
                dependsOn(allNotarizeTasks)
            }
        } else {
            null
        }

    val packageForCurrentOS =
        tasks.register<DefaultTask>(
            taskNameAction = "package",
            taskNameObject = "distributionForCurrentOS",
        ) {
            dependsOn(packageFormats)
            notarizeForCurrentOS?.let { dependsOn(it) }
            mergeUpdateYml?.let { dependsOn(it) }
        }

    if (buildType === app.buildTypes.default) {
        // todo: remove
        tasks.register<DefaultTask>("package") {
            dependsOn(packageForCurrentOS)

            doLast {
                it.logger.error(
                    "'${it.name}' task is deprecated and will be removed in next releases. " +
                        "Use '${packageForCurrentOS.get().name}' task instead",
                )
            }
        }
    }

    tasks.register<Jar>(
        taskNameAction = "package",
        taskNameObject = "uberJarForCurrentOS",
    ) {
        configurePackageUberJarForCurrentOS(this, flattenJars)
    }

    // runDistributable always uses the non-sandboxed distributable (most relevant for local dev/test)
    val runDistributable =
        tasks.register<AbstractRunDistributableTask>(
            taskNameAction = "run",
            taskNameObject = "distributable",
            args = listOf(createDistributable),
        ) {
            environment.putAll(UpdaterLaunchSettings.environment(project.providers))
        }
    if (generateAotCache != null) {
        runDistributable.dependsOn(generateAotCache)
    }

    // runAppX: sideload and launch AppX package for local testing (Windows only)
    if (currentOS == OS.Windows) {
        registerRunAppXIfNeeded(packageFormats)
    }

    // Register the patch task eagerly so it's available for the run task's
    // lazy configuration (Gradle forbids task registration from within
    // another task's configuration action).
    val macOsSdkVersion = app.nativeDistributions.macOS.macOsSdkVersion
    val patchMacJvmTask: TaskProvider<AbstractPatchMacJvmTask>? =
        if (currentOS == OS.MacOS && macOsSdkVersion != null) {
            registerPatchMacJvmTask(
                javaHome = app.javaHomeProvider,
                minVersion = app.nativeDistributions.macOS.minimumSystemVersion ?: "10.13",
                sdkVersion = macOsSdkVersion,
            )
        } else {
            null
        }

    tasks.register<JavaExec>(taskNameAction = "run") {
        configureRunTask(this, commonTasks.prepareAppResources, runProguard, patchMacJvmTask)
    }

    // runStoreKit: in-app purchases against a .storekit file (macOS only)
    if (currentOS == OS.MacOS) {
        registerRunStoreKit(commonTasks.prepareAppResources, runProguard)
    }
}

/** Registers `runStoreKit`: the app as a development bundle served by StoreKit Testing. */
private fun JvmApplicationContext.registerRunStoreKit(
    prepareAppResources: TaskProvider<Sync>,
    runProguard: Provider<AbstractProguardTask>?,
) {
    tasks.register<AbstractRunStoreKitTask>(
        taskNameAction = "run",
        taskNameObject = "storeKit",
    ) {
        dependsOn(prepareAppResources)
        if (runProguard != null) {
            dependsOn(runProguard)
            classpath.from(project.fileTree(runProguard.flatMap { it.destinationDir }))
        } else {
            useAppRuntimeFiles { (runtimeJars, _) ->
                classpath.from(runtimeJars)
            }
        }
        app.mainClass?.let(mainClass::set)
        // Same arguments as `run`.
        jvmArgs.set(devJvmArgs(prepareAppResources))
        appArgs.set(app.args)
        javaHome.set(app.javaHomeProvider)
        bundleId.set(resolvedAppIdProvider())
        launcherName.set(packageNameProvider)
        storeKitConfiguration.set(app.nativeDistributions.macOS.storeKitConfiguration)
        shellDir.set(project.layout.buildDirectory.dir("nucleus/storekit-app"))
        environment.putAll(UpdaterLaunchSettings.environment(project.providers))
    }
}

/** Registers `runAppX` when an AppX package task exists. */
private fun JvmApplicationContext.registerRunAppXIfNeeded(
    packageFormats: List<TaskProvider<AbstractElectronBuilderPackageTask>>,
) {
    val appxPackageTask =
        packageFormats.firstOrNull { task ->
            task.map { it.targetFormat }.orNull == TargetFormat.AppX
        }
    if (appxPackageTask != null) {
        val appxSettings = app.nativeDistributions.windows.appx
        tasks.register<AbstractRunAppXTask>(
            taskNameAction = "run",
            taskNameObject = "appX",
        ) {
            dependsOn(appxPackageTask)
            appxDir.set(appxPackageTask.flatMap { it.destinationDir })
            identityName.set(
                project.provider {
                    appxSettings.identityName
                        ?: error("appx.identityName must be set to use runAppX")
                },
            )
            applicationId.set(
                project.provider {
                    appxSettings.applicationId ?: "App"
                },
            )
        }
    }
}

/**
 * Registers the sandboxed pipeline (store formats: App Store PKG, Flatpak): its own distributable,
 * AOT cache and one package task per store format. Notarization tasks go to [storeNotarizeTasks].
 */
@Suppress("LongParameterList") // Wiring between the two pipelines, all set from one call site
private fun JvmApplicationContext.registerStorePackageFormats(
    commonTasks: CommonJvmDesktopTasks,
    storeFormats: List<TargetFormat>,
    runProguard: TaskProvider<AbstractProguardTask>?,
    flattenJars: TaskProvider<AbstractJarsFlattenTask>,
    stripNativeLibsFromJars: TaskProvider<AbstractStripNativeLibsFromJarsTask>?,
    generateAotCache: TaskProvider<AbstractGenerateAotCacheTask>?,
    storeNotarizeTasks: MutableList<TaskProvider<AbstractNotarizationTask>>,
): List<TaskProvider<AbstractElectronBuilderPackageTask>> {
    val createSandboxedDistributable =
        tasks.register<AbstractJPackageTask>(
            taskNameAction = "create",
            taskNameObject = "sandboxedDistributable",
            args = listOf(TargetFormat.RawAppImage),
        ) {
            configurePackageTask(
                this,
                createRuntimeImage = commonTasks.createRuntimeImage,
                prepareAppResources =
                    commonTasks.prepareSandboxedAppResources
                        ?: commonTasks.prepareAppResources,
                checkRuntime = commonTasks.checkRuntime,
                unpackDefaultResources = commonTasks.unpackDefaultResources,
                runProguard = runProguard,
                flattenJars = flattenJars,
                stripNativeLibs = stripNativeLibsFromJars,
                patchCaCertificates = commonTasks.patchCaCertificates,
                sandboxed = true,
            )
        }

    val generateSandboxedAotCache =
        if (app.nativeDistributions.enableAotCache) {
            registerGenerateAotCache("sandboxedAotCache", createSandboxedDistributable, commonTasks, sandboxed = true)
        } else {
            null
        }
    generateAotCache?.let { nonSandboxedAotCache ->
        generateSandboxedAotCache?.configure { task ->
            task.mustRunAfter(nonSandboxedAotCache)
        }
    }

    return storeFormats.map { targetFormat ->
        val packageFormat =
            tasks.register<AbstractElectronBuilderPackageTask>(
                taskNameAction = "package",
                taskNameObject = targetFormat.name,
                args = listOf(targetFormat),
            ) {
                configureElectronBuilderPackageTask(
                    this,
                    createDistributable = createSandboxedDistributable,
                    unpackDefaultResources = commonTasks.unpackDefaultResources,
                )
                generateSandboxedAotCache?.let { dependsOn(it) }
            }

        if (targetFormat.isCompatibleWith(OS.MacOS)) {
            storeNotarizeTasks.add(registerNotarization(targetFormat, packageFormat))
        }

        packageFormat
    }
}

/**
 * Registers the AOT cache training task of [distributable]. On macOS the runtime entitlements
 * default to the sandboxed ones when [sandboxed].
 */
private fun JvmApplicationContext.registerGenerateAotCache(
    taskNameObject: String,
    distributable: TaskProvider<AbstractJPackageTask>,
    commonTasks: CommonJvmDesktopTasks,
    sandboxed: Boolean,
): TaskProvider<AbstractGenerateAotCacheTask> =
    tasks.register<AbstractGenerateAotCacheTask>(
        taskNameAction = "generate",
        taskNameObject = taskNameObject,
    ) {
        dependsOn(distributable)
        distributableDir.set(distributable.flatMap { it.destinationDir })
        javaHome.set(app.javaHomeProvider)
        javaRuntimePropertiesFile.set(commonTasks.checkRuntime.flatMap { it.javaRuntimePropertiesFile })
        applyAotCacheSettings(app.nativeDistributions.aotCache)
        applyWindowsSigningSettings(this)
        if (currentOS == OS.MacOS) {
            val mac = app.nativeDistributions.macOS
            val defaultResources = commonTasks.unpackDefaultResources
            val defaultRuntimeEntitlements =
                if (sandboxed) {
                    defaultResources.get { defaultSandboxRuntimeEntitlements }
                } else {
                    defaultResources.get { defaultEntitlements }
                }
            macRuntimeEntitlementsFile.set(mac.runtimeEntitlementsFile.orElse(defaultRuntimeEntitlements))
        }
    }

/** Registers the notarization of [packageFormat]'s output. */
private fun JvmApplicationContext.registerNotarization(
    targetFormat: TargetFormat,
    packageFormat: TaskProvider<AbstractElectronBuilderPackageTask>,
): TaskProvider<AbstractNotarizationTask> =
    tasks.register<AbstractNotarizationTask>(
        taskNameAction = "notarize",
        taskNameObject = targetFormat.name,
        args = listOf(targetFormat),
    ) {
        dependsOn(packageFormat)
        inputDir.set(packageFormat.flatMap { it.destinationDir })
        configureCommonNotarizationSettings(this)
    }

/** Strips native libs from JARs for the sandboxed pipeline (store formats only). */
private fun JvmApplicationContext.registerStripNativeLibsFromJars(
    runProguard: TaskProvider<AbstractProguardTask>?,
): TaskProvider<AbstractStripNativeLibsFromJarsTask> =
    tasks.register<AbstractStripNativeLibsFromJarsTask>(
        taskNameAction = "strip",
        taskNameObject = "nativeLibsFromJars",
    ) {
        outputDir.set(appTmpDir.dir("sandboxing-stripped-jars"))
        manifestOutputDir.set(appTmpDir.dir("sandboxing-manifest"))
        keepNativeLibsInJar.set(
            provider { app.nativeDistributions.sandboxing.keepNativeLibsInJars },
        )
        if (runProguard != null) {
            dependsOn(runProguard)
            inputJars.from(project.fileTree(runProguard.flatMap { it.destinationDir }))
            mainJarName.set(runProguard.flatMap { it.mainJarBaseName })
        } else {
            useAppRuntimeFiles { (runtimeJars, mainJar) ->
                inputJars.from(runtimeJars)
                mainJarName.set(mainJar.map { it.asFile.name })
            }
        }
    }

/**
 * Hands the Windows signing settings to a training task, which signs the DLLs inside JARs before
 * training: a JAR rewritten afterwards would invalidate the cache. Both the regular and the
 * sandboxed task need them.
 */
private fun JvmApplicationContext.applyWindowsSigningSettings(task: AbstractGenerateAotCacheTask) {
    val distributions = app.nativeDistributions
    task.windowsSigning = distributions.windows.signing
    // A run* task alone is a dev run, as for the GraalVM quick build: nothing is shipped.
    val requestedTasks = project.gradle.startParameter.taskNames
    val devRunOnly =
        requestedTasks.isNotEmpty() &&
            requestedTasks.all { it.substringAfterLast(':').startsWith("run", ignoreCase = true) }
    // Read when the task runs, once the DSL is configured.
    task.signJarLibraries.set(
        project.provider {
            val signing = distributions.windows.signing
            currentOS == OS.Windows && signing.enabled && signing.signNativeLibraries && !devRunOnly
        },
    )
    task.windowsSigningDescription.set(
        project
            .provider { distributions.appName ?: distributions.packageName }
            .orElse(packageNameProvider),
    )
}

/**
 * Maps the `aotCache { }` DSL onto the training task.
 *
 * [AotCacheCompatibility.COMPATIBILITY] (the default) disables the cached adapter code, which is
 * generated for the build machine CPU and crashes with an illegal instruction on narrower CPUs
 * (issue #400).
 */
private fun AbstractGenerateAotCacheTask.applyAotCacheSettings(settings: AotCacheSettings) {
    adapterCaching.set(settings.compatibility == AotCacheCompatibility.NATIVE)
    extraTrainingJvmArgs.set(settings.extraTrainingJvmArgs.toList())
}

/**
 * Registers `serveUpdateFeed`, which packages the auto-updatable formats of the current OS and
 * serves them over loopback HTTP, so an installed copy of the app can update to this build with
 * nothing published. Returns null when no auto-updatable format targets the current OS.
 */
private fun JvmApplicationContext.registerServeUpdateFeedIfNeeded(
    nonStoreFormats: List<TargetFormat>,
    nonStorePackageFormats: List<TaskProvider<AbstractElectronBuilderPackageTask>>,
): TaskProvider<AbstractServeUpdateFeedTask>? {
    val updatableTasks =
        nonStoreFormats.zip(nonStorePackageFormats)
            .filter { (format, _) -> format.isCompatibleWithCurrentOS && format.producesUpdateManifest }
            .map { (_, task) -> task }
    if (updatableTasks.isEmpty()) return null

    return tasks.register<AbstractServeUpdateFeedTask>(
        taskNameAction = "serve",
        taskNameObject = "updateFeed",
    ) {
        dependsOn(updatableTasks)
        perFormatOutputDirs.from(updatableTasks.map { provider -> provider.flatMap { it.destinationDir } })
        val providers = project.providers
        UpdaterLaunchSettings.serveSetting(providers, "port")?.toIntOrNull()?.let(port::set)
        UpdaterLaunchSettings
            .serveSetting(providers, "throttle")
            ?.let(UpdaterLaunchSettings::parseByteRate)
            ?.let(throttleBytesPerSecond::set)
        UpdaterLaunchSettings.serveSetting(providers, "latency")?.toLongOrNull()?.let(latencyMillis::set)
        UpdaterLaunchSettings.serveSetting(providers, "timeout")?.toLongOrNull()?.let(timeoutSeconds::set)
    }
}

/**
 * Registers a task that merges the per-format auto-update manifests of the current OS and uploads
 * the union to S3. electron-builder is always told `publishAutoUpdate: false` for S3 (in the
 * config generator), so the plugin owns the single `<channel><osSuffix>.yml` key that every format
 * (and arch) shares — for one format it publishes that manifest verbatim, for several their union.
 *
 * Returns null when S3 is not enabled, or when no auto-updatable format
 * (see [TargetFormat.producesUpdateManifest]) is compatible with the current OS — in which case
 * there is no manifest to publish.
 */
private fun JvmApplicationContext.registerUpdateYmlMergeIfNeeded(
    nonStoreFormats: List<TargetFormat>,
    nonStorePackageFormats: List<TaskProvider<AbstractElectronBuilderPackageTask>>,
): TaskProvider<AbstractMergeUpdateYmlTask>? {
    val s3 = app.nativeDistributions.publish.s3
    if (!s3.enabled) return null

    val updatableTasks =
        nonStoreFormats.zip(nonStorePackageFormats)
            .filter { (format, _) -> format.isCompatibleWithCurrentOS && format.producesUpdateManifest }
            .map { (_, task) -> task }
    if (updatableTasks.isEmpty()) return null

    return tasks.register<AbstractMergeUpdateYmlTask>(
        taskNameAction = "merge",
        taskNameObject = "updateYml",
    ) {
        dependsOn(updatableTasks)
        perFormatOutputDirs.from(updatableTasks.map { provider -> provider.flatMap { it.destinationDir } })
        s3Enabled.set(true)
        // S3 settings are plain DSL `var`s; read them in this (deferred) configure block, where they
        // are final, and only set the optional properties when present.
        s3.bucket?.let { s3Bucket.set(it) }
        s3.region?.let { s3Region.set(it) }
        s3.path?.let { s3Path.set(it) }
        s3.acl?.let { s3Acl.set(it) }
        publishMode.set(NucleusProperties.electronBuilderPublishMode(project.providers))
        dslPublishMode.set(app.nativeDistributions.publish.publishMode.id)
        destinationDir.set(
            app.nativeDistributions.outputBaseDir.map { it.dir("$appDirName/merged-update-yml") },
        )
    }
}

private fun JvmApplicationContext.configureProguardTask(
    proguard: AbstractProguardTask,
    unpackDefaultResources: TaskProvider<AbstractUnpackDefaultApplicationResourcesTask>,
): AbstractProguardTask =
    proguard.apply {
        val settings = buildType.proguard
        mainClass.set(app.mainClass)
        proguardVersion.set(settings.version)
        proguardFiles.from(
            proguardVersion.map { proguardVersion ->
                project.detachedDependency(
                    groupId = "com.guardsquare",
                    artifactId = "proguard-gradle",
                    version = proguardVersion,
                )
            },
        )
        configurationFiles.from(settings.configurationFiles)
        // ProGuard uses -dontobfuscate option to turn off obfuscation, which is enabled by default
        // We want to disable obfuscation by default, because often
        // it is not needed, but makes troubleshooting much harder.
        // If obfuscation is turned off by default,
        // enabling (`isObfuscationEnabled.set(true)`) seems much better,
        // than disabling obfuscation disabling (`dontObfuscate.set(false)`).
        // That's why a task property is follows ProGuard design,
        // when our DSL does the opposite.
        dontobfuscate.set(settings.obfuscate.map { !it })
        dontoptimize.set(settings.optimize.map { !it })

        // Read outside the lambda: capturing the context would drag the Project and SourceSet into
        // the configuration cache.
        val singleJar = app.optSingleJar
        joinOutputJars.set(
            settings.joinOutputJars.map { enabled ->
                enabled || singleJar
            },
        )

        dependsOn(unpackDefaultResources)
        defaultComposeRulesFile.set(unpackDefaultResources.flatMap { it.resources.defaultComposeProguardRules })

        // When obfuscation is on, inject framework name-preservation rules. Compose and the
        // Kotlin(x) runtimes are resolved by their original names at runtime (Compose compiler,
        // reflection, serialization), so renaming them crashes the app (e.g.
        // ClassNotFoundException: androidx.compose.runtime.Composer). Only the application's own
        // packages stay obfuscated. Not added when obfuscate is off, so shrinking is unaffected.
        configurationFiles.from(
            settings.obfuscate.flatMap { obfuscate ->
                if (obfuscate) {
                    unpackDefaultResources
                        .flatMap { it.resources.obfuscationSafetyRules }
                        .map { listOf(it) }
                } else {
                    project.provider { emptyList<RegularFile>() }
                }
            },
        )

        maxHeapSize.set(settings.maxHeapSize)
        destinationDir.set(appTmpDir.dir("proguard"))
        javaHome.set(app.javaHomeProvider)

        consumerRules.set(settings.consumerRules)
        consumerRulesExclusions.set(settings.consumerRulesExclusions)

        useAppRuntimeFiles { files ->
            inputFiles.from(files.allRuntimeJars)
            mainJar.set(files.mainJar)
            mainJarBaseName.set(files.mainJar.map { it.asFile.name })
            files.artifactCoordinates?.let { artifactCoordinates.set(it) }
        }
    }

@Suppress("LongParameterList")
private fun JvmApplicationContext.configurePackageTask(
    packageTask: AbstractJPackageTask,
    createRuntimeImage: TaskProvider<AbstractJLinkTask>? = null,
    prepareAppResources: TaskProvider<Sync>? = null,
    checkRuntime: TaskProvider<AbstractCheckNativeDistributionRuntime>? = null,
    unpackDefaultResources: TaskProvider<AbstractUnpackDefaultApplicationResourcesTask>,
    runProguard: Provider<AbstractProguardTask>? = null,
    flattenJars: TaskProvider<AbstractJarsFlattenTask>? = null,
    stripNativeLibs: TaskProvider<AbstractStripNativeLibsFromJarsTask>? = null,
    patchCaCertificates: TaskProvider<AbstractPatchCaCertificatesTask>? = null,
    sandboxed: Boolean = false,
) {
    packageTask.enabled = packageTask.targetFormat.isCompatibleWithCurrentOS

    createRuntimeImage?.let { runtimeImageTask ->
        packageTask.dependsOn(runtimeImageTask)
        if (patchCaCertificates != null) {
            packageTask.dependsOn(patchCaCertificates)
            packageTask.runtimeImage.set(patchCaCertificates.flatMap { it.destinationDir })
        } else {
            packageTask.runtimeImage.set(runtimeImageTask.flatMap { it.destinationDir })
        }
    }

    prepareAppResources?.let { prepareResources ->
        packageTask.dependsOn(prepareResources)
        val resourcesDir = packageTask.project.layout.dir(prepareResources.map { it.destinationDir })
        packageTask.appResourcesDir.set(resourcesDir)
    }

    checkRuntime?.let { checkRuntimeTask ->
        packageTask.dependsOn(checkRuntimeTask)
        packageTask.javaRuntimePropertiesFile.set(checkRuntimeTask.flatMap { it.javaRuntimePropertiesFile })
    }

    this.configurePlatformSettings(packageTask, unpackDefaultResources, sandboxed)

    app.nativeDistributions.let { executables ->
        packageTask.packageName.set(packageNameProvider)
        packageTask.appName.set(project.provider { executables.appName })
        packageTask.macBundleName.set(resolvedMacBundleNameProvider())
        // For Windows: jpackage's --description becomes the FileDescription in the .exe
        // version resource (shown as "Name" in Task Manager), so it must be the human app
        // name, not the description. Falls back to packageName when appName is unset.
        // (This matches the behavior of GraalVM native-image and electron-builder.)
        val displayNameForJpackage = project.provider {
            executables.appName ?: packageNameProvider.get()
        }
        packageTask.packageDescription.set(displayNameForJpackage)
        packageTask.packageCopyright.set(executables.copyright)
        packageTask.packageVendor.set(executables.vendor)
        packageTask.packageVersion.set(jpackageVersionFor(packageTask.targetFormat))
    }

    val dirSuffix = if (sandboxed) "-sandboxed" else ""
    packageTask.destinationDir.set(
        app.nativeDistributions.outputBaseDir.map {
            it.dir("$appDirName/${packageTask.targetFormat.outputDirName}$dirSuffix")
        },
    )
    packageTask.javaHome.set(app.javaHomeProvider)

    wirePackageTaskJars(packageTask, runProguard, flattenJars, stripNativeLibs)
    packageTask.storeJarsUncompressed.set(provider { app.optStoredJars })

    packageTask.launcherMainClass.set(app.mainClass)
    packageTask.sandboxingEnabled.set(sandboxed)
    packageTask.nucleusNativeDir.set(nucleusNativeDir(currentOS, targetArch))
    packageTask.launcherJvmArgs.set(
        provider {
            val executableTypeArg = "-D$APP_EXECUTABLE_TYPE=${packageTask.targetFormat.executableTypeValue}"
            val appIdArg = "-D$APP_ID=${resolvedAppIdProvider().get()}"
            // GC flags before app.jvmArgs so an explicit -XX:+Use…GC there still wins.
            val gcArgs = app.garbageCollector?.jvmArgs.orEmpty()
            var args = defaultJvmArgs(app.optNoJavaDesktop) + gcArgs + executableTypeArg + appIdArg + app.jvmArgs
            val splash = app.nativeDistributions.splashImage
            if (splash != null) {
                args = args + "-splash:\$APPDIR/resources/$splash"
            }
            if (sandboxed) {
                val nativeLibPath = if (currentOS == OS.MacOS) "\$APPDIR/../Frameworks" else "\$APPDIR/resources"
                args = args + sandboxingJvmArgs(nativeLibPath)
            }
            args
        },
    )
    packageTask.launcherArgs.set(provider { app.args })
    packageTask.additionalLaunchers.set(app.additionalLaunchers)
}

/** Wires the application JARs and the launcher main JAR of [packageTask], from the first available source. */
private fun JvmApplicationContext.wirePackageTaskJars(
    packageTask: AbstractJPackageTask,
    runProguard: Provider<AbstractProguardTask>?,
    flattenJars: TaskProvider<AbstractJarsFlattenTask>?,
    stripNativeLibs: TaskProvider<AbstractStripNativeLibsFromJarsTask>?,
) {
    when {
        stripNativeLibs != null -> {
            packageTask.dependsOn(stripNativeLibs)
            // Wire through declared output properties only (outputDir, mainJarName)
            // to avoid serializing task references in the configuration cache.
            val strippedOutputDir = stripNativeLibs.flatMap { it.outputDir }
            packageTask.files.from(
                strippedOutputDir.map { dir ->
                    dir.asFileTree.matching { it.exclude(".main-jar-name", ".classpath-order") }
                },
            )
            packageTask.classpathOrderFile.set(strippedOutputDir.map { it.file(".classpath-order") })
            val strippedMainJarName = stripNativeLibs.flatMap { it.mainJarName }
            packageTask.launcherMainJar.fileProvider(
                strippedOutputDir.zip(strippedMainJarName) { dir, mainJarName ->
                    val metaFile = dir.asFile.resolve(".main-jar-name")
                    if (metaFile.exists()) {
                        dir.asFile.resolve(metaFile.readText().trim())
                    } else {
                        dir.asFile.resolve(mainJarName)
                    }
                },
            )
            // Strip task already mangles filenames for deduplication
            packageTask.mangleJarFilesNames.set(false)
            if (runProguard != null) {
                packageTask.packageFromUberJar.set(runProguard.flatMap { it.joinOutputJars })
            }
        }
        runProguard != null -> {
            packageTask.dependsOn(runProguard)
            packageTask.files.from(project.fileTree(runProguard.flatMap { it.destinationDir }))
            packageTask.launcherMainJar.set(runProguard.flatMap { it.mainJarInDestinationDir })
            packageTask.mangleJarFilesNames.set(false)
            packageTask.packageFromUberJar.set(runProguard.flatMap { it.joinOutputJars })
        }
        app.optSingleJar && flattenJars != null -> {
            packageTask.dependsOn(flattenJars)
            val flattened = flattenJars.flatMap { it.flattenedJar }
            packageTask.files.from(flattened)
            packageTask.launcherMainJar.set(flattened)
            packageTask.mangleJarFilesNames.set(false)
            packageTask.packageFromUberJar.set(true)
        }
        else -> {
            packageTask.useAppRuntimeFiles { (runtimeJars, mainJar) ->
                files.from(runtimeJars)
                launcherMainJar.set(mainJar)
            }
        }
    }
}

private fun JvmApplicationContext.configureElectronBuilderPackageTask(
    packageTask: AbstractElectronBuilderPackageTask,
    createDistributable: TaskProvider<AbstractJPackageTask>,
    unpackDefaultResources: TaskProvider<AbstractUnpackDefaultApplicationResourcesTask>,
) {
    packageTask.enabled = packageTask.targetFormat.isCompatibleWithCurrentOS
    packageTask.dependsOn(createDistributable)
    packageTask.appImageRoot.set(createDistributable.flatMap { it.destinationDir })

    packageTask.destinationDir.set(
        app.nativeDistributions.outputBaseDir.map {
            it.dir("$appDirName/${packageTask.targetFormat.outputDirName}")
        },
    )

    packageTask.packageName.set(packageNameProvider)
    packageTask.runtimeAppId.set(resolvedAppIdProvider())
    packageTask.executableName.set(
        project.provider {
            val dist = app.nativeDistributions
            val platformName =
                when (currentOS) {
                    OS.Linux -> dist.linux.packageName
                    OS.Windows -> dist.windows.packageName
                    OS.MacOS -> dist.macOS.packageName
                }
            platformName ?: dist.packageName ?: error(
                "No packageName configured for ${currentOS.name}. " +
                    "Set nativeDistributions { packageName = \"...\" } " +
                    "or the platform-specific packageName.",
            )
        },
    )
    packageTask.macBundleName.set(resolvedMacBundleNameProvider())
    packageTask.packageVersion.set(packageVersionFor(packageTask.targetFormat))
    packageTask.linuxIconFile.set(
        app.nativeDistributions.linux.iconFile
            .orElse(unpackDefaultResources.get { linuxIcon }),
    )
    packageTask.windowsIconFile.set(
        app.nativeDistributions.windows.iconFile
            .orElse(unpackDefaultResources.get { windowsIcon }),
    )
    val startupWMClass =
        app.nativeDistributions.linux.startupWMClass
            ?.takeIf { it.isNotBlank() }
            ?: app.mainClass?.replace('.', '-')
    if (startupWMClass != null) {
        packageTask.startupWMClass.set(startupWMClass)
    }
    packageTask.customNodePath.set(NucleusProperties.electronBuilderNodePath(project.providers))
    packageTask.configureNodeJs(project, app.nativeDistributions.nodejs)
    packageTask.publishMode.set(NucleusProperties.electronBuilderPublishMode(project.providers))
    packageTask.appxStoreLogo.set(app.nativeDistributions.windows.appx.storeLogo)
    packageTask.appxSquare44x44Logo.set(app.nativeDistributions.windows.appx.square44x44Logo)
    packageTask.appxSquare150x150Logo.set(app.nativeDistributions.windows.appx.square150x150Logo)
    packageTask.appxWide310x150Logo.set(app.nativeDistributions.windows.appx.wide310x150Logo)
    packageTask.linuxAfterInstall.set(app.nativeDistributions.linux.afterInstall)
    packageTask.linuxAfterRemove.set(app.nativeDistributions.linux.afterRemove)
    packageTask.linuxBeforeInstall.set(app.nativeDistributions.linux.beforeInstall)
    packageTask.linuxBeforeRemove.set(app.nativeDistributions.linux.beforeRemove)
    packageTask.distributions = app.nativeDistributions
    packageTask.targetArch.set(app.javaHomeProvider.map { jdkArch(java.io.File(it)).id })

    if (currentOS == OS.MacOS) {
        val mac = app.nativeDistributions.macOS
        packageTask.nonValidatedMacSigningSettings = mac.signing
        packageTask.nonValidatedMacBundleID.set(mac.bundleID)
        // A PKG is sandboxed (App Store) or not (Developer ID) by DSL choice; Flatpak always is.
        val sandboxed = app.nativeDistributions.isSandboxed(packageTask.targetFormat)
        packageTask.macAppStore.set(sandboxed)
        // Only the PKG task reads the install scripts. Wiring them everywhere would make a typo in
        // the path fail packageDmg / packageZip too, since Gradle checks every @InputFile exists.
        if (packageTask.targetFormat == TargetFormat.Pkg) {
            validatePkgScripts(mac.pkg)
            packageTask.macPkgPreInstall.set(mac.pkg.preInstall)
            packageTask.macPkgPostInstall.set(mac.pkg.postInstall)
        }
        val defaultAppEntitlements =
            if (sandboxed) {
                unpackDefaultResources.get { defaultSandboxEntitlements }
            } else {
                unpackDefaultResources.get { defaultEntitlements }
            }
        val defaultRuntimeEntitlements =
            if (sandboxed) {
                unpackDefaultResources.get { defaultSandboxRuntimeEntitlements }
            } else {
                unpackDefaultResources.get { defaultEntitlements }
            }
        packageTask.macEntitlementsFile.set(
            mac.entitlementsFile.orElse(defaultAppEntitlements),
        )
        packageTask.macRuntimeEntitlementsFile.set(
            mac.runtimeEntitlementsFile.orElse(defaultRuntimeEntitlements),
        )
        packageTask.macProvisioningProfile.set(mac.provisioningProfile)
        packageTask.macAppLinkHosts.set(provider { app.nativeDistributions.appLinkHosts })
        packageTask.macAppExtensions.set(macAppExtensionsWithWidgets())
        packageTask.macAppExtensionFiles.from(
            mac.appExtensions.extensions.flatMap {
                listOfNotNull(it.appex, it.entitlements, it.provisioningProfile)
            },
        )
        macWidgetsExtension()?.let { packageTask.macAppExtensionFiles.from(it.task) }
    }
}

internal fun JvmApplicationContext.configureCommonNotarizationSettings(notarizationTask: AbstractNotarizationTask) {
    val notarization = app.nativeDistributions.macOS.notarization
    notarizationTask.nonValidatedNotarizationSettings = notarization
    notarizationTask.onlyIf {
        val hasAppleId =
            !notarization.appleID.orNull.isNullOrEmpty() &&
                !notarization.password.orNull.isNullOrEmpty() &&
                !notarization.teamID.orNull.isNullOrEmpty()
        val hasKeychainProfile = !notarization.keychainProfile.orNull.isNullOrEmpty()
        val hasApiKey =
            !notarization.apiKey.orNull.isNullOrEmpty() &&
                !notarization.apiKeyId.orNull.isNullOrEmpty() &&
                !notarization.apiIssuer.orNull.isNullOrEmpty()
        val configured = hasAppleId || hasKeychainProfile || hasApiKey
        if (!configured) {
            it.logger.info("Notarization skipped: macOS notarization settings are not configured")
        }
        configured
    }
}

private fun <T : Any> TaskProvider<AbstractUnpackDefaultApplicationResourcesTask>.get(
    fn: AbstractUnpackDefaultApplicationResourcesTask.DefaultResourcesProvider.() -> Provider<T>,
) = flatMap { fn(it.resources) }

/**
 * Fails at configuration time on a PKG channel contradiction, rather than after minutes of
 * packaging: the Mac App Store rejects installer packages carrying install scripts (error 90254).
 * File-level checks (existence, shebang) stay in `MacPkgScripts` at execution time.
 */
internal fun validatePkgScripts(pkg: PkgSettings) {
    if (pkg.appStore && pkg.hasScripts) {
        error(
            "macOS { pkg { preInstall / postInstall } } requires pkg { appStore = false }: " +
                "the Mac App Store rejects installer packages that carry install scripts (error 90254).",
        )
    }
}

internal fun JvmApplicationContext.configurePlatformSettings(
    packageTask: AbstractJPackageTask,
    defaultResources: TaskProvider<AbstractUnpackDefaultApplicationResourcesTask>,
    sandboxed: Boolean = false,
) {
    packageTask.dependsOn(defaultResources)

    when (currentOS) {
        OS.Linux -> {
            app.nativeDistributions.linux.also { linux ->
                packageTask.iconFile.set(linux.iconFile.orElse(defaultResources.get { linuxIcon }))
                packageTask.fileAssociations.set(linux.fileAssociations)
            }
        }
        OS.Windows -> {
            app.nativeDistributions.windows.also { win ->
                packageTask.winConsole.set(win.console)
                packageTask.winCRuntimeDlls.set(
                    if (win.bundleCRuntime) MsvcRedistLocator.CPP_RUNTIME_DLLS else emptyList(),
                )
                packageTask.iconFile.set(win.iconFile.orElse(defaultResources.get { windowsIcon }))
                packageTask.fileAssociations.set(win.fileAssociations)
            }
        }
        OS.MacOS -> {
            app.nativeDistributions.macOS.also { mac ->
                packageTask.macPackageName.set(mac.packageName)
                packageTask.macDockName.set(
                    if (mac.setDockNameSameAsPackageName) {
                        provider {
                            mac.dockName
                                ?: mac.packageName
                                ?: packageNameProvider.get()
                        }
                    } else {
                        provider {
                            mac.dockName ?: packageNameProvider.get()
                        }
                    },
                )
                // The jpackage task always builds a RawAppImage, so the format says nothing about
                // the channel. Use the sandboxed flag instead: the sandboxed distributable feeds
                // the store formats (App Store PKG) and must pass --mac-app-store to jpackage so it
                // searches for the correct certificate type ("3rd Party Mac Developer Application").
                packageTask.macAppStore.set(sandboxed)
                packageTask.macAppCategory.set(mac.appCategory)
                packageTask.macMinimumSystemVersion.set(mac.minimumSystemVersion)
                val defaultAppEntitlements =
                    if (sandboxed) {
                        defaultResources.get { defaultSandboxEntitlements }
                    } else {
                        defaultResources.get { defaultEntitlements }
                    }
                val defaultRuntimeEntitlements =
                    if (sandboxed) {
                        defaultResources.get { defaultSandboxRuntimeEntitlements }
                    } else {
                        defaultResources.get { defaultEntitlements }
                    }
                packageTask.macEntitlementsFile.set(
                    mac.entitlementsFile.orElse(defaultAppEntitlements),
                )
                packageTask.macRuntimeEntitlementsFile.set(
                    mac.runtimeEntitlementsFile.orElse(defaultRuntimeEntitlements),
                )
                packageTask.packageBuildVersion.set(packageBuildVersionFor(packageTask.targetFormat))
                packageTask.nonValidatedMacBundleID.set(mac.bundleID)
                packageTask.macProvisioningProfile.set(mac.provisioningProfile)
                packageTask.macRuntimeProvisioningProfile.set(mac.runtimeProvisioningProfile)
                packageTask.macAppLinkHosts.set(provider { app.nativeDistributions.appLinkHosts })
                packageTask.macOsSdkVersion.set(mac.macOsSdkVersion)
                packageTask.macExtraPlistKeysRawXml.set(mac.infoPlistSettings.extraKeysRawXml)
                packageTask.macInfoPlistLocalizationsDir.set(mac.infoPlistSettings.localizationsDir)
                packageTask.macInfoPlistLocalizedStrings.set(
                    renderInfoPlistLocalizations(mac.infoPlistSettings.localizedStrings),
                )
                packageTask.nonValidatedMacSigningSettings = app.nativeDistributions.macOS.signing
                packageTask.iconFile.set(mac.iconFile.orElse(defaultResources.get { macIcon }))
                packageTask.fileAssociations.set(mac.fileAssociations)
                packageTask.urlProtocols.set(app.nativeDistributions.protocols)
                packageTask.macLayeredIcons.set(mac.layeredIconDir)
                packageTask.macLaunchAgents.set(mac.launchAgents.agents)
                packageTask.macAppExtensions.set(macAppExtensionsWithWidgets())
                packageTask.macAppExtensionFiles.from(
                    mac.appExtensions.extensions.flatMap {
                        listOfNotNull(it.appex, it.entitlements, it.provisioningProfile)
                    },
                )
                macWidgetsExtension()?.let { packageTask.macAppExtensionFiles.from(it.task) }
            }
        }
    }
}

private fun JvmApplicationContext.configureRunTask(
    exec: JavaExec,
    prepareAppResources: TaskProvider<Sync>,
    runProguard: Provider<AbstractProguardTask>?,
    patchMacJvmTask: TaskProvider<AbstractPatchMacJvmTask>?,
) {
    exec.dependsOn(prepareAppResources)

    exec.mainClass.set(app.mainClass)
    if (currentOS == OS.MacOS) {
        val sdkVersion = app.nativeDistributions.macOS.macOsSdkVersion
        if (sdkVersion != null && patchMacJvmTask != null) {
            exec.dependsOn(patchMacJvmTask)
            // Route the fork through a vtool-patched copy of the JDK so AppKit
            // gates Liquid Glass on. `javaLauncher` is finalized before
            // `doFirst`, so it must be wired at configuration time — but
            // reading the patch task's output from inside a `.map` chain
            // breaks the configuration cache (Gradle forbids querying a
            // property whose value depends on a task that hasn't completed).
            // Instead, resolve the patched binary path from `project.layout`
            // at config time; `dependsOn` guarantees the file exists by the
            // time the run task fires. Letting JavaExec stay in charge of
            // the fork is what allows IntelliJ's Gradle debugger to inject
            // JDWP and manage the process lifecycle.
            val patchedBinFile = project.layout.buildDirectory
                .file("nucleus/patched-jvm/bin/java")
                .get()
                .asFile
            val patchedJavaHomeFile = patchedBinFile.parentFile.parentFile
            exec.javaLauncher.set(
                app.javaHomeProvider.map { home ->
                    ExternalJavaLauncher(
                        javaBinary = patchedBinFile,
                        javaHome = patchedJavaHomeFile,
                        objects = project.objects,
                        metadataJavaHome = java.io.File(home),
                    )
                },
            )
            // `executable` isn't Provider-aware in Gradle 9, but it isn't
            // finalized before `doFirst` either — align it with the launcher
            // right before the action runs so the toolchain check passes.
            exec.doFirst {
                (it as JavaExec).executable(patchedBinFile.absolutePath)
            }
        } else {
            configureRunJavaHome(exec)
        }
    } else {
        configureRunJavaHome(exec)
    }
    exec.jvmArgs = devJvmArgs(prepareAppResources)
    exec.args = app.args

    if (runProguard != null) {
        exec.dependsOn(runProguard)
        exec.classpath = project.fileTree(runProguard.flatMap { it.destinationDir })
    } else {
        exec.useAppRuntimeFiles { (runtimeJars, _) ->
            classpath = runtimeJars
        }
    }
}

/**
 * The JVM arguments of a development launch (`run`, `runStoreKit`): app identity, updater test
 * switches, Dock name and icon, resources directory, splash, debug and dev AOT.
 */
private fun JvmApplicationContext.devJvmArgs(prepareAppResources: TaskProvider<Sync>): List<String> =
    arrayListOf<String>().apply {
        addAll(defaultJvmArgs(app.optNoJavaDesktop))
        // noJavaDesktop: `run` uses the full JDK, so hide the modules the packaged runtime drops.
        if (app.optNoJavaDesktop && !app.nativeDistributions.includeAllModules) {
            add("--limit-modules=" + runtimeModules(app).joinToString(","))
        }
        // Same collector in dev as in the packaged app; before app.jvmArgs so an
        // explicit -XX:+Use…GC there still wins.
        app.garbageCollector?.let { addAll(it.jvmArgs) }
        add("-D$APP_EXECUTABLE_TYPE=$EXECUTABLE_TYPE_DEV")
        add("-D$APP_ID=${resolvedAppIdProvider().get()}")
        // ./gradlew run -Pnucleus.updater.simulate=update / -Pnucleus.updater.feedUrl=<dir or url>
        UpdaterLaunchSettings.systemProperties(project.providers).forEach { (key, value) -> add("-D$key=$value") }

        if (currentOS == OS.MacOS) {
            val dockName =
                app.nativeDistributions.appName
                    ?: app.nativeDistributions.packageName
                    ?: project.name
            add("-Dapple.awt.application.name=$dockName")
            val file = app.nativeDistributions.macOS.iconFile.ioFileOrNull
            if (file != null) add("-Xdock:icon=$file")
        }

        addAll(app.jvmArgs)
        // debug { } and -Pnucleus.debug: the run task only, never a package
        val debugProperty = project.providers.gradleProperty(NUCLEUS_DEBUG_GRADLE_PROPERTY).orNull
        addAll(nucleusDebugJvmArgs(app, debugProperty, project.logger))
        val appResourcesDir = prepareAppResources.get().destinationDir
        add("-D$APP_RESOURCES_DIR=${appResourcesDir.absolutePath}")

        app.nativeDistributions.splashImage?.let { splash ->
            val splashFile = appResourcesDir.resolve(splash)
            if (splashFile.exists()) {
                add("-splash:${splashFile.absolutePath}")
            }
        }

        // Dev mode AOT: ./gradlew run -Paot=train|on|auto|off
        val aotCacheDir =
            project.layout.buildDirectory
                .dir("compose/aot-cache")
                .get()
                .asFile
        val devAotCache = java.io.File(aotCacheDir, "dev.aot")
        when (project.findProperty("aot")?.toString()) {
            "train" -> {
                aotCacheDir.mkdirs()
                add("-XX:AOTCacheOutput=${devAotCache.absolutePath}")
            }
            "on" -> {
                if (devAotCache.exists()) {
                    add("-XX:AOTCache=${devAotCache.absolutePath}")
                }
            }
            "auto" -> {
                if (devAotCache.exists()) {
                    add("-XX:AOTCache=${devAotCache.absolutePath}")
                } else {
                    aotCacheDir.mkdirs()
                    add("-XX:AOTCacheOutput=${devAotCache.absolutePath}")
                }
            }
            // "off" or absent → no-op
        }
    }

private fun JvmApplicationContext.configureFlattenJars(
    flattenJars: AbstractJarsFlattenTask,
    runProguard: Provider<AbstractProguardTask>?,
) {
    if (runProguard != null) {
        flattenJars.dependsOn(runProguard)
        flattenJars.inputFiles.from(runProguard.flatMap { it.destinationDir })
    } else {
        flattenJars.useAppRuntimeFiles { (runtimeJars, _) ->
            inputFiles.from(runtimeJars)
        }
    }

    flattenJars.flattenedJar.set(appTmpDir.file("flattenJars/flattened.jar"))
}

private fun JvmApplicationContext.configurePackageUberJarForCurrentOS(
    jar: Jar,
    flattenJars: Provider<AbstractJarsFlattenTask>,
) {
    jar.dependsOn(flattenJars)
    jar.from(project.zipTree(flattenJars.flatMap { it.flattenedJar }))
    // The other platforms' Skiko natives, which `skiko-awt-runtime-all` brings in.
    jar.exclude { isForeignSkikoNative(it.name) }

    app.mainClass?.let { jar.manifest.attributes["Main-Class"] = it }
    jar.manifest.attributes["Multi-Release"] = "true"
    jar.duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    jar.archiveAppendix.set(targetTarget.id)
    jar.archiveBaseName.set(packageNameProvider)
    jar.archiveVersion.set(packageVersionFor(TargetFormat.RawAppImage))
    jar.archiveClassifier.set(buildType.classifier)
    jar.destinationDirectory.set(
        jar.project.layout.buildDirectory
            .dir("compose/jars"),
    )

    jar.doLast {
        jar.logger.lifecycle("The jar is written to ${jar.archiveFile.ioFile.canonicalPath}")
    }
}

/**
 * Builds the list of JVM args needed for sandboxing (loading native libs from the resources directory
 * instead of extracting them at runtime).
 *
 * JNA-specific args are always included: they are harmless if JNA is not on the classpath
 * (the JVM simply ignores unknown system properties).
 *
 * Native libs are extracted flat into [resourcesPath] (no platform subdirectories),
 * so a single directory entry is sufficient for all lookup mechanisms.
 */
private fun sandboxingJvmArgs(resourcesPath: String): List<String> =
    listOf(
        "-Djava.library.path=$resourcesPath",
        "-Djna.nounpack=true",
        "-Djna.nosys=true",
        "-Djna.boot.library.path=$resourcesPath",
        "-Djna.library.path=$resourcesPath",
    )

/**
 * Registers (or reuses) the per-project task that produces a vtool-patched
 * copy of the source JDK's `java` binary for Liquid Glass. Shared across run
 * tasks of all build types since inputs (javaHome, SDK/min version) are
 * identical at the project level.
 */
private fun JvmApplicationContext.configureRunJavaHome(exec: JavaExec) {
    if (app.javaHomeOverride != null) {
        exec.javaLauncher.set(
            app.javaHomeProvider.map { home ->
                ExternalJavaLauncher(
                    javaBinary = java.io.File(javaExecutable(home)),
                    javaHome = java.io.File(home),
                    objects = project.objects,
                )
            },
        )
    } else {
        exec.executable(javaExecutable(app.javaHome))
    }
}

private fun JvmApplicationContext.registerPatchMacJvmTask(
    javaHome: Provider<String>,
    minVersion: String,
    sdkVersion: String,
): TaskProvider<AbstractPatchMacJvmTask> {
    val taskName = "nucleusPatchMacJvm"
    return if (project.tasks.names.contains(taskName)) {
        project.tasks.named(taskName, AbstractPatchMacJvmTask::class.java)
    } else {
        project.tasks.register(taskName, AbstractPatchMacJvmTask::class.java) {
            it.sourceJavaHome.set(javaHome)
            it.minimumSystemVersion.set(minVersion)
            it.sdkVersion.set(sdkVersion)
            it.outputJavaHome.set(project.layout.buildDirectory.dir("nucleus/patched-jvm"))
        }
    }
}

/**
 * `linux { flathub { } }` resolved for the generator and the `Tar` packaging, or `null` without an
 * `appId`. Every value is read when the task runs, from the DSL as a whole.
 */
internal fun JvmApplicationContext.flathubSpecOrNull(): Provider<FlathubSpec>? {
    val distributions = app.nativeDistributions
    val linux = distributions.linux
    val flathub = linux.flathub
    val appId = flathub.appId ?: return null
    val version = packageVersionFor(TargetFormat.Tar)
    val graalvm = app.graalvm
    val imageName = graalvm.imageName.orElse(packageNameProvider)
    return project.provider {
        val packageName = packageNameProvider.get()
        FlathubSpec(
            appId = appId,
            name = distributions.appName ?: packageName,
            version =
                project.findProperty("nucleus.flathub.releaseVersion")?.toString()
                    ?: flathub.releaseVersion
                    ?: version.get(),
            archiveVersion = version.get(),
            releaseDate =
                project.findProperty("nucleus.flathub.releaseDate")?.toString()
                    ?: java.time.LocalDate.now(java.time.ZoneOffset.UTC).toString(),
            runtime = flathub.runtime,
            runtimeVersion = flathub.runtimeVersion,
            sdk = flathub.sdk,
            finishArgs = flathub.finishArgs,
            executable =
                flathub.executable
                    ?: if (graalvm.isEnabled.get()) imageName.get() else "bin/$packageName",
            summary = flathub.summary.orEmpty(),
            description = flathub.description ?: distributions.description.orEmpty(),
            projectLicense = flathub.projectLicense.orEmpty(),
            developerId = flathub.developerId ?: appId.substringBeforeLast('.'),
            developerName = flathub.developerName ?: distributions.vendor.orEmpty(),
            homepage = distributions.homepage,
            bugtrackerUrl = flathub.bugtrackerUrl,
            vcsBrowserUrl = flathub.vcsBrowserUrl,
            categories =
                flathub.categories.ifEmpty {
                    (linux.appCategory ?: linux.menuGroup)
                        ?.split(';')
                        ?.map(String::trim)
                        ?.filter(String::isNotEmpty)
                        .orEmpty()
                },
            keywords = flathub.keywords,
            brandingLight = flathub.brandingLight,
            brandingDark = flathub.brandingDark,
            screenshots = flathub.screenshots.toList(),
            mimeTypes = linux.fileAssociations.map { FlathubMimeType(it.mimeType, it.extension, it.description) },
            urlSchemes = distributions.protocols.flatMap { it.schemes },
            arches = flathub.arches.sortedBy { it.ordinal },
        )
    }
}

/** Gives a `Tar` package task the Flathub metadata to bundle under `share/` when `flathub { }` is set. */
internal fun JvmApplicationContext.configureFlathubMetadata(
    task: AbstractElectronBuilderPackageTask,
    targetFormat: TargetFormat,
) {
    if (targetFormat != TargetFormat.Tar) return
    val spec = flathubSpecOrNull() ?: return
    val linux = app.nativeDistributions.linux
    task.flathubSpec.set(spec)
    task.flathubIcon.set(linux.flathub.iconFile.orElse(linux.iconFile))
}

/**
 * Registers `generateFlathubRepository` when `linux { flathub { appId } }` is set: the Flathub
 * repository of the app, built from its released `tar.gz` (see [AbstractGenerateFlathubRepositoryTask]).
 */
private fun JvmApplicationContext.registerFlathubRepositoryIfNeeded() {
    val flathub = app.nativeDistributions.linux.flathub
    val spec = flathubSpecOrNull() ?: return
    val appId = flathub.appId

    tasks.register<AbstractGenerateFlathubRepositoryTask>(
        taskNameAction = "generate",
        taskNameObject = "flathubRepository",
    ) {
        description = "Writes the Flathub manifest of the app, which repackages its released tar.gz"
        this.spec.set(spec)
        flathub.archiveUrl?.let(archiveUrl::set)
        project.findProperty("nucleus.flathub.localArchive")?.let { localArchive.set(project.file(it)) }
        outputDir.set(flathub.outputDir.orElse(project.layout.buildDirectory.dir("flathub/$appId")))
        // A clone of github.com/flathub/<appId> to update in place, without touching the build script.
        project.findProperty("nucleus.flathub.outputDir")?.let { outputDir.set(project.file(it)) }
    }
}
