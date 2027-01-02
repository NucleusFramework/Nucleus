// The GraalVM pipeline: one registration helper per platform and packaging step.
@file:Suppress("ktlint:standard:filename", "TooManyFunctions")

package dev.nucleusframework.desktop.application.internal

import java.util.concurrent.Callable
import dev.nucleusframework.desktop.application.dsl.FileAssociation
import dev.nucleusframework.desktop.application.dsl.GraalvmSettings
import dev.nucleusframework.desktop.application.dsl.MacAppExtension
import dev.nucleusframework.desktop.application.dsl.NativeImageMarch
import dev.nucleusframework.desktop.application.dsl.PackagingBackend
import dev.nucleusframework.desktop.application.dsl.TargetFormat
import dev.nucleusframework.desktop.application.dsl.UrlProtocol
import dev.nucleusframework.desktop.application.internal.InfoPlistBuilder.InfoPlistValue.InfoPlistListValue
import dev.nucleusframework.desktop.application.internal.InfoPlistBuilder.InfoPlistValue.InfoPlistMapValue
import dev.nucleusframework.desktop.application.internal.InfoPlistBuilder.InfoPlistValue.InfoPlistStringValue
import dev.nucleusframework.desktop.application.internal.files.nucleusNativeDir
import dev.nucleusframework.desktop.application.internal.files.skikoLibraryFileName
import dev.nucleusframework.desktop.application.internal.files.shipsSkikoBesideExecutable
import dev.nucleusframework.desktop.application.internal.files.skikoEntriesDroppedFromImage
import dev.nucleusframework.desktop.application.tasks.AbstractAssembleSandboxedGraalvmMacAppTask
import dev.nucleusframework.desktop.application.tasks.AbstractExtractNativeLibsTask
import dev.nucleusframework.desktop.application.tasks.AbstractGenerateMacLaunchAgentsTask
import dev.nucleusframework.desktop.application.tasks.AbstractStripNativeLibsFromJarsTask
import dev.nucleusframework.desktop.application.tasks.AbstractElectronBuilderPackageTask
import dev.nucleusframework.desktop.application.tasks.AbstractNotarizationTask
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
import org.gradle.api.DefaultTask
import org.gradle.api.Project
import org.gradle.api.Task
import org.gradle.api.artifacts.ProjectDependency
import org.gradle.api.file.Directory
import org.gradle.api.file.DuplicatesStrategy
import org.gradle.api.file.FileCollection
import org.gradle.api.file.RegularFile
import org.gradle.api.logging.Logger
import org.gradle.api.plugins.JavaPluginExtension
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.Copy
import org.gradle.api.tasks.Delete
import org.gradle.api.tasks.Exec
import org.gradle.api.tasks.JavaExec
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.Sync
import org.gradle.api.tasks.TaskProvider
import org.gradle.jvm.tasks.Jar
import org.gradle.jvm.toolchain.JavaLanguageVersion
import org.gradle.jvm.toolchain.JavaLauncher
import org.gradle.jvm.toolchain.JavaToolchainService
import org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType
import java.io.File

/** FILEVERSION / PRODUCTVERSION of a Windows version resource are four numbers. */
private const val WINDOWS_VERSION_COMPONENTS = 4

private fun graalvmDefaultJvmArgs(noJavaDesktop: Boolean): List<String> =
    buildList {
        add("-D$CONFIGURE_SWING_GLOBALS=true")
        if (currentOS == OS.MacOS && !noJavaDesktop) {
            add("--add-opens=java.desktop/sun.awt=ALL-UNNAMED")
            add("--add-opens=java.desktop/sun.lwawt=ALL-UNNAMED")
            add("--add-opens=java.desktop/sun.lwawt.macosx=ALL-UNNAMED")
        }
    }

// Oracle GraalVM ships PGO (--pgo / --pgo-instrument); community builds (GraalVM CE, Liberica
// NIK, Mandrel) reject those flags as unknown options. Detected from the resolved toolchain's
// `release` file, so a GRAALVM_HOME that disagrees with the declared distribution still
// degrades gracefully instead of failing the compile.
private fun isOracleGraalvm(javaHome: File): Boolean = isOracleGraalvmInstallation(javaHome)

// native-image reads arguments from an @argfile using the JDK argument-file syntax: tokens are
// separated by whitespace/newlines, double quotes group a token, and backslash is an escape
// character. Wrap every argument in double quotes and escape backslashes and quotes so Windows
// absolute paths (C:\Users\...) survive verbatim instead of being mangled by the tokenizer.
private fun escapeNativeImageArgFileArgument(arg: String): String =
    "\"" + arg.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

// The GraalVM native app folder, placed under `compose/binaries/<appDirName>/graalvm-app`
// to mirror the JVM distributable layout (`compose/binaries/<appDirName>/app`) instead of
// hiding it in the build tmp dir.
private val JvmApplicationContext.graalvmOutputDir: Provider<Directory>
    get() = app.nativeDistributions.outputBaseDir.map { it.dir("$appDirName/graalvm-app") }

/**
 * JVM `run` / jpackage already copy [appResourcesRootDir] via `prepareAppResources` and set
 * `compose.application.resources.dir`. GraalVM packaging did not, so sidecars such as
 * Dawn's `dxil.dll` / `dxcompiler.dll` were missing next to the native exe.
 */
private fun JvmApplicationContext.prepareAppResourcesTask(): TaskProvider<Sync> =
    project.tasks.named(
        "prepare${buildType.classifier.uppercaseFirstChar()}AppResources",
        Sync::class.java,
    )

private fun JvmApplicationContext.copyGraalvmAppResources(
    into: Provider<Directory>,
    extraDepends: List<TaskProvider<*>> = emptyList(),
    doNotTrack: Boolean = false,
): TaskProvider<Copy> {
    val prepareAppResources = prepareAppResourcesTask()
    return tasks.register<Copy>(
        taskNameAction = "copy",
        taskNameObject = "graalvmAppResources",
    ) {
        description = "Copy appResourcesRootDir contents next to the native executable"
        dependsOn(prepareAppResources)
        extraDepends.forEach { dependsOn(it) }
        if (doNotTrack) {
            doNotTrackState("Output directory is modified by downstream strip/codesign tasks")
        }
        from(prepareAppResources.map { it.destinationDir })
        into(into)
    }
}

/**
 * Copies the Nucleus JNI libraries the image was compiled without next to the executable, where
 * `GraalVmInitializer` points `java.library.path`.
 */
private fun JvmApplicationContext.copyGraalvmNucleusNatives(
    unpackNucleusNatives: TaskProvider<AbstractUnpackNucleusNativesTask>,
    into: Provider<Directory>,
    extraDepends: List<TaskProvider<*>> = emptyList(),
    doNotTrack: Boolean = false,
): TaskProvider<Copy> =
    tasks.register<Copy>(
        taskNameAction = "copy",
        taskNameObject = "graalvmNucleusNatives",
    ) {
        description = "Copy the Nucleus JNI libraries next to the native executable"
        extraDepends.forEach { dependsOn(it) }
        if (doNotTrack) {
            doNotTrackState("Output directory is modified by downstream strip/codesign tasks")
        }
        from(unpackNucleusNatives.flatMap { it.libsDir })
        into(into)
    }

@Suppress("LongMethod", "CyclomaticComplexMethod")
internal fun JvmApplicationContext.configureGraalvmApplication() {
    val graalvm = app.graalvm

    // Declared distribution. Community Edition is the default: it is GPLv2 + Classpath
    // Exception, so the GraalVM runtime libraries this plugin copies next to the executable
    // carry no redistribution-for-a-fee restriction. Oracle GraalVM is opt-in.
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
    // Forking a JVM out of the resolved GraalVM goes through a JavaLauncher, never through
    // `JavaExec.executable`: JavaExec validates that the two agree and fails with "Toolchain
    // from `executable` property does not match toolchain from `javaLauncher` property" as soon
    // as the GraalVM differs from the JVM `javaLauncher` defaults to (the Gradle daemon's).
    val graalvmJavaLauncher: Provider<JavaLauncher>
    if (graalvm.toolchain.autoDownload.get()) {
        // Auto-provisioned toolchain: GraalVM CE by default (Liberica NIK on Intel macs) is
        // downloaded on first use and cached under the Gradle user home, so once
        // provisioned resolution costs a single marker-file read. GRAALVM_HOME, when set to a
        // valid installation of the requested distribution, bypasses the download.
        // Provisioning goes through a ValueSource so the `tar` extraction stays
        // configuration-cache compatible, and stays lazy so merely realizing these tasks
        // (an IDE sync, `gradlew tasks`) never triggers a multi-GB download.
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
        // Gradle's toolchain machinery knows nothing about this installation, so wrap it in a
        // JavaLauncher of our own. Built inside the `map` so the launcher — and with it the
        // provisioning — stays as lazy as the home it points at.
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
    val mainClassName = app.mainClass

    // ── PGO (Profile-Guided Optimization, Oracle GraalVM only) ──
    // `runWithPgoInstrument` builds an instrumented image, runs the packaged app and records
    // a profile on exit; every later native-image build applies it automatically (--pgo=...),
    // replacing Oracle's default ML-inferred profile with real runtime data.
    // The instrumented compile is triggered by requesting the run task itself (detected via
    // startParameter, which is part of the configuration-cache key) or explicitly with
    // -Pnucleus.graalvm.pgo=instrument; -Pnucleus.graalvm.pgo=off ignores a recorded profile.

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

    // ── Quick build mode (dev) ──
    // `runGraalvmNative` is the fast dev loop: it forces native-image's quick-build mode (`-Ob`),
    // which skips most optimizations and slashes compile time, and also skips PGO/obfuscation.
    // `runGraalvmNativeDistributable` (and the create/package tasks) use the configured
    // optimization and full packaging. Detected from the invoked task name (like PGO instrument
    // above) and tracked as a compile input so switching between quick and distributable
    // re-compiles instead of serving the other mode's cached binary.
    val quickBuildRunTaskName = "run${buildType.classifier.uppercaseFirstChar()}GraalvmNative"
    val quickBuildRequested =
        project.gradle.startParameter.taskNames.any {
            it.substringAfterLast(':').equals(quickBuildRunTaskName, ignoreCase = true)
        }

    // Exact reachability metadata (dev loop only). See ExactReachabilityMetadata / issue #440.
    // Resolved packages are tracked as a compile input so switching OFF ↔ APP_PACKAGES /
    // packages(...) recompiles instead of reusing a binary with the other mode baked in.
    val exactReachabilitySetting = graalvm.exactReachabilityMetadata.get()
    val missingRegistrationMode =
        MissingRegistrationReportingMode.parse(
            NucleusProperties.graalvmMissingRegistration(project.providers).orNull,
        )

    // ── Uber JAR (reuse existing task) ──

    // We need the uber JAR from the existing pipeline (respects build type classifier)
    val uberJarTaskName = "package${buildType.classifier.uppercaseFirstChar()}UberJarForCurrentOS"
    val packageUberJar = project.tasks.named(uberJarTaskName, Jar::class.java)

    // The image is compiled from a copy without the Nucleus JNI libraries, which ship next to
    // the executable instead (see AbstractUnpackNucleusNativesTask). Skiko's library is left out
    // too wherever copyGraalvmSkikoLib puts it beside the executable: Skiko loads that copy from
    // java.home first, and the static analysis registers every native library of the classpath
    // as a resource (#821).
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
    // Agent writes to a temp dir, then automatically merges into the real config
    // without overwriting manually enriched entries (e.g. allDeclaredFields).

    val agentTempDir = appTmpDir.map { it.dir("graalvm/agentOutput") }

    tasks.register<JavaExec>(
        taskNameAction = "run",
        taskNameObject = "withNativeAgent",
    ) {
        description = "Run the app with the GraalVM native-image-agent to collect reflection metadata"

        mainClass.set(app.mainClass)
        // The launcher — not `executable`: JavaExec forks the JVM the launcher points at and
        // rejects an `executable` resolving to a different one. Wired as a provider so the
        // toolchain is only resolved when the task actually runs, never when it is merely
        // realized (an IDE sync, `gradlew tasks`).
        javaLauncher.set(graalvmJavaLauncher)

        useAppRuntimeFiles { (runtimeJars, _) ->
            classpath = runtimeJars
        }

        val prepareAppResources = prepareAppResourcesTask()
        dependsOn(prepareAppResources)

        jvmArgs =
            buildList {
                addAll(graalvmDefaultJvmArgs(app.optNoJavaDesktop))
                addAll(
                    app.jvmArgs.filter { arg ->
                        // Exclude jpackage-specific artificial args
                        !arg.startsWith("-splash:\$APPDIR/") &&
                            !arg.startsWith("-D$APP_EXECUTABLE_TYPE=") &&
                            !arg.startsWith("-D$APP_RESOURCES_DIR=")
                    },
                )
                add("-D$APP_RESOURCES_DIR=${prepareAppResources.get().destinationDir.absolutePath}")

                if (currentOS == OS.MacOS) {
                    val dockName =
                        app.nativeDistributions.appName
                            ?: app.nativeDistributions.packageName
                            ?: project.name
                    add("-Dapple.awt.application.name=$dockName")
                }

                val tempDir =
                    agentTempDir
                        .get()
                        .asFile
                        .apply { mkdirs() }
                        .absolutePath
                add("-agentlib:native-image-agent=config-output-dir=$tempDir")
            }

        args = app.args

        // Capture all values at configuration time to avoid serializing
        // JvmApplicationContext into the configuration cache.
        val resolvedTargetDir: File =
            if (nativeImageConfigDir.isPresent) {
                nativeImageConfigDir.get().asFile
            } else {
                project.layout.projectDirectory
                    .dir("graalvm")
                    .asFile
            }
        val resolvedAgentDir: File = agentTempDir.get().asFile
        val resolvedPlatform: String =
            when (currentOS) {
                OS.Windows -> "windows"
                OS.MacOS -> "macos"
                OS.Linux -> "linux"
            }
        val resolvedMainClass: String? = mainClassName
        val resolvedRepoDirsFile: File = appTmpDir.get().file("graalvm/metadataRepoDirs.txt").asFile
        val resolvedStaticDir: File = appTmpDir.get().dir("graalvm/staticAnalysis").asFile
        val resolvedLibraryMetadataDir: File = appTmpDir.get().dir("graalvm/libraryMetadata").asFile

        // After the agent finishes, merge results into the real config
        doLast {
            mergeReachabilityMetadata(resolvedAgentDir, resolvedTargetDir)

            // Also merge individual config files the agent may produce
            listOf(
                "reflect-config.json",
                "jni-config.json",
                "resource-config.json",
                "proxy-config.json",
                "serialization-config.json",
            ).forEach { fileName ->
                mergeJsonArrayConfig(
                    agentFile = File(resolvedAgentDir, fileName),
                    targetFile = File(resolvedTargetDir, fileName),
                )
            }

            // Deduplicate: remove entries already provided by library JARs (L1),
            // plugin platform metadata (L3), Oracle repo (L2), static analysis,
            // and native-image.properties resource patterns.
            val runtimeClasspath = classpath.files

            // Collect extra metadata directories: Oracle repo (L2), static analysis, library metadata (L1)
            val extraDirs = mutableListOf<File>()
            if (resolvedRepoDirsFile.exists()) {
                resolvedRepoDirsFile
                    .readLines()
                    .filter { line -> line.isNotBlank() }
                    .forEach { dirPath -> extraDirs.add(File(dirPath)) }
            }
            if (resolvedStaticDir.isDirectory) {
                extraDirs.add(resolvedStaticDir)
            }
            if (resolvedLibraryMetadataDir.isDirectory) {
                extraDirs.add(resolvedLibraryMetadataDir)
            }

            deduplicateAgainstLibraryMetadata(
                runtimeClasspath,
                resolvedTargetDir,
                resolvedPlatform,
                resolvedMainClass,
                extraDirs,
            )

            logger.lifecycle("Native-image agent config merged into: $resolvedTargetDir")
        }
    }

    // ── Platform-specific pre-compile tasks ──

    val nativeCompileDir = appTmpDir.map { it.dir("graalvm/nativeCompile") }
    val imageName = graalvm.imageName.orElse(packageNameProvider)
    val binaryName = imageName.map { executableName(it) }

    // macOS: compile C stubs (built-in stub unless user overrides via cStubsSrc)
    val compileStubs =
        if (currentOS == OS.MacOS) {
            // Resolve the stub source file and output at configuration time to
            // avoid capturing DSL/Project references in the doLast closure,
            // which would break the configuration cache.
            val resolvedStubSrc: File? =
                graalvm.macOS.cStubsSrc.orNull
                    ?.asFile
            val stubOutFile: File = appTmpDir.get().asFile.resolve("graalvm/cursor_stub.o")
            val stubCFile: File = appTmpDir.get().asFile.resolve("graalvm/cursor_stub.c")

            tasks.register<DefaultTask>(
                taskNameAction = "compile",
                taskNameObject = "graalvmStubs",
            ) {
                description = "Compile C stubs for symbols referenced by AWT flat-namespace dylibs"

                outputs.file(stubOutFile)
                if (resolvedStubSrc != null) {
                    inputs.file(resolvedStubSrc)
                }

                doLast {
                    val srcFile =
                        resolvedStubSrc ?: run {
                            // Generate the default no-op stub in the temp dir.
                            stubCFile.parentFile.mkdirs()
                            stubCFile.writeText(
                                """
                                /* Stub for the removed java.awt.Cursor.finalizeImpl() native method.
                                   libawt.dylib was compiled with -flat_namespace and references this symbol.
                                   A no-op stub exports the symbol so dyld can satisfy the reference at load time. */
                                void Java_java_awt_Cursor_finalizeImpl(void) {}

                                /* Initialize the JDK platform ("JNU") encoding on the *bundled* libjava.dylib.
                                   Oracle GraalVM's native image links its own static libjava, but the bundled
                                   AWT dylibs (libawt/libfontmanager) load @rpath/libjava.dylib — a separate
                                   copy whose C `fastEncoding` global is never initialized, so the first AWT
                                   JNI_OnLoad C->Java string conversion aborts with "platform encoding not
                                   initialized". We dlopen the *same* bundled dylib (dyld shares it by path
                                   with the one the AWT libs load) and call its exported InitializeEncoding,
                                   using the JNIEnv passed from SubstrateVM. Compiled into the image and linked
                                   via -H:NativeLinkerOption; invoked from PlatformEncodingInitializer. */
                                #include <dlfcn.h>
                                typedef void (*nucleus_init_enc_t)(void *env, const char *name);
                                void nucleus_init_platform_encoding(void *env) {
                                    nucleus_init_enc_t fn = (nucleus_init_enc_t) dlsym(RTLD_DEFAULT, "InitializeEncoding");
                                    if (!fn) {
                                        void *h = dlopen("@executable_path/libjava.dylib", RTLD_GLOBAL | RTLD_NOW);
                                        if (h) fn = (nucleus_init_enc_t) dlsym(h, "InitializeEncoding");
                                    }
                                    if (fn) fn(env, "UTF-8");
                                }
                                """.trimIndent(),
                            )
                            stubCFile
                        }

                    stubOutFile.parentFile.mkdirs()
                    val process =
                        ProcessBuilder("clang", "-c", srcFile.absolutePath, "-o", stubOutFile.absolutePath)
                            .inheritIO()
                            .start()
                    check(process.waitFor() == 0) { "clang failed compiling $srcFile" }
                }
            }
        } else {
            null
        }

    // ── Default resources (icons, entitlements) — reuse the one from configureJvmApplication ──

    val unpackDefaultResources =
        project.tasks.named(
            "unpackDefaultComposeDesktopJvmApplicationResources",
            AbstractUnpackDefaultApplicationResourcesTask::class.java,
        )

    // Windows: generate .rc resource and compile to .res
    val generateWindowsResources =
        if (currentOS == OS.Windows) {
            // Capture all DSL values at configuration time to avoid serializing
            // Project/SourceSet references into the configuration cache.
            val winPkgName = packageNameProvider
            val winPkgVersion = packageVersionFor(TargetFormat.Exe)
            val winCopyright = provider { app.nativeDistributions.copyright.orEmpty() }
            // FileDescription is the string Windows Task Manager shows as the process
            // "Name", so it must carry the human app name (appName), not the description.
            // Falls back to packageName when appName is unset.
            val winDisplayName =
                provider {
                    app.nativeDistributions.appName
                        ?: app.nativeDistributions.packageName
                        ?: packageNameProvider.get()
                }
            val winIconFile =
                app.nativeDistributions.windows.iconFile
                    .orElse(unpackDefaultResources.flatMap { it.resources.windowsIcon })

            tasks.register<DefaultTask>(
                taskNameAction = "generate",
                taskNameObject = "graalvmWindowsResources",
            ) {
                dependsOn(unpackDefaultResources)
                description =
                    "Generate and compile Windows resource file (.rc -> .res) for native image icon and version info"

                val rcFile = appTmpDir.map { it.file("graalvm/icon.rc") }
                val resFile = appTmpDir.map { it.file("graalvm/icon.res") }

                outputs.file(resFile)
                inputs.file(winIconFile)
                inputs.property("pkgName", winPkgName)
                inputs.property("pkgVersion", winPkgVersion)
                inputs.property("copyright", winCopyright)
                inputs.property("displayName", winDisplayName)
                inputs.property("imageName", imageName)

                doLast {
                    val rcDir = rcFile.get().asFile.parentFile
                    rcDir.mkdirs()

                    val pkgName = winPkgName.get()
                    val pkgVersion = winPkgVersion.get()
                    val copyright = winCopyright.get()
                    val displayName = winDisplayName.get()
                    // FILEVERSION / PRODUCTVERSION are four numbers: a SemVer suffix would leak
                    // into them ("2.3.5-beta.7" -> 2,3,0,7). The string values keep the full version.
                    val versionParts =
                        pkgVersion.withoutSemVerSuffix().split(".").map { part -> part.toIntOrNull() ?: 0 }
                    val numericVersion =
                        List(WINDOWS_VERSION_COMPONENTS) { index -> versionParts.getOrElse(index) { 0 } }
                            .joinToString(",")

                    // Generate Windows side-by-side fusion manifest:
                    //  - DPI awareness (Per-Monitor V2)
                    //  - activeCodePage = UTF-8 (Windows 10 1903+) — works around a SubstrateVM
                    //    bug where LoadLibraryA receives UTF-8 bytes interpreted as the system
                    //    ANSI codepage, breaking native-image apps installed under non-ASCII
                    //    paths (Hebrew/Arabic/Cyrillic/CJK usernames). See oracle/graal#8095
                    //    and #10237 — the GraalVM team explicitly recommends this manifest.
                    //  - longPathAware: opt into >MAX_PATH paths.
                    val manifestFile = File(rcDir, "dpiaware.manifest")
                    manifestFile.writeText(
                        """
                        |<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                        |<assembly xmlns="urn:schemas-microsoft-com:asm.v1" manifestVersion="1.0"
                        |          xmlns:asmv3="urn:schemas-microsoft-com:asm.v3">
                        |  <asmv3:application>
                        |    <asmv3:windowsSettings>
                        |      <dpiAware xmlns="http://schemas.microsoft.com/SMI/2005/WindowsSettings">true/PM</dpiAware>
                        |      <dpiAwareness xmlns="http://schemas.microsoft.com/SMI/2016/WindowsSettings">PerMonitorV2,PerMonitor</dpiAwareness>
                        |      <activeCodePage xmlns="http://schemas.microsoft.com/SMI/2019/WindowsSettings">UTF-8</activeCodePage>
                        |      <longPathAware xmlns="http://schemas.microsoft.com/SMI/2016/WindowsSettings">true</longPathAware>
                        |    </asmv3:windowsSettings>
                        |  </asmv3:application>
                        |</assembly>
                        """.trimMargin(),
                    )

                    val rcContent =
                        buildString {
                            // The .rc is written as UTF-8 below; tell rc.exe to parse it as
                            // UTF-8 instead of the system ANSI codepage, otherwise non-ASCII
                            // VERSIONINFO strings (Hebrew/Arabic/CJK app names) become mojibake.
                            appendLine("#pragma code_page(65001)")
                            appendLine()
                            appendLine("1 ICON \"${winIconFile.get().asFile.absolutePath.replace("\\", "\\\\")}\"")
                            appendLine()
                            // Embed DPI-aware manifest (RT_MANIFEST = 24)
                            appendLine("1 24 \"${manifestFile.absolutePath.replace("\\", "\\\\")}\"")
                            appendLine()
                            appendLine("1 VERSIONINFO")
                            appendLine("FILEVERSION $numericVersion")
                            appendLine("PRODUCTVERSION $numericVersion")
                            appendLine("BEGIN")
                            appendLine("  BLOCK \"StringFileInfo\"")
                            appendLine("  BEGIN")
                            appendLine("    BLOCK \"040904B0\"")
                            appendLine("    BEGIN")
                            appendLine("      VALUE \"FileDescription\", \"$displayName\"")
                            appendLine("      VALUE \"FileVersion\", \"$pkgVersion\"")
                            appendLine("      VALUE \"InternalName\", \"$pkgName\"")
                            appendLine("      VALUE \"LegalCopyright\", \"$copyright\"")
                            appendLine("      VALUE \"OriginalFilename\", \"${imageName.get()}.exe\"")
                            appendLine("      VALUE \"ProductName\", \"$displayName\"")
                            appendLine("      VALUE \"ProductVersion\", \"$pkgVersion\"")
                            appendLine("    END")
                            appendLine("  END")
                            appendLine("  BLOCK \"VarFileInfo\"")
                            appendLine("  BEGIN")
                            appendLine("    VALUE \"Translation\", 0x0409, 0x04B0")
                            appendLine("  END")
                            appendLine("END")
                        }
                    rcFile.get().asFile.writeText(rcContent)

                    // Compile .rc to .res using rc.exe
                    val arch =
                        when (currentArch) {
                            Arch.X64 -> "x64"
                            Arch.Arm64 -> "arm64"
                        }
                    val rcExe =
                        WindowsKitsLocator.locateRc(arch)
                            ?: error(
                                "Could not locate rc.exe from Windows SDK. " +
                                    "Ensure Windows SDK is installed.",
                            )

                    val processBuilder =
                        ProcessBuilder(
                            rcExe.absolutePath,
                            "/fo",
                            resFile.get().asFile.absolutePath,
                            rcFile.get().asFile.absolutePath,
                        )
                    processBuilder.inheritIO()
                    val process = processBuilder.start()
                    val exitCode = process.waitFor()
                    check(exitCode == 0) { "rc.exe failed with exit code $exitCode" }
                }
            }
        } else {
            null
        }

    // ── Platform metadata (Level 3) ──
    // Write AWT/Java2D/font reflection entries for the current OS into a build directory
    // so native-image picks them up alongside the project's own metadata.

    val platformMetadataDir = appTmpDir.map { it.dir("graalvm/platformMetadata") }

    val generatePlatformMetadata =
        tasks.register<DefaultTask>(
            taskNameAction = "generate",
            taskNameObject = "graalvmPlatformMetadata",
        ) {
            description = "Generate platform-specific GraalVM metadata for AWT/Java2D and main class"
            val headlessForMetadata = graalvm.headless.get()
            val noJavaDesktopForMetadata = app.optNoJavaDesktop
            inputs.property("mainClass", mainClassName.orEmpty())
            inputs.property("headless", headlessForMetadata)
            inputs.property("noJavaDesktop", noJavaDesktopForMetadata)
            outputs.dir(platformMetadataDir)

            doLast {
                val platform =
                    when (currentOS) {
                        OS.Windows -> "windows"
                        OS.MacOS -> "macos"
                        OS.Linux -> "linux"
                    }
                writePlatformMetadata(
                    platform,
                    platformMetadataDir.get().asFile,
                    mainClassName,
                    headless = headlessForMetadata,
                    noJavaDesktop = noJavaDesktopForMetadata,
                )
                val headlessSuffix = if (headlessForMetadata) ", headless" else ""
                logger.lifecycle(
                    "Platform metadata ($platform$headlessSuffix) written to: ${platformMetadataDir.get().asFile}",
                )
            }
        }

    // ── Oracle GraalVM Reachability Metadata Repository ──
    // Resolves metadata from the community-maintained repository for runtime dependencies.
    // Uses a custom task that resolves both the ZIP and the runtime classpath at execution time.

    val metadataRepoDirsFile = appTmpDir.map { it.file("graalvm/metadataRepoDirs.txt") }
    val metadataRepoOutputDir = appTmpDir.map { it.dir("graalvm/metadataRepository") }

    // Wire the metadata ZIP via a detached configuration (FileCollection is config-cache safe)
    val metadataZipDep =
        project.dependencies.create(
            "org.graalvm.buildtools:graalvm-reachability-metadata:" +
                "${graalvm.metadataRepository.version.get()}:repository@zip",
        )
    val metadataZipConfig =
        project.configurations
            .detachedConfiguration(metadataZipDep)
            .apply { isTransitive = false }

    // Wire runtime classpath (FileCollection is config-cache safe)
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

    // ── Static bytecode analysis ──
    // Scans all runtime classpath JARs to auto-detect reflection, JNI, and resource
    // metadata that can be discovered statically (Class.forName, ServiceLoader,
    // native methods, etc.). Output is passed as an additional config directory.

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
                    task.noJavaDesktop.set(app.optNoJavaDesktop)
                    // The JDK native-image will actually run on, not the requested language version.
                    task.targetJavaVersion.set(graalvmJavaLauncher.map(::javaFeatureVersion))
                    if (runtimeCfg != null) {
                        task.runtimeClasspath.from(runtimeCfg)
                    }
                    // Project class dirs for orphan / project-class detectors (#441).
                    // Resolve from the application target's compilation output so KMP
                    // named targets (jvm("desktop") → classes/kotlin/desktop/main) work;
                    // hardcoding jvm/main misses Room *_Impl and friends on those apps.
                    wireProjectClassOutputs(task)
                }
            }

    // ── Per-library metadata filtering (L1) ──
    // Reads per-library JSON files from the plugin JAR, includes only those whose
    // matchPackages are found on the runtime classpath, and merges into a single output.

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
                    task.noJavaDesktop.set(app.optNoJavaDesktop)
                    task.targetJavaVersion.set(graalvmJavaLauncher.map(::javaFeatureVersion))
                    if (runtimeCfg != null) {
                        task.runtimeClasspath.from(runtimeCfg)
                    }
                }
            }

    // ── Project resource auto-inclusion ──
    // The app's own resources live in the uber JAR but native-image only embeds *registered*
    // resources. Dynamic getResourceAsStream(computedPath) calls cannot be resolved statically,
    // so resources loaded by a computed path (e.g. markdown listed in an index) are silently
    // dropped. Register the project's resource roots as globs, mirroring the JVM distribution.
    // Resource directories are resolved eagerly at configuration time (config-cache safe: only
    // File paths are captured, not Project references).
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
                        // The native modules write their .so into src/main/resources/nucleus/native
                        // (a resource dir this task reads) — depend on their build tasks so Gradle
                        // doesn't flag the implicit dependency.
                        // Lazy, like the directories: the modules (and their tasks) may not be
                        // configured yet when the app is.
                        task.dependsOn(Callable { collectNativeBuildTasks(runtimeCfg?.name) })
                        task.outputDir.set(projectResourceMetadataDir)
                    }
                }
        } else {
            null
        }

    // ── Cleanup manual metadata ──
    // Removes entries from the project's reachability-metadata.json that are already
    // covered by L1 (library JARs), L2 (Oracle repo), L3 (platform), or static analysis.
    // Also reports (opt-in removes) types that do not exist on the runtime classpath.

    // Exact packages for the cleanup gate (same list as the dev-loop compile input).
    // When non-empty, unresolvable types under these prefixes stay — under exact mode
    // they restore ClassNotFoundException for optional-dependency probes (issue #439).
    val (cleanupExactPackages, _) =
        resolveExactReachabilityPackages(exactReachabilitySetting, mainClassName)

    project.tasks
        .register(
            "cleanupGraalvmMetadata",
            CleanupGraalvmMetadataTask::class.java,
        ).configure { task ->
            task.description =
                "Remove entries from manual reachability-metadata.json that are already managed by Nucleus " +
                    "(and report unresolvable types; remove with -Pnucleus.graalvm.cleanup.removeUnresolvable=true)"
            task.group = NUCLEUS_TASK_GROUP
            task.dependsOn(resolveReachabilityMetadata)
            task.dependsOn(analyzeStaticMetadata)
            task.dependsOn(filterLibraryMetadata)

            if (runtimeCfg != null) {
                task.runtimeClasspath.from(runtimeCfg)
            }
            task.targetJavaVersion.set(graalvmJavaLauncher.map(::javaFeatureVersion))
            task.metadataRepoDirsFile.set(project.layout.file(metadataRepoDirsFile.map { it.asFile }))
            task.staticAnalysisDir.from(staticMetadataDir)
            task.staticAnalysisDir.from(libraryMetadataDir)
            task.platformName.set(
                when (currentOS) {
                    OS.Windows -> "windows"
                    OS.MacOS -> "macos"
                    OS.Linux -> "linux"
                },
            )
            task.mainClass.set(mainClassName.orEmpty())
            task.configDir.set(
                if (nativeImageConfigDir.isPresent) {
                    nativeImageConfigDir.get().asFile
                } else {
                    project.layout.projectDirectory
                        .dir("graalvm")
                        .asFile
                },
            )
            task.removeUnresolvable.set(
                NucleusProperties.graalvmCleanupRemoveUnresolvable(project.providers),
            )
            task.dryRun.set(
                NucleusProperties.graalvmCleanupDryRun(project.providers),
            )
            task.exactReachabilityPackages.set(cleanupExactPackages)
        }

    // ── nativeImageCompile ──
    // One registration for the regular image and, with a macOS App Store format, the sandboxed
    // one: the same arguments and inputs, compiled from other JARs (extra classpath entry) with
    // extra arguments placed before the user's buildArgs. Both stay unset for the regular image,
    // whose inputs and command line are therefore unchanged.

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
            dependsOn(generatePlatformMetadata)
            dependsOn(resolveReachabilityMetadata)
            dependsOn(analyzeStaticMetadata)
            dependsOn(filterLibraryMetadata)
            generateProjectResourceMetadata?.let { dependsOn(it) }
            compileStubs?.let { dependsOn(it) }
            generateWindowsResources?.let { dependsOn(it) }

            val outputDir = compileDir.get().asFile
            outputs.dir(outputDir)

            val nativeImageExe =
                graalvmHome.map { home ->
                    val binDir = File(home).resolve("bin")
                    // BellSoft Liberica NIK ships native-image.cmd on Windows;
                    // Oracle GraalVM ships native-image.exe. Prefer .cmd if present.
                    if (currentOS == OS.Windows) {
                        val cmd = binDir.resolve("native-image.cmd")
                        if (cmd.exists()) {
                            cmd.absolutePath
                        } else {
                            binDir.resolve("native-image.exe").absolutePath
                        }
                    } else {
                        binDir.resolve("native-image").absolutePath
                    }
                }

            // Set in doFirst rather than here: resolving it at configuration/realization time
            // would download the toolchain just to list tasks or sync the IDE.
            doFirst { executable = nativeImageExe.get() }

            // Control the minos in LC_BUILD_VERSION at link time
            if (currentOS == OS.MacOS) {
                environment("MACOSX_DEPLOYMENT_TARGET", graalvm.macOS.minimumSystemVersion.get())
            }

            // Resolve all project / provider references at configuration time
            // (config-cache safe) — only the exists() checks and file reads
            // need to happen at execution time.
            val resolvedConfigDir =
                if (nativeImageConfigDir.isPresent) {
                    nativeImageConfigDir.get().asFile
                } else {
                    project.layout.projectDirectory
                        .dir("graalvm")
                        .asFile
                }
            val resolvedLibraryMetadataDir = libraryMetadataDir.get().asFile
            val resolvedPlatformMetadataDir = platformMetadataDir.get().asFile
            val resolvedStaticMetadataDir = staticMetadataDir.get().asFile
            val resolvedProjectResourceMetadataDir =
                if (generateProjectResourceMetadata != null) projectResourceMetadataDir.get().asFile else null
            val resolvedMetadataRepoDirsFile = metadataRepoDirsFile.get().asFile
            val resolvedBuildArgs = graalvm.buildArgs.get()
            // Default: portable baseline everywhere, except macOS on Apple Silicon where the
            // armv8-a baseline is already universal so "native" is a free perf win.
            val resolvedMarch =
                (
                    graalvm.march.orNull ?: if (currentOS == OS.MacOS && currentArch == Arch.Arm64) {
                        NativeImageMarch.NATIVE
                    } else {
                        NativeImageMarch.COMPATIBILITY
                    }
                ).flag
            // Quick build (`-Ob`) wins over the configured optimization for the fast dev run.
            val resolvedQuickBuild = quickBuildRequested
            val resolvedOptimizationFlag =
                if (resolvedQuickBuild) "-Ob" else graalvm.optimization.orNull?.flag
            val resolvedAllCharsets = graalvm.allCharsets.get()
            val resolvedMlProfileInference = graalvm.mlProfileInference.get()
            val resolvedPgoMode = pgoMode
            val resolvedPgoEnabled = graalvm.pgo.enabled.get()
            val resolvedPgoProfile = pgoProfileFile
            val resolvedAdvancedObfuscation = graalvm.advancedObfuscation.get()
            // Exact reachability: only the package list matters for the image binary; the
            // reporting mode is a runtime flag on runGraalvmNative. Track the packages (and
            // whether we are in quick-build) so a mode/package change recompiles.
            val (resolvedExactPackages, resolvedExactPackageWarning) =
                resolveExactReachabilityPackages(exactReachabilitySetting, mainClassName)
            val resolvedMissingRegistrationMode = missingRegistrationMode
            val resolvedMaxHeapSize = graalvm.maxHeapSize.orNull
            val resolvedMaxHeapSizePercent = graalvm.maxHeapSizePercent.get()
            val resolvedGarbageCollector = graalvm.garbageCollector.orNull
            val resolvedImageName = imageName.get()
            val resolvedHeadless = graalvm.headless.get()
            val resolvedNoJavaDesktop = app.optNoJavaDesktop
            val resolvedUberJar = uberJarFile.get().asFile.absolutePath
            val resolvedExtraClasspath = extraClasspath?.get()?.asFile?.absolutePath
            val resolvedMacOsMinVersion =
                if (currentOS == OS.MacOS) graalvm.macOS.minimumSystemVersion.get() else null
            // Keep File (not path strings) so inputs and -H:NativeLinkerOption share one value.
            val resolvedStubObjFile: File? =
                if (currentOS == OS.MacOS && compileStubs != null) {
                    appTmpDir.get().file("graalvm/cursor_stub.o").asFile
                } else {
                    null
                }
            val resolvedResFile: File? =
                if (currentOS == OS.Windows && generateWindowsResources != null) {
                    appTmpDir.get().file("graalvm/icon.res").asFile
                } else {
                    null
                }

            // ── Inputs ──
            // Args are assembled in doFirst, so Gradle cannot infer them from the command
            // line. Declare every value that affects the binary here in one place (issue #431).
            // Prefer producer task outputs for generated dirs so fingerprinting stays tied
            // to the tasks that write them (dependsOn alone does not make outputs inputs).
            //
            // Optional paths that may not exist (user graalvm/ dir, Oracle extraction tree
            // when the repo is empty, PGO profile before the first instrumented run) use
            // fileTree / files() — inputs.dir(...).optional() still fails validation in
            // Gradle 9 when the path is set but missing.
            inputs.file(uberJarFile)
            extraClasspath?.let { inputs.file(it).withPropertyName("extraClasspath") }
            if (extraArgs.isNotEmpty()) inputs.property("extraArgs", extraArgs)
            inputs
                .files(project.fileTree(resolvedConfigDir))
                .withPropertyName("nativeImageConfigDir")
            inputs
                .dir(filterLibraryMetadata.flatMap { it.outputDir })
                .withPropertyName("libraryMetadataDir")
            inputs
                .files(generatePlatformMetadata.map { it.outputs.files })
                .withPropertyName("platformMetadataDir")
            inputs
                .dir(analyzeStaticMetadata.flatMap { it.outputDir })
                .withPropertyName("staticMetadataDir")
            generateProjectResourceMetadata?.let { producer ->
                inputs
                    .dir(producer.flatMap { it.outputDir })
                    .withPropertyName("projectResourceMetadataDir")
            }
            // Path list + extracted tree: a repo ZIP change that reuses the same relative
            // dir names must still recompile.
            inputs.files(project.layout.files(metadataRepoDirsFile)).withPropertyName("metadataRepoDirsFile")
            inputs
                .files(metadataRepoOutputDir.map { project.fileTree(it.asFile) })
                .withPropertyName("metadataRepositoryDir")
            resolvedStubObjFile?.let {
                inputs.files(project.layout.files(it)).withPropertyName("cursorStubObj")
            }
            resolvedResFile?.let {
                inputs.files(project.layout.files(it)).withPropertyName("windowsIconRes")
            }
            inputs.files(project.files(pgoProfileFile)).withPropertyName("pgoProfile")
            inputs.property("quickBuild", resolvedQuickBuild)
            inputs.property("optimization", resolvedOptimizationFlag.orEmpty())
            inputs.property("advancedObfuscation", resolvedAdvancedObfuscation)
            inputs.property(
                "exactReachabilityMetadata",
                if (resolvedQuickBuild) resolvedExactPackages.joinToString(",") else "off",
            )
            inputs.property("maxHeapSize", resolvedMaxHeapSize.orEmpty())
            inputs.property("maxHeapSizePercent", resolvedMaxHeapSizePercent)
            inputs.property("garbageCollector", resolvedGarbageCollector?.name.orEmpty())
            inputs.property("march", resolvedMarch)
            inputs.property("allCharsets", resolvedAllCharsets)
            inputs.property("mlProfileInference", resolvedMlProfileInference)
            inputs.property("buildArgs", resolvedBuildArgs)
            inputs.property("pgoMode", resolvedPgoMode)
            inputs.property("pgoEnabled", resolvedPgoEnabled)
            inputs.property("imageName", resolvedImageName)
            inputs.property("headless", resolvedHeadless)
            inputs.property("noJavaDesktop", resolvedNoJavaDesktop)
            if (resolvedMacOsMinVersion != null) {
                inputs.property("macOsMinVersion", resolvedMacOsMinVersion)
            }

            doFirst {
                outputDir.mkdirs()

                // Resolved here, not at configuration time: this is the call that provisions the
                // toolchain, and it must only happen when a native image is actually built.
                val resolvedGraalvmHome = graalvmHome.get()

                // PGO, obfuscation and --gc=G1 are Oracle GraalVM-only: community toolchains
                // (GraalVM CE, Liberica NIK, Mandrel) reject them as unknown options. Gate on the
                // resolved toolchain so a committed profile never breaks builds on those JDKs.
                val oracleGraalvm = isOracleGraalvm(File(resolvedGraalvmHome))

                // Build args at execution time so that outputs from dependent tasks
                // (static analysis dir, metadata repo dirs file, …) exist on disk.
                val builtArgs =
                    buildList {
                        if (resolvedExtraClasspath != null) {
                            add("-cp")
                            add(resolvedExtraClasspath)
                        }
                        add("-jar")
                        add(resolvedUberJar)
                        add("-o")
                        add(File(outputDir, resolvedImageName).absolutePath)
                        add("-march=$resolvedMarch")

                        // Optimization level. Placed before user buildArgs so an explicit -O* in
                        // buildArgs overrides it (native-image honors the last -O* flag).
                        if (resolvedOptimizationFlag != null) {
                            add(resolvedOptimizationFlag)
                        }
                        if (resolvedQuickBuild) {
                            logger.lifecycle("Quick build mode (-Ob): fast dev compile, not for distribution")
                        }

                        // Embed all JDK charsets when the app needs legacy encodings.
                        if (resolvedAllCharsets) {
                            add("-H:+AddAllCharsets")
                        }

                        // Grant native access to code on the classpath. The Nucleus native
                        // modules call System.loadLibrary from the unnamed module; since JDK 24
                        // (JEP 472) that emits a "restricted method called" warning at startup and
                        // will be blocked outright in a future release. native-image bakes the flag
                        // in as a launcher default so the produced binary never prints the warning
                        // and stays forward-compatible. Placed before user buildArgs (last wins).
                        add("--enable-native-access=ALL-UNNAMED")
                        // graalvm-runtime's BuildTimeProperties reads this one at build time to set
                        // java.awt.headless at run time. The builder JVM always runs with
                        // java.awt.headless=true, so that property cannot carry the choice (#1025).
                        if (resolvedHeadless) {
                            add("-Djava.awt.headless=true")
                            add("-Dnucleus.graalvm.headless=true")
                        }
                        // noJavaDesktop (prototype): NoJavaDesktopHooks.isAbsent becomes a build-time
                        // constant, so native-image drops every AWT branch it guards.
                        if (resolvedNoJavaDesktop) {
                            add("-Dnucleus.noJavaDesktop=true")
                            add(
                                "--initialize-at-build-time=" +
                                    "dev.nucleusframework.internal.nojavadesktop.NoJavaDesktopHooks," +
                                    "dev.nucleusframework.core.runtime.NoJavaDesktopFlag",
                            )
                            // The services java.desktop provides: native-image registers the JDK's
                            // providers, and java.datatransfer's starts the AWT toolkit (XToolkit).
                            add("-H:ServiceLoaderFeatureExcludeServices=${NO_JAVA_DESKTOP_SERVICES.joinToString(",")}")
                        }

                        // Garbage collector + default runtime max heap. Serial GC otherwise defaults
                        // to 80% of RAM; bake a desktop-appropriate ceiling (JVM parity, ~25%)
                        // instead. Baked as a default — still overridable at runtime with -Xmx. An
                        // absolute size wins over the percentage, and the percentage option name
                        // depends on the collector. Placed before user buildArgs so an explicit
                        // override wins.
                        val gcResolution =
                            resolveNativeImageGc(
                                requested = resolvedGarbageCollector,
                                isOracleGraalvm = oracleGraalvm,
                                isLinux = currentOS == OS.Linux,
                                graalvmVersion = graalvmVersionOf(File(resolvedGraalvmHome)),
                                graalvmHome = resolvedGraalvmHome,
                            )
                        gcResolution.warning?.let { logger.warn(it) }
                        gcResolution.gc?.let { logger.lifecycle("Garbage collector: ${it.id}") }
                        addAll(
                            nativeImageGcArgs(
                                gc = gcResolution.gc,
                                maxHeapSize = resolvedMaxHeapSize,
                                maxHeapSizePercent = resolvedMaxHeapSizePercent,
                            ),
                        )

                        // Opt out of Oracle GraalVM's default ML-inferred PGO profile. Oracle-only:
                        // community toolchains reject -H:-MLProfileInference as unknown. Placed
                        // before user buildArgs so an explicit override there still wins.
                        val mlProfileResolution =
                            resolveMlProfileInferenceArgs(
                                mlProfileInference = resolvedMlProfileInference,
                                isOracleGraalvm = oracleGraalvm,
                                graalvmHome = resolvedGraalvmHome,
                            )
                        mlProfileResolution.warning?.let { logger.warn(it) }
                        addAll(mlProfileResolution.args)

                        // PGO: either instrument (collect a profile) or apply a recorded one.
                        when {
                            resolvedPgoMode == "instrument" -> {
                                check(oracleGraalvm) {
                                    "PGO instrumentation requires Oracle GraalVM " +
                                        "(--pgo-instrument is not available in GraalVM CE, Liberica NIK or " +
                                        "Mandrel). Current toolchain: $resolvedGraalvmHome. " +
                                        "With the auto-downloaded toolchain this is only expected on Intel " +
                                        "macs (Liberica NIK fallback); otherwise check GRAALVM_HOME, or set " +
                                        "graalvm { jvmVendor = JvmVendorSpec.ORACLE } when autoDownload is off."
                                }
                                add("--pgo-instrument")
                                logger.lifecycle(
                                    "PGO: building instrumented image — run it to record ${resolvedPgoProfile.name}",
                                )
                            }
                            resolvedQuickBuild -> {
                                // Applying a PGO profile on a -Ob (quick) build is contradictory —
                                // quick build disables the optimizations PGO drives — and only slows
                                // the dev loop. Skip it in quick mode.
                                logger.lifecycle("Quick build: skipping PGO profile (dev run)")
                            }
                            resolvedPgoMode != "off" && resolvedPgoEnabled && resolvedPgoProfile.exists() -> {
                                if (oracleGraalvm) {
                                    add("--pgo=${resolvedPgoProfile.absolutePath}")
                                    logger.lifecycle("PGO: applying recorded profile $resolvedPgoProfile")
                                } else {
                                    logger.warn(
                                        "PGO: recorded profile $resolvedPgoProfile ignored — --pgo requires " +
                                            "Oracle GraalVM (current toolchain: $resolvedGraalvmHome)",
                                    )
                                }
                            }
                        }

                        // Advanced symbol obfuscation (Oracle GraalVM only, experimental). Renames
                        // symbols embedded in the image; reflection/JNI names from the reachability
                        // metadata are preserved automatically, so it is safe with the JNI backends.
                        // Skipped in quick-build mode — its two-phase build (+20–50%) defeats the
                        // purpose of the fast dev loop, and obfuscation is a distributable concern.
                        if (resolvedQuickBuild && resolvedAdvancedObfuscation) {
                            logger.lifecycle("Quick build: skipping advanced obfuscation (dev run)")
                        }
                        if (resolvedAdvancedObfuscation && !resolvedQuickBuild) {
                            if (oracleGraalvm) {
                                // Future GraalVM releases require experimental options to be
                                // explicitly unlocked; do it now to future-proof and silence the warning.
                                add("-H:+UnlockExperimentalVMOptions")
                                add("-H:AdvancedObfuscation=")
                                // Oracle GraalVM embeds an SBOM by default — the full dependency list
                                // (names + versions) baked into the binary, which re-leaks exactly what
                                // obfuscation hides. Export it to a file instead so compliance tooling
                                // keeps the SBOM without embedding it. Overridable via buildArgs (last wins).
                                add("--enable-sbom=export")
                                logger.lifecycle(
                                    "Advanced obfuscation: enabled (symbols obfuscated; SBOM exported, not embedded)",
                                )
                            } else {
                                logger.warn(
                                    "Advanced obfuscation ignored — -H:AdvancedObfuscation requires Oracle " +
                                        "GraalVM (current toolchain: $resolvedGraalvmHome)",
                                )
                            }
                        }

                        // Exact reachability metadata (quick-build / runGraalvmNative only).
                        // Makes missing reflection registrations throw a named
                        // MissingReflectionRegistrationError instead of a buried ClassNotFoundException.
                        // Scoped to app packages so third-party optional-dependency probes still work.
                        val exactResolution =
                            resolveExactReachabilityMetadata(
                                packages = resolvedExactPackages,
                                packageWarning = resolvedExactPackageWarning,
                                quickBuild = resolvedQuickBuild,
                                javaHome = File(resolvedGraalvmHome),
                                reportingMode = resolvedMissingRegistrationMode,
                            )
                        exactResolution.warning?.let { logger.warn(it) }
                        exactResolution.lifecycleMessage?.let { logger.lifecycle(it) }
                        addAll(exactResolution.buildArgs)

                        // macOS: force the link-time deployment target. native-image does NOT
                        // propagate MACOSX_DEPLOYMENT_TARGET to its internal linker, so the link
                        // otherwise defaults to the build SDK (e.g. 26.0). The static linker uses
                        // that target to resolve `$ld$previous$` symbols — classes Apple moved
                        // between dylibs across OS versions. `_OBJC_CLASS_$_NSPort` moved
                        // Foundation→CoreFoundation at macOS 13.0, so a ≥13.0 link binds it to
                        // CoreFoundation. vtool later patches minos down to this value, producing a
                        // binary that claims minos 12.0 but whose symbols resolve for ≥13.0 — it
                        // crashes on macOS 12.x with:
                        //   dyld: Symbol not found: _OBJC_CLASS_$_NSPort  Expected in: CoreFoundation
                        // Pinning the link target to minimumSystemVersion keeps symbol bindings in
                        // sync with the advertised minimum. (Liquid Glass is unaffected: the sdk
                        // field is set separately by the vtool patch.)
                        if (resolvedMacOsMinVersion != null) {
                            add("-H:NativeLinkerOption=-mmacosx-version-min=$resolvedMacOsMinVersion")
                        }

                        // macOS: link C stubs
                        if (resolvedStubObjFile != null) {
                            add("-H:NativeLinkerOption=${resolvedStubObjFile.absolutePath}")
                        }

                        // Windows: link .res for icon + version info, configure subsystem
                        if (resolvedResFile != null) {
                            add("-H:NativeLinkerOption=${resolvedResFile.absolutePath}")
                            add("-H:NativeLinkerOption=/SUBSYSTEM:WINDOWS")
                            add("-H:NativeLinkerOption=/ENTRY:mainCRTStartup")
                        }

                        // Pass the native-image configuration directory so reflection/JNI/resource
                        // metadata is picked up even when it is not bundled inside the uber JAR.
                        if (resolvedConfigDir.exists()) {
                            add("-H:ConfigurationFileDirectories=$resolvedConfigDir")
                        }

                        // Include per-library metadata (L1), filtered by runtime classpath
                        add("-H:ConfigurationFileDirectories=$resolvedLibraryMetadataDir")

                        // Include platform-specific AWT/Java2D metadata
                        add("-H:ConfigurationFileDirectories=$resolvedPlatformMetadataDir")

                        // Include statically-analyzed metadata (reflection, JNI, resources
                        // detected from bytecode scanning of runtime classpath JARs)
                        if (resolvedStaticMetadataDir.exists()) {
                            add("-H:ConfigurationFileDirectories=$resolvedStaticMetadataDir")
                        }

                        // Include the project's own resources (globs generated from its resource roots)
                        if (resolvedProjectResourceMetadataDir != null && resolvedProjectResourceMetadataDir.exists()) {
                            add("-H:ConfigurationFileDirectories=$resolvedProjectResourceMetadataDir")
                        }

                        // Include metadata from Oracle Reachability Metadata Repository
                        if (resolvedMetadataRepoDirsFile.exists()) {
                            val dirs = resolvedMetadataRepoDirsFile.readText().trim()
                            if (dirs.isNotEmpty()) {
                                for (dir in dirs.lines()) {
                                    if (dir.isNotBlank()) {
                                        add("-H:ConfigurationFileDirectories=$dir")
                                    }
                                }
                            }
                        }

                        // noJavaDesktop (prototype): every metadata source (the libraries' own, L1, L2,
                        // L3, static analysis) read through a copy without the entries that name AWT.
                        if (resolvedNoJavaDesktop) {
                            val extraJars =
                                resolvedExtraClasspath.orEmpty().split(File.pathSeparator).filter { it.isNotBlank() }
                            val jars = listOf(File(resolvedUberJar)) + extraJars.map(::File)
                            val njdDir = File(outputDir.parentFile, "noJavaDesktopMetadata")
                            njdDir.deleteRecursively()
                            JavaDesktopTaint(jars).use { taint ->
                                replaceAll { arg -> taint.rewriteConfigDirectoryArg(arg, njdDir) }
                                addAll(taint.rewriteEmbeddedMetadata(jars, File(njdDir, "embedded")))
                            }
                        }

                        addAll(extraArgs)
                        addAll(resolvedBuildArgs)
                    }

                // On Windows, native-image.cmd is a batch script launched through cmd.exe,
                // which caps the whole command line at 8191 characters ("La ligne de commande
                // est trop longue"). The many absolute -H:ConfigurationFileDirectories= entries
                // plus --pgo=<path> and buildArgs blow past that. Route the arguments through a
                // native-image @argfile (JDK argument-file syntax) so only "@<file>" reaches the
                // command line. Other platforms pass the arguments directly.
                args =
                    if (currentOS == OS.Windows) {
                        val argFile = File(outputDir, "native-image-args.txt")
                        argFile.writeText(
                            builtArgs.joinToString(System.lineSeparator()) { arg ->
                                escapeNativeImageArgFileArgument(arg)
                            },
                        )
                        listOf("@${argFile.absolutePath}")
                    } else {
                        builtArgs
                    }
            }
        }

    val nativeImageCompile =
        registerNativeImageCompile(
            taskNameObject = "compile",
            taskDescription = "Compile the application into a GraalVM native image",
            uberJarFile = unpackNucleusNatives.flatMap { it.strippedJar },
            compileDir = nativeCompileDir,
        )

    // ── Platform-specific packaging ──

    val packageGraalvmNative: TaskProvider<out DefaultTask> =
        when (currentOS) {
            OS.MacOS ->
                configureMacOsGraalvmPackaging(
                    graalvm,
                    graalvmHome,
                    nativeImageCompile,
                    nativeCompileDir,
                    imageName,
                    unpackDefaultResources,
                    packageUberJar,
                    unpackNucleusNatives,
                )
            OS.Windows ->
                configureWindowsGraalvmPackaging(
                    graalvm,
                    graalvmHome,
                    nativeImageCompile,
                    nativeCompileDir,
                    imageName,
                    packageUberJar,
                    unpackNucleusNatives,
                )
            OS.Linux ->
                configureLinuxGraalvmPackaging(
                    graalvm,
                    graalvmHome,
                    nativeImageCompile,
                    nativeCompileDir,
                    imageName,
                    packageUberJar,
                    unpackNucleusNatives,
                )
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
                val dir =
                    graalvmOutputDir.map {
                        it.dir("${resolvedMacBundleNameProvider().get()}.app/Contents/MacOS")
                    }
                dir.map { it.file(imageName.get()) }
            }
            OS.Windows -> {
                val dir =
                    graalvmOutputDir.map {
                        it.dir(resolvedPackageNameProvider().get())
                    }
                dir.map { it.file(binaryName.get()) }
            }
            OS.Linux -> {
                val dir =
                    graalvmOutputDir.map {
                        it.dir(resolvedPackageNameProvider().get())
                    }
                dir.map { it.file(imageName.get()) }
            }
        }

    // Task surface aligned with the JVM distribution pipeline:
    //   createGraalvmNativeDistributable            ~ createDistributable
    //   runGraalvmNativeDistributable               ~ runDistributable
    //   packageGraalvmNativeDistributionForCurrentOS ~ packageDistributionForCurrentOS
    //   runGraalvmNative                            ~ run (fast dev loop, -Ob quick build)
    // `packageGraalvmNative` is the internal task that actually assembles the app folder
    // (binary + skiko/AWT dylibs + icons + strip/codesign); the public tasks below wrap it.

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
        // Runtime counterpart of --exact-reachability-metadata: default Warn surfaces every
        // missing registration in one run. Only passed when packages resolve (same condition
        // that enables the build-time flag on the quick-build path). Selectable via
        // -Pnucleus.graalvm.missingRegistration=warn|exit|throw.
        val exactRuntimeArgs =
            resolveExactReachabilityPackages(exactReachabilitySetting, mainClassName)
                .first
                .takeIf { it.isNotEmpty() }
                ?.let { listOf(missingRegistrationMode.runtimeFlag) }
                .orEmpty()
        args = exactRuntimeArgs + app.args
    }

    // ── Record a PGO profile (Oracle GraalVM only) ──
    // Builds and packages an instrumented image (the instrumented compile is enabled by the
    // startParameter detection above), runs it, and lets SubstrateVM dump the profile to
    // pgoProfileFile on exit. The next regular build picks the profile up automatically.
    //
    // PGO is an Oracle GraalVM feature, so under the default community toolchain the task is
    // not registered at all: it stays out of `gradlew tasks` and cannot be invoked, rather
    // than being offered and then failing on an unknown --pgo-instrument flag.

    if (graalvmDistribution.isOracle) {
        tasks.register<Exec>(
            taskNameAction = "run",
            taskNameObject = "withPgoInstrument",
        ) {
            description = "Build and run an instrumented native image to record a PGO profile"
            dependsOn(packageGraalvmNative)

            executable = packagedBinaryFile.get().asFile.absolutePath
            // -XX:ProfilesDumpFile is a SubstrateVM runtime option: it is consumed at isolate
            // startup and never reaches the application's main(args).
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

/**
 * The sandboxed (Mac App Store) GraalVM app, alongside the regular one, as the JVM pipeline
 * builds `createSandboxedDistributable` alongside `createDistributable`:
 * - the image's JARs get the sandboxed pipeline's treatment ([AbstractStripNativeLibsFromJarsTask]):
 *   native libraries replaced by markers, extract-and-load call sites routed to the
 *   `NucleusSandboxLoader` shim, compiled in with the image;
 * - the libraries themselves are extracted at build time ([AbstractExtractNativeLibsTask]), to ship
 *   signed in `Contents/Frameworks`;
 * - the image is compiled again from those JARs without Substrate's signal handling
 *   (`-R:-EnableSignalHandling`): it creates a named POSIX semaphore (`/cSunMiscSignal-<pid>`) the
 *   App Sandbox only allows under an App Group prefix, so the image died at start-up.
 *   `GraalVmInitializer` gives SIGINT / SIGTERM / SIGHUP their shutdown hooks back through
 *   libdispatch (`TerminationSignals`);
 * - [AbstractAssembleSandboxedGraalvmMacAppTask] derives the bundle from the regular one.
 *
 * The regular image, bundle and packages are left untouched.
 */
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
            // The escape hatch matches dependency JAR names, and the image has one uber JAR: a
            // substring would either match nothing or keep every library verbatim (all of them then
            // extracted at run time, which the sandbox refuses). It does not apply here.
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
    // The rewritten JAR's name is content-mangled and only known once the strip ran: copy it, and
    // the shim, under fixed names the compile task can declare up front.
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
// macOS packaging
// ═══════════════════════════════════════════════════════════════════

@Suppress("LongMethod", "LongParameterList")
private fun JvmApplicationContext.configureMacOsGraalvmPackaging(
    graalvm: GraalvmSettings,
    graalvmHome: org.gradle.api.provider.Provider<String>,
    nativeImageCompile: TaskProvider<Exec>,
    nativeCompileDir: org.gradle.api.provider.Provider<org.gradle.api.file.Directory>,
    imageName: org.gradle.api.provider.Provider<String>,
    unpackDefaultResources: TaskProvider<AbstractUnpackDefaultApplicationResourcesTask>,
    packageUberJar: TaskProvider<Jar>,
    unpackNucleusNatives: TaskProvider<AbstractUnpackNucleusNativesTask>,
): TaskProvider<DefaultTask> {
    val appBundleName = resolvedMacBundleNameProvider().map { "$it.app" }
    val appBundleDir =
        graalvmOutputDir.map { outDir ->
            outDir.dir("${appBundleName.get()}/Contents")
        }

    val cleanAppBundle =
        tasks.register<Delete>(
            taskNameAction = "clean",
            taskNameObject = "graalvmAppBundle",
        ) {
            description = "Remove stale .app bundle before rebuilding"
            mustRunAfter(nativeImageCompile)
            delete(graalvmOutputDir)
        }

    val copyBinary =
        tasks.register<Copy>(
            taskNameAction = "copy",
            taskNameObject = "graalvmBinaryToApp",
        ) {
            description = "Copy native binary into .app bundle"
            dependsOn(nativeImageCompile, cleanAppBundle)
            // strip modifies files in-place after copy, leaving temp files that
            // break Gradle's incremental destination scanning on the next run.
            doNotTrackState("Output directory is modified by downstream strip/codesign tasks")
            from(nativeCompileDir.map { it.file(imageName.get()) })
            into(appBundleDir.map { it.dir("MacOS") })
        }

    val copyAwtDylibs =
        tasks.register<Copy>(
            taskNameAction = "copy",
            taskNameObject = "graalvmAwtDylibs",
        ) {
            description = "Copy AWT dylibs into .app bundle"
            // noJavaDesktop (prototype): nothing loads libawt (nor the libjvm / libjava shims it needs).
            enabled = !app.optNoJavaDesktop
            dependsOn(nativeImageCompile, cleanAppBundle)
            doNotTrackState("Output directory is modified by downstream strip/codesign tasks")
            preferNativeImageJdkShims(nativeCompileDir, "libjava.dylib", "libjvm.dylib")
            from(graalvmHome.map { "$it/lib" }) {
                include(
                    "libawt.dylib",
                    "libawt_lwawt.dylib",
                    "libfontmanager.dylib",
                    "libfreetype.dylib",
                    "libjava.dylib",
                    "libjavajpeg.dylib",
                    "libjawt.dylib",
                    "libjsound.dylib",
                    "liblcms.dylib",
                    "libmlib_image.dylib",
                    "libosxapp.dylib",
                )
            }
            from(graalvmHome.map { "$it/lib/server" }) {
                include("libjvm.dylib")
            }
            into(appBundleDir.map { it.dir("MacOS") })
        }


    // fontconfig: SunFontManager/FontConfiguration needs it at startup, otherwise
    // FontConfiguration.getVersion() throws "Fontconfig head is null" the first time AWT font code
    // runs (e.g. Font.createFont / BufferedImage.createGraphics).
    //
    // It must NOT live under Contents/MacOS/ (subdirectories included): Gatekeeper treats every
    // file there as nested code, so a non-Mach-O file makes `spctl -a -t exec` reject the bundle
    // even when it is Developer ID signed, notarized and stapled. Contents/Resources/ is the
    // sanctioned place for data files; at runtime GraalVmInitializer points the JDK at it via the
    // `sun.awt.fontconfig` system property, since FontConfiguration otherwise only scans
    // <java.home>/lib. That property is always parsed as text properties, so ship the JDK's
    // fontconfig.properties.src (renamed) instead of the binary fontconfig.bfc, which would load
    // as an empty config. Windows/Linux keep the lib/ layout (no Gatekeeper, see copyFontConfig).
    val copyGraalvmFontConfig =
        tasks.register<Copy>(
            taskNameAction = "copy",
            taskNameObject = "graalvmFontConfig",
        ) {
            description = "Copy fontconfig.properties into .app bundle Resources for AWT font init"
            dependsOn(nativeImageCompile, cleanAppBundle)
            doNotTrackState("Output directory is modified by downstream strip/codesign tasks")
            from(graalvmHome.map { "$it/lib" }) {
                include("fontconfig.properties.src")
                rename { "fontconfig.properties" }
            }
            into(appBundleDir.map { it.dir("Resources") })
        }

    val skikoLibName = skikoLibraryFileName(currentOS, currentArch)
    val copySkikoLib =
        tasks.register<Copy>(
            taskNameAction = "copy",
            taskNameObject = "graalvmSkikoLib",
        ) {
            description = "Extract $skikoLibName from uber JAR into lib/ subdir so Skiko can load it"
            dependsOn(packageUberJar, cleanAppBundle)
            doNotTrackState("Output directory is modified by downstream strip/codesign tasks")
            from(project.zipTree(packageUberJar.flatMap { it.archiveFile })) {
                include(skikoLibName)
            }
            into(appBundleDir.map { it.dir("MacOS/lib") })
        }

    // Stripped, patched and signed with the other dylibs of MacOS/, which is java.library.path.
    val copyNucleusNatives =
        copyGraalvmNucleusNatives(
            unpackNucleusNatives,
            into = appBundleDir.map { it.dir("MacOS") },
            extraDepends = listOf(cleanAppBundle),
            doNotTrack = true,
        )

    val stripDylibs =
        tasks.register<DefaultTask>(
            taskNameAction = "strip",
            taskNameObject = "graalvmDylibs",
        ) {
            description = "Strip debug symbols from dylibs"
            // MacOS/lib holds Skiko, which ships with its local symbol table (~2.4 MB on arm64).
            dependsOn(copyAwtDylibs, copyNucleusNatives, copySkikoLib)

            doLast {
                stripMacOsDylibs(appBundleDir.get().dir("MacOS").asFile, logger)
                stripMacOsDylibs(appBundleDir.get().dir("MacOS/lib").asFile, logger)
            }
        }

    // Patch LC_BUILD_VERSION on all Mach-O binaries and dylibs so that:
    // - minos matches minimumSystemVersion (e.g. 12.0) for backward compatibility
    // - sdk matches macOsSdkVersion (e.g. 26.0) to enable Liquid Glass
    val patchMinVersion = graalvm.macOS.minimumSystemVersion
    val patchSdkVersion = graalvm.macOS.macOsSdkVersion
    val patchBuildVersion =
        tasks.register<DefaultTask>(
            taskNameAction = "patch",
            taskNameObject = "graalvmBuildVersion",
        ) {
            description = "Patch LC_BUILD_VERSION on native binary and dylibs via vtool"
            dependsOn(copyBinary, stripDylibs, copySkikoLib)

            inputs.property("minVersion", patchMinVersion)
            inputs.property("sdkVersion", patchSdkVersion)

            doLast {
                patchMacOsBuildVersions(
                    dirs = listOf(appBundleDir.get().dir("MacOS").asFile, appBundleDir.get().dir("MacOS/lib").asFile),
                    minVersion = patchMinVersion.get(),
                    sdkVersion = patchSdkVersion.get(),
                    logger = logger,
                )
            }
        }

    val codesignDylibs =
        tasks.register<Exec>(
            taskNameAction = "codesign",
            taskNameObject = "graalvmDylibs",
        ) {
            description = "Re-sign dylibs after stripping (ad-hoc)"
            dependsOn(patchBuildVersion)
            val macosDir = appBundleDir.map { it.dir("MacOS") }
            val macosPath = macosDir.get().asFile.absolutePath
            commandLine(
                "bash",
                "-c",
                "shopt -s nullglob; codesign --force --sign - '$macosPath'/*.dylib '$macosPath'/lib/*.dylib",
            )
        }

    val fixRpath =
        tasks.register<Exec>(
            taskNameAction = "fix",
            taskNameObject = "graalvmRpath",
        ) {
            description = "Add @executable_path rpath to native image"
            dependsOn(patchBuildVersion)
            val binary = appBundleDir.map { it.file("MacOS/${imageName.get()}") }
            commandLine("install_name_tool", "-add_rpath", "@executable_path/.", binary.get().asFile.absolutePath)
            isIgnoreExitValue = true
        }

    // Strip local symbols from the main Mach-O binary (-x keeps external/global symbols needed by
    // the flat-namespace AWT dylibs and the cursor stub). native-image emits no separate debug
    // info without -g, so the local symbol table is dead weight. Must run after the vtool/rpath
    // edits and before the ad-hoc codesign, which re-signs the whole bundle afterwards.
    val stripBinary =
        tasks.register<Exec>(
            taskNameAction = "strip",
            taskNameObject = "graalvmBinary",
        ) {
            description = "Strip local symbols from the native image binary"
            dependsOn(patchBuildVersion, fixRpath)
            val binary = appBundleDir.map { it.file("MacOS/${imageName.get()}") }
            commandLine("strip", "-x", binary.get().asFile.absolutePath)
        }

    // Generate Info.plist — all DSL values are captured at configuration time
    // to avoid serializing Project/SourceSet references into the configuration cache.
    val plistBundleName: String = app.nativeDistributions.appName ?: app.nativeDistributions.packageName ?: project.name
    val plistBundleID: String? = app.nativeDistributions.macOS.bundleID
    val plistVersion: String = packageVersionFor(TargetFormat.RawAppImage).get()

    // Both bundle versions must be dot-separated integers, so a SemVer pre-release or build
    // suffix is dropped, as on the jpackage path. The full version still reaches NucleusApp.version
    // through nucleus-app.properties.
    val plistShortVersion: String = plistVersion.withoutSemVerSuffix()
    val plistBuildVersion: String = app.nativeDistributions.macOS.packageBuildVersion ?: plistShortVersion
    val plistMinSystemVersion = graalvm.macOS.minimumSystemVersion
    val plistCopyright: String? = app.nativeDistributions.copyright
    val plistIconFileName: String =
        if (app.nativeDistributions.macOS.iconFile.isPresent) {
            app.nativeDistributions.macOS.iconFile
                .get()
                .asFile.name
        } else {
            "default-icon-mac.icns"
        }

    // Capture file associations at configuration time for the Info.plist
    val plistFileAssociations: Set<FileAssociation> =
        app.nativeDistributions.macOS.fileAssociations
            .toSet()

    // Capture URL protocol handlers (deep linking) at configuration time for the Info.plist
    val plistUrlProtocols: List<UrlProtocol> =
        app.nativeDistributions.protocols.toList()

    // Extra raw plist keys and their localized values (#833), captured at configuration time
    val plistExtraKeysRawXml: String? = app.nativeDistributions.macOS.infoPlistSettings.extraKeysRawXml
    val plistLocalizationsDir: File? = app.nativeDistributions.macOS.infoPlistSettings.localizationsDir
    val plistLocalizedStrings: Map<String, String> =
        renderInfoPlistLocalizations(app.nativeDistributions.macOS.infoPlistSettings.localizedStrings)

    // Build a mapping from icon File -> unique name inside Resources/ (avoids collisions)
    val fileAssociationIconMapping: Map<File, File> =
        fileAssociationIconNames(plistFileAssociations, plistIconFileName)

    val generateInfoPlist =
        tasks.register<DefaultTask>(
            taskNameAction = "generate",
            taskNameObject = "graalvmInfoPlist",
        ) {
            description = "Generate Info.plist for GraalVM .app bundle"
            val plistFile = appTmpDir.map { it.file("graalvm/Info.plist") }
            outputs.file(plistFile)

            // Wire inputs for up-to-date checks
            inputs.property("bundleName", plistBundleName)
            inputs.property("bundleID", plistBundleID.orEmpty())
            inputs.property("shortVersion", plistShortVersion)
            inputs.property("buildVersion", plistBuildVersion)
            inputs.property("imageName", imageName)
            inputs.property("minSystemVersion", plistMinSystemVersion)
            inputs.property("copyright", plistCopyright.orEmpty())
            inputs.property("iconFileName", plistIconFileName)
            inputs.property("fileAssociations", plistFileAssociations.toString())
            inputs.property("urlProtocols", plistUrlProtocols.toString())
            inputs.property("extraKeysRawXml", plistExtraKeysRawXml.orEmpty())

            doLast {
                val plist = InfoPlistBuilder(plistExtraKeysRawXml)
                plist[PlistKeys.CFBundleName] = plistBundleName
                plist[PlistKeys.CFBundleDisplayName] = plistBundleName
                plist[PlistKeys.CFBundleIdentifier] = plistBundleID
                plist[PlistKeys.CFBundleVersion] = plistBuildVersion
                plist[PlistKeys.CFBundleShortVersionString] = plistShortVersion
                plist[PlistKeys.CFBundleExecutable] = imageName.get()
                plist[PlistKeys.CFBundlePackageType] = "APPL"
                plist[PlistKeys.CFBundleInfoDictionaryVersion] = "6.0"
                plist[PlistKeys.NSHighResolutionCapable] = true
                plist[PlistKeys.NSSupportsAutomaticGraphicsSwitching] = true
                plist[PlistKeys.LSMinimumSystemVersion] = plistMinSystemVersion.get()
                plist[PlistKeys.CFBundleDevelopmentRegion] = "English"
                plist[PlistKeys.CFBundleAllowMixedLocalizations] = "true"

                if (plistCopyright != null) {
                    plist[PlistKeys.NSHumanReadableCopyright] = plistCopyright
                }

                plist[PlistKeys.CFBundleIconFile] = plistIconFileName

                if (plistFileAssociations.isNotEmpty()) {
                    plist[PlistKeys.CFBundleDocumentTypes] =
                        plistDocumentTypes(plistFileAssociations, fileAssociationIconMapping, plistIconFileName)
                }

                if (plistUrlProtocols.isNotEmpty()) {
                    plist[PlistKeys.CFBundleURLTypes] = plistUrlTypes(plistUrlProtocols)
                }

                plistFile
                    .get()
                    .asFile.parentFile
                    .mkdirs()
                plist.writeToFile(plistFile.get().asFile)
            }
        }

    val copyInfoPlist =
        tasks.register<Copy>(
            taskNameAction = "copy",
            taskNameObject = "graalvmInfoPlist",
        ) {
            description = "Copy Info.plist into .app bundle"
            dependsOn(generateInfoPlist, cleanAppBundle)
            doNotTrackState("Output directory is modified by downstream strip/codesign tasks")
            from(appTmpDir.map { it.file("graalvm/Info.plist") })
            into(appBundleDir)

            // Localized Info.plist values live next to it, in Resources/<lang>.lproj/InfoPlist.strings
            plistLocalizationsDir?.let { inputs.dir(it).withPathSensitivity(PathSensitivity.RELATIVE) }
            inputs.property("localizedStrings", plistLocalizedStrings)
            doLast {
                installInfoPlistLocalizations(
                    resourcesDir = appBundleDir.get().dir("Resources").asFile,
                    localizationsDir = plistLocalizationsDir,
                    renderedStrings = plistLocalizedStrings,
                )
            }
        }

    // Copy icon into Resources/ — use custom icon if set, otherwise default
    val copyIcon =
        tasks.register<Copy>(
            taskNameAction = "copy",
            taskNameObject = "graalvmMacIcon",
        ) {
            description = "Copy app icon into .app bundle Resources"
            dependsOn(cleanAppBundle, unpackDefaultResources)
            doNotTrackState("Output directory is modified by downstream strip/codesign tasks")
            val iconFile =
                app.nativeDistributions.macOS.iconFile.orElse(
                    unpackDefaultResources.flatMap { it.resources.macIcon },
                )
            from(iconFile)
            into(appBundleDir.map { it.dir("Resources") })

            // Create Base.lproj so macOS uses the system language for auto-added menu items
            doLast {
                appBundleDir.get().dir("Resources/Base.lproj").asFile.mkdirs()
            }
        }

    // Copy file association icons into Resources/ with unique names
    val copyFileAssociationIcons =
        if (fileAssociationIconMapping.isNotEmpty()) {
            registerCopyGraalvmFileAssociationIcons(fileAssociationIconMapping, appBundleDir, cleanAppBundle)
        } else {
            null
        }

    // Launch agent plists: part of the signed content, so written before codesignBundle
    val launchAgents = app.nativeDistributions.macOS.launchAgents.agents
    val generateLaunchAgents =
        if (launchAgents.isNotEmpty()) {
            tasks.register<AbstractGenerateMacLaunchAgentsTask>(
                taskNameAction = "generate",
                taskNameObject = "graalvmLaunchAgents",
            ) {
                description = "Write the launch agent plists into the .app bundle"
                dependsOn(cleanAppBundle)
                doNotTrackState("Output directory is inside the bundle, deleted before every build")
                agents.set(launchAgents)
                executableName.set(imageName)
                destinationDir.set(appBundleDir.map { it.dir("Library/LaunchAgents") })
            }
        } else {
            null
        }

    val copyAppResources =
        copyGraalvmAppResources(
            into = appBundleDir.map { it.dir("MacOS") },
            extraDepends = listOf(cleanAppBundle),
            doNotTrack = true,
        )

    val codesignBundle =
        tasks.register<Exec>(
            taskNameAction = "codesign",
            taskNameObject = "graalvmBundle",
        ) {
            description = "Ad-hoc sign the entire .app bundle"
            dependsOn(
                codesignDylibs,
                copyBinary,
                copyAppResources,
                fixRpath,
                stripBinary,
                copyInfoPlist,
                copyGraalvmFontConfig,
                copySkikoLib,
                copyIcon,
            )
            copyFileAssociationIcons?.let { dependsOn(it) }
            generateLaunchAgents?.let { dependsOn(it) }
            val bundleDir = graalvmOutputDir.map { it.dir(appBundleName.get()) }
            commandLine("codesign", "--force", "--deep", "--sign", "-", bundleDir.get().asFile.absolutePath)
        }

    // Embed and (ad-hoc) sign app extensions into Contents/PlugIns after the bundle is sealed,
    // then re-seal the outer bundle without --deep so each extension keeps its own entitlements.
    val macAppExtensions = macAppExtensionsWithWidgets()
    val embedAppExtensions =
        if (macAppExtensions.isNotEmpty()) {
            registerEmbedGraalvmAppExtensions(macAppExtensions, appBundleName, codesignBundle).also { embed ->
                macWidgetsExtension()?.let { widgets -> embed.configure { it.dependsOn(widgets.task) } }
            }
        } else {
            null
        }

    return tasks.register<DefaultTask>(
        taskNameAction = "package",
        taskNameObject = "graalvmNative",
    ) {
        description = "Build native image and package as macOS .app bundle"
        dependsOn(
            copyBinary,
            copyAppResources,
            copyAwtDylibs,
            copyGraalvmFontConfig,
            copySkikoLib,
            stripDylibs,
            stripBinary,
            patchBuildVersion,
            codesignDylibs,
            codesignBundle,
            fixRpath,
            copyInfoPlist,
            copyIcon,
        )
        copyFileAssociationIcons?.let { dependsOn(it) }
        embedAppExtensions?.let { dependsOn(it) }
    }
}

/** Strips debug symbols from every dylib of [macosDir], keeping the original of any that fails. */
private fun stripMacOsDylibs(
    macosDir: File,
    logger: Logger,
) {
    val dylibs =
        macosDir
            .listFiles { file -> file.isFile && file.extension == "dylib" }
            ?.sortedBy { it.name }
            .orEmpty()

    val successCount = dylibs.count { dylib -> stripMachOFileSafely(dylib, logger) }
    val failureCount = dylibs.size - successCount

    logger.lifecycle(
        "stripDylibs summary: total=${dylibs.size}, stripped=$successCount, keptOriginal=$failureCount",
    )
}

/** Patches LC_BUILD_VERSION on every Mach-O file (executables and dylibs) directly under [dirs]. */
private fun patchMacOsBuildVersions(
    dirs: List<File>,
    minVersion: String,
    sdkVersion: String,
    logger: Logger,
) {
    val files =
        dirs
            .asSequence()
            .filter { it.isDirectory }
            .flatMap { dir -> dir.listFiles()?.asSequence().orEmpty() }
            .filter { file -> file.isFile && (file.extension == "dylib" || file.canExecute()) }
            .toList()

    val successCount = files.count { file -> patchMachOBuildVersion(file, minVersion, sdkVersion, logger) }
    val failureCount = files.size - successCount

    logger.lifecycle(
        "patchBuildVersion summary: total=${files.size}, patched=$successCount, keptOriginal=$failureCount",
    )
}

/**
 * Maps each existing file association icon to a unique file name inside `Resources/`, so icons
 * sharing a name (or the app icon's [appIconFileName]) do not overwrite each other.
 */
private fun fileAssociationIconNames(
    associations: Set<FileAssociation>,
    appIconFileName: String,
): Map<File, File> {
    val icons = associations.mapNotNull { it.iconFile }.distinct()
    if (icons.isEmpty()) return emptyMap()
    val usedNames = mutableSetOf(appIconFileName)
    val mapping = mutableMapOf<File, File>()
    for (icon in icons.filter { it.exists() }) {
        val name =
            if (usedNames.add(icon.name)) {
                icon.name
            } else {
                uniqueIconName(icon, usedNames)
            }
        mapping[icon] = File(name)
    }
    return mapping
}

/** First `name (n).ext` not in [usedNames], which it is added to. */
private fun uniqueIconName(
    icon: File,
    usedNames: MutableSet<String>,
): String =
    generateSequence(1UL) { it + 1UL }
        .map { n -> "${icon.nameWithoutExtension} ($n).${icon.extension}" }
        .first { candidate -> usedNames.add(candidate) }

/** `CFBundleURLTypes` entries: one per URL protocol (deep link) handler. */
private fun plistUrlTypes(protocols: List<UrlProtocol>): List<InfoPlistMapValue> =
    protocols.map { protocol ->
        InfoPlistMapValue(
            PlistKeys.CFBundleURLName to InfoPlistStringValue(protocol.name),
            PlistKeys.CFBundleURLSchemes to
                InfoPlistListValue(protocol.schemes.map { InfoPlistStringValue(it) }),
        )
    }

/** Copies the file association icons into the bundle's `Resources/` under their mapped names. */
private fun JvmApplicationContext.registerCopyGraalvmFileAssociationIcons(
    iconMapping: Map<File, File>,
    appBundleDir: Provider<Directory>,
    cleanAppBundle: TaskProvider<Delete>,
): TaskProvider<DefaultTask> =
    tasks.register<DefaultTask>(
        taskNameAction = "copy",
        taskNameObject = "graalvmFileAssociationIcons",
    ) {
        description = "Copy file association icons into .app bundle Resources"
        dependsOn(cleanAppBundle)
        for (iconFile in iconMapping.keys) {
            inputs.file(iconFile)
        }
        outputs.dir(appBundleDir.map { it.dir("Resources") })

        doLast {
            val resourcesDir = appBundleDir.get().dir("Resources").asFile
            resourcesDir.mkdirs()
            for ((sourceIcon, targetName) in iconMapping) {
                if (sourceIcon.exists()) {
                    sourceIcon.copyTo(File(resourcesDir, targetName.name), overwrite = true)
                }
            }
        }
    }

/** Embeds and signs the app extensions once the outer bundle is signed. */
private fun JvmApplicationContext.registerEmbedGraalvmAppExtensions(
    macAppExtensions: List<MacAppExtension>,
    appBundleName: Provider<String>,
    codesignBundle: TaskProvider<Exec>,
): TaskProvider<Exec> =
    tasks.register<Exec>(
        taskNameAction = "embed",
        taskNameObject = "graalvmAppExtensions",
    ) {
        description = "Embed and sign macOS app extensions (.appex) into the .app bundle"
        dependsOn(codesignBundle)
        for (extension in macAppExtensions) {
            extension.appex?.let { inputs.dir(it) }
            extension.entitlements?.let { inputs.file(it) }
            extension.provisioningProfile?.let { inputs.file(it) }
        }
        // The bundle codesignBundle sealed, under compose/binaries like the JVM app.
        val bundleDir = graalvmOutputDir.map { it.dir(appBundleName.get()) }.get().asFile
        commandLine("bash", "-c", buildGraalvmAppExtensionEmbedScript(bundleDir, macAppExtensions))
    }

/**
 * Builds the bash script that embeds each `.appex` into the GraalVM `.app` bundle's
 * `Contents/PlugIns/`, signs it (ad-hoc) with its own entitlements inside-out, and re-seals
 * the outer bundle without `--deep`. GraalVM native images are always ad-hoc signed here.
 *
 * No signature carries the hardened runtime (`--options runtime`), like the one of
 * `codesignGraalvmBundle`: an ad-hoc main executable with it gets library validation, which has
 * no team ID to match and so refuses every bundled ad-hoc dylib (`libnucleus_tao`, `libjvm`, …).
 * Distributions signed with a Developer ID are re-signed with the hardened runtime and
 * entitlements by the packaging task, extensions included.
 */
private fun buildGraalvmAppExtensionEmbedScript(
    bundleDir: File,
    extensions: List<MacAppExtension>,
): String {
    fun quote(file: File): String = "'" + file.absolutePath.replace("'", "'\\''") + "'"

    val plugInsDir = File(bundleDir, "Contents/PlugIns")
    return buildString {
        appendLine("set -euo pipefail")
        appendLine("mkdir -p ${quote(plugInsDir)}")
        for (extension in extensions) {
            val source =
                extension.appex
                    ?: error("appExtension '${extension.name}': no .appex file configured (call appex(...))")
            val dest = File(plugInsDir, source.name)
            val frameworks = File(dest, "Contents/Frameworks")
            val entitlementsArg = extension.entitlements?.let { " --entitlements ${quote(it)}" }.orEmpty()

            appendLine("rm -rf ${quote(dest)}")
            appendLine("cp -R ${quote(source)} ${quote(plugInsDir)}/")
            extension.provisioningProfile?.let { profile ->
                appendLine("cp ${quote(profile)} ${quote(File(dest, "Contents/embedded.provisionprofile"))}")
            }
            // Sign nested frameworks first (inside-out), then the extension bundle.
            appendLine(
                "if [ -d ${quote(frameworks)} ]; then find ${quote(frameworks)} -type f " +
                    "-exec codesign --force$entitlementsArg --sign - {} +; fi",
            )
            appendLine("codesign --force$entitlementsArg --sign - ${quote(dest)}")
        }
        // Re-seal the outer bundle (no --deep) so the nested extension signatures are preserved.
        appendLine("codesign --force --sign - ${quote(bundleDir)}")
        appendLine("codesign --verify --deep --strict --verbose=2 ${quote(bundleDir)}")
    }
}

// ═══════════════════════════════════════════════════════════════════
// Windows packaging
// ═══════════════════════════════════════════════════════════════════

@Suppress("LongParameterList")
private fun JvmApplicationContext.configureWindowsGraalvmPackaging(
    graalvm: GraalvmSettings,
    graalvmHome: org.gradle.api.provider.Provider<String>,
    nativeImageCompile: TaskProvider<Exec>,
    nativeCompileDir: org.gradle.api.provider.Provider<org.gradle.api.file.Directory>,
    imageName: org.gradle.api.provider.Provider<String>,
    packageUberJar: TaskProvider<Jar>,
    unpackNucleusNatives: TaskProvider<AbstractUnpackNucleusNativesTask>,
): TaskProvider<DefaultTask> {
    val outputDir = graalvmOutputDir.map { it.dir(resolvedPackageNameProvider().get()) }

    val copyBinary =
        tasks.register<Copy>(
            taskNameAction = "copy",
            taskNameObject = "graalvmBinaryToOutput",
        ) {
            description = "Copy native binary into output directory"
            dependsOn(nativeImageCompile)
            from(nativeCompileDir.map { it.file("${imageName.get()}.exe") })
            into(outputDir)
        }

    val copyAwtDlls = registerCopyGraalvmAwtDlls(graalvmHome, nativeImageCompile, nativeCompileDir, outputDir)

    val copyJvmDll =
        tasks.register<Copy>(
            taskNameAction = "copy",
            taskNameObject = "graalvmJvmDll",
        ) {
            description = "Copy jvm.dll into output directory"
            dependsOn(nativeImageCompile)
            preferNativeImageJdkShims(nativeCompileDir, "jvm.dll")
            from(graalvmHome.map { "$it/bin/server" }) {
                include("jvm.dll")
            }
            into(outputDir)
        }

    // On Windows, Skiko looks for skiko-windows-*.dll in java.home/bin/ (GraalVmInitializer
    // sets java.home = execDir). Also include icudtl.dat which Skiko uses for ICU text data.
    val skikoLibName = skikoLibraryFileName(currentOS, currentArch)
    val copySkikoLib =
        tasks.register<Copy>(
            taskNameAction = "copy",
            taskNameObject = "graalvmSkikoLib",
        ) {
            description = "Extract $skikoLibName and icudtl.dat from uber JAR into bin/ subdir so Skiko can load them"
            dependsOn(packageUberJar)
            from(project.zipTree(packageUberJar.flatMap { it.archiveFile })) {
                include(skikoLibName, "icudtl.dat")
            }
            into(outputDir.map { it.dir("bin") })
        }

    // fontconfig.bfc: SunFontManager/FontConfiguration reads it from <java.home>/lib at startup;
    // java.home is the executable dir under native image, so without it FontConfiguration.getVersion()
    // throws "Fontconfig head is null" the first time AWT font code runs (e.g. Font.createFont).
    // macOS does the same in copyGraalvmFontConfig.
    val copyFontConfig =
        tasks.register<Copy>(
            taskNameAction = "copy",
            taskNameObject = "graalvmFontConfig",
        ) {
            description = "Copy fontconfig.bfc to lib/ subdir for AWT font init"
            dependsOn(nativeImageCompile)
            from(graalvmHome.map { "$it/lib" }) {
                include("fontconfig.bfc")
            }
            into(outputDir.map { it.dir("lib") })
        }

    // Bundle the MSVC C/C++ runtime DLLs next to the executable so the app runs on machines
    // without the Visual C++ Redistributable (otherwise: "VCRUNTIME140.dll not found").
    val copyCRuntime =
        if (graalvm.windows.bundleCRuntime.get()) {
            registerCopyGraalvmCRuntime(graalvm, graalvmHome, nativeImageCompile, outputDir)
        } else {
            null
        }

    val copyAppResources = copyGraalvmAppResources(into = outputDir)
    val copyNucleusNatives = copyGraalvmNucleusNatives(unpackNucleusNatives, into = outputDir)

    return tasks.register<DefaultTask>(
        taskNameAction = "package",
        taskNameObject = "graalvmNative",
    ) {
        description = "Build native image and package with DLLs"
        dependsOn(copyBinary, copyAppResources, copyNucleusNatives)
        val headless = graalvm.headless.get()
        if (app.optNoJavaDesktop) {
            // noJavaDesktop (prototype): nothing loads AWT (nor the jvm / java shims it needs). The
            // output directory is shared and never cleaned: drop what a build without it left there.
            val dir = outputDir.get().asFile
            doLast { (WINDOWS_AWT_COMPANION_LIBS + "lib/fontconfig.bfc").forEach { file -> File(dir, file).delete() } }
        } else if (!headless) {
            dependsOn(copyAwtDlls, copyJvmDll, copyFontConfig)
        }
        if (shipsSkikoBesideExecutable(currentOS, headless)) dependsOn(copySkikoLib)
        copyCRuntime?.let { dependsOn(it) }
    }
}

/**
 * Ships native-image's own `libjava` / `libjvm` shims instead of the JDK libraries of the same
 * name.
 *
 * The JDK's AWT libraries (`libawt`, `libfontmanager`, …) link against `libjava` and `libjvm`.
 * native-image writes a shim of each next to the executable (tens of KB, exporting exactly the
 * JNU / JNI / `JVM_IsStaticallyLinked` entry points those libraries import and forwarding them to
 * the image's static copies). The JDK's full `libjava` instead imports ~150 `JVM_*` symbols from
 * `libjvm`, which forced shipping the whole HotSpot `libjvm` (15–20 MB) that a native image never
 * runs. Routing AWT through the shims also leaves a single libjava (and a single platform
 * encoding) in the process.
 *
 * Must be the first `from` of the copy: with [DuplicatesStrategy.EXCLUDE] the first file of a
 * name wins, so a toolchain whose native-image writes no shim falls back to the JDK library the
 * later `from` provides, exactly as before.
 */
private fun Copy.preferNativeImageJdkShims(
    nativeCompileDir: Provider<Directory>,
    vararg shimFileNames: String,
) {
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    from(nativeCompileDir) {
        include(*shimFileNames)
    }
}

/** Copies the JDK DLLs AWT needs at run time next to the Windows executable. */
private fun JvmApplicationContext.registerCopyGraalvmAwtDlls(
    graalvmHome: Provider<String>,
    nativeImageCompile: TaskProvider<Exec>,
    nativeCompileDir: Provider<Directory>,
    outputDir: Provider<Directory>,
): TaskProvider<Copy> =
    tasks.register<Copy>(
        taskNameAction = "copy",
        taskNameObject = "graalvmAwtDlls",
    ) {
        description = "Copy AWT DLLs into output directory"
        dependsOn(nativeImageCompile)
        preferNativeImageJdkShims(nativeCompileDir, "java.dll")
        from(graalvmHome.map { "$it/bin" }) {
            include(WINDOWS_AWT_COMPANION_LIBS.filter { lib -> lib != "jvm.dll" })
        }
        into(outputDir)
    }

/**
 * Copies the MSVC C/C++ runtime DLLs next to the executable, warning about any the source
 * directories lack. Without an explicit `sourceDir`, they come from the MSVC redistributable
 * (the whole C++ runtime), else from the GraalVM toolchain's `bin` (only its core DLLs).
 */
private fun JvmApplicationContext.registerCopyGraalvmCRuntime(
    graalvm: GraalvmSettings,
    graalvmHome: Provider<String>,
    nativeImageCompile: TaskProvider<Exec>,
    outputDir: Provider<Directory>,
): TaskProvider<Copy> {
    val requestedDlls = graalvm.windows.dlls.get()
    val graalvmBin = graalvmHome.map { "$it/bin" }
    val cRuntimeSourceDirs: Provider<List<String>> =
        graalvm.windows.sourceDir
            .map { listOf(it.asFile.absolutePath) }
            .orElse(
                graalvmBin.map { bin ->
                    listOfNotNull(MsvcRedistLocator.locateCrtDir(currentArch.id)?.absolutePath, bin)
                },
            )
    return tasks.register<Copy>(
        taskNameAction = "copy",
        taskNameObject = "graalvmCRuntimeDlls",
    ) {
        description = "Copy MSVC C/C++ runtime DLLs next to the native executable"
        dependsOn(nativeImageCompile)
        // The first source holding a DLL wins, so all of them come from one runtime version
        duplicatesStrategy = DuplicatesStrategy.EXCLUDE
        from(cRuntimeSourceDirs) {
            requestedDlls.forEach { dll -> include(dll) }
        }
        into(outputDir)
        doLast {
            val present =
                outputDir.get().asFile.list()?.map { name -> name.lowercase() }?.toSet().orEmpty()
            val missing = requestedDlls.filterNot { dll -> dll.lowercase() in present }
            if (missing.isNotEmpty()) {
                logger.warn(
                    "[graalvm] C runtime DLLs not found in ${cRuntimeSourceDirs.get().joinToString()}: " +
                        "${missing.joinToString()}. The app may fail to start with a " +
                        "\"DLL not found\" error on machines without the Visual C++ " +
                        "Redistributable. Point graalvm.windows.sourceDir at a directory " +
                        "that contains them (e.g. the MSVC redistributable folder).",
                )
            }
        }
    }
}

// ═══════════════════════════════════════════════════════════════════
// Linux packaging
// ═══════════════════════════════════════════════════════════════════

@Suppress("LongParameterList")
private fun JvmApplicationContext.configureLinuxGraalvmPackaging(
    graalvm: GraalvmSettings,
    graalvmHome: org.gradle.api.provider.Provider<String>,
    nativeImageCompile: TaskProvider<Exec>,
    nativeCompileDir: org.gradle.api.provider.Provider<org.gradle.api.file.Directory>,
    imageName: org.gradle.api.provider.Provider<String>,
    packageUberJar: TaskProvider<Jar>,
    unpackNucleusNatives: TaskProvider<AbstractUnpackNucleusNativesTask>,
): TaskProvider<DefaultTask> {
    val headless = graalvm.headless.get()
    val outputDir = graalvmOutputDir.map { it.dir(resolvedPackageNameProvider().get()) }

    val copyBinary =
        tasks.register<Copy>(
            taskNameAction = "copy",
            taskNameObject = "graalvmBinaryToOutput",
        ) {
            description = "Copy native binary into output directory"
            dependsOn(nativeImageCompile)
            from(nativeCompileDir.map { it.file(imageName.get()) })
            into(outputDir)
            // Gradle snapshots the output directory for incremental build tracking.
            // strip(1) creates temporary files in the same directory, causing
            // NoSuchFileException if this task runs in parallel with stripSoLibs.
            doNotTrackState("Shared output directory is modified by strip tasks")
        }

    val guiLibs =
        registerCopyGraalvmLinuxGuiLibs(graalvmHome, nativeImageCompile, nativeCompileDir, packageUberJar, outputDir)
    val copyAwtSoLibs = guiLibs.awtSoLibs
    val copyJvmSo = guiLibs.jvmSo
    // noJavaDesktop (prototype): nothing loads libawt (nor the libjvm / libjava shims it needs).
    if (app.optNoJavaDesktop) {
        copyAwtSoLibs.configure { it.enabled = false }
        copyJvmSo.configure { it.enabled = false }
    }
    val copySkikoLib = guiLibs.skikoLib

    val fixRpath =
        tasks.register<Exec>(
            taskNameAction = "fix",
            taskNameObject = "graalvmRpath",
        ) {
            description = "Set RPATH to \$ORIGIN on the binary so it finds .so libs next to it"
            dependsOn(copyBinary)
            val binary = outputDir.map { it.file(imageName.get()) }
            commandLine("patchelf", "--set-rpath", "\$ORIGIN", binary.get().asFile.absolutePath)
        }

    val copyNucleusNatives = copyGraalvmNucleusNatives(unpackNucleusNatives, into = outputDir, doNotTrack = true)

    val copyAppResources = copyGraalvmAppResources(into = outputDir)

    // strip(1) writes a temporary file next to its target and renames it over it. A tracked Copy
    // into the same directory that snapshots it meanwhile fails on the vanished file
    // (NoSuchFileException), so nothing may write the directory while a strip runs. mustRunAfter,
    // not dependsOn: a headless build has no AWT or libjvm copy to pull in.
    val writesOutputDir = listOf(copyBinary, copyAwtSoLibs, copyJvmSo, copyNucleusNatives, copyAppResources)

    val stripSoLibs =
        tasks.register<Exec>(
            taskNameAction = "strip",
            taskNameObject = "graalvmSoLibs",
        ) {
            description = "Strip debug symbols from .so libs"
            dependsOn(copyAwtSoLibs, copyJvmSo, copyNucleusNatives)
            mustRunAfter(writesOutputDir)
            commandLine("bash", "-c", "strip --strip-debug '${outputDir.get().asFile.absolutePath}'/*.so")
        }

    // After the strip, never before: patchelf moves the dynamic section of a small library into a
    // new segment, and the strip of older binutils (2.38, Ubuntu 22.04) then lays the file out
    // misaligned. native-image's libjava / libjvm shims are that small, and every AWT library
    // links them: none could be loaded ("ELF load command address/offset not page-aligned").
    val fixSoRpath =
        tasks.register<Exec>(
            taskNameAction = "fix",
            taskNameObject = "graalvmSoRpath",
        ) {
            description = "Set RPATH to \$ORIGIN on companion .so libs so inter-library deps resolve"
            dependsOn(copyAwtSoLibs, copyJvmSo, copyNucleusNatives, stripSoLibs)
            val dir = outputDir.get().asFile.absolutePath
            // The output directory is shared and never cleaned: a build without noJavaDesktop
            // leaves its AWT libraries there, and the next package would ship them again.
            if (app.optNoJavaDesktop) {
                doFirst { LINUX_AWT_COMPANION_LIBS.forEach { lib -> File(dir, lib).delete() } }
            }
            commandLine("bash", "-c", "for f in '$dir'/*.so; do patchelf --set-rpath '\$ORIGIN' \"\$f\"; done")
        }

    // Strip the main native-image executable. Unlike the companion .so libs, the ELF binary
    // carries a full .symtab (native-image emits no separate debug info without -g), so a plain
    // strip removes the symbol table and reclaims tens of MB. Runs after patchelf so the RPATH
    // edit is preserved.
    val stripBinary =
        tasks.register<Exec>(
            taskNameAction = "strip",
            taskNameObject = "graalvmBinary",
        ) {
            description = "Strip symbols from the native image executable"
            dependsOn(copyBinary, fixRpath)
            mustRunAfter(writesOutputDir)
            val binary = outputDir.map { it.file(imageName.get()) }
            commandLine("strip", binary.get().asFile.absolutePath)
        }

    return tasks.register<DefaultTask>(
        taskNameAction = "package",
        taskNameObject = "graalvmNative",
    ) {
        description = "Build native image and package with .so libs"
        dependsOn(copyBinary, copyAppResources, copyNucleusNatives, fixRpath, stripBinary)
        if (!headless) {
            dependsOn(
                copyAwtSoLibs,
                copyJvmSo,
                fixSoRpath,
                stripSoLibs,
            )
        }
        if (shipsSkikoBesideExecutable(currentOS, headless)) dependsOn(copySkikoLib)
    }
}

/** Copy tasks of the GUI companion libraries of a Linux native image. */
private class GraalvmLinuxGuiLibCopies(
    val awtSoLibs: TaskProvider<Copy>,
    val jvmSo: TaskProvider<Copy>,
    val skikoLib: TaskProvider<Copy>,
)

/** Registers the copies of the AWT, libjvm and Skiko libraries next to the Linux executable. */
private fun JvmApplicationContext.registerCopyGraalvmLinuxGuiLibs(
    graalvmHome: Provider<String>,
    nativeImageCompile: TaskProvider<Exec>,
    nativeCompileDir: Provider<Directory>,
    packageUberJar: TaskProvider<Jar>,
    outputDir: Provider<Directory>,
): GraalvmLinuxGuiLibCopies {
    val copyAwtSoLibs =
        tasks.register<Copy>(
            taskNameAction = "copy",
            taskNameObject = "graalvmAwtSoLibs",
        ) {
            description = "Copy AWT .so libs into output directory"
            dependsOn(nativeImageCompile)
            preferNativeImageJdkShims(nativeCompileDir, "libjava.so")
            from(graalvmHome.map { "$it/lib" }) {
                include(LINUX_AWT_COMPANION_LIBS.filter { lib -> lib != "libjvm.so" })
            }
            into(outputDir)
        }

    val copyJvmSo =
        tasks.register<Copy>(
            taskNameAction = "copy",
            taskNameObject = "graalvmJvmSo",
        ) {
            description = "Copy libjvm.so into output directory"
            dependsOn(nativeImageCompile)
            preferNativeImageJdkShims(nativeCompileDir, "libjvm.so")
            from(graalvmHome.map { "$it/lib/server" }) {
                include("libjvm.so")
            }
            into(outputDir)
        }


    // Skiko's Library.findAndLoad() looks for libskiko-linux-*.so in java.home/lib/.
    // GraalVmInitializer sets java.home to the executable directory, so the library
    // must be in lib/ alongside the binary. This is the only copy: the image is compiled
    // without it (unpackGraalvmNucleusNatives' droppedEntries, #821), so without it Skiko
    // falls through to resource extraction, which fails.
    val skikoLibName = skikoLibraryFileName(currentOS, currentArch)
    val skikoLibFile = packageUberJar.flatMap { it.archiveFile }
    val copySkikoLib =
        tasks.register<Copy>(
            taskNameAction = "copy",
            taskNameObject = "graalvmSkikoLib",
        ) {
            description = "Extract $skikoLibName from uber JAR into lib/ subdir so Skiko can load it"
            dependsOn(packageUberJar)
            from(project.zipTree(skikoLibFile)) {
                include(skikoLibName)
            }
            into(outputDir.map { it.dir("lib") })
        }

    return GraalvmLinuxGuiLibCopies(copyAwtSoLibs, copyJvmSo, copySkikoLib)
}

// ═══════════════════════════════════════════════════════════════════
// Electron-builder integration
// ═══════════════════════════════════════════════════════════════════

private fun JvmApplicationContext.configureGraalvmElectronBuilderPackaging(
    packageGraalvmNative: TaskProvider<out DefaultTask>,
    unpackDefaultResources: TaskProvider<AbstractUnpackDefaultApplicationResourcesTask>,
    imageName: org.gradle.api.provider.Provider<String>,
    sandboxedMacApp: TaskProvider<AbstractAssembleSandboxedGraalvmMacAppTask>?,
) {
    val formats = app.nativeDistributions.targetFormats
    val ebFormats =
        formats.filter { it.backend == PackagingBackend.ELECTRON_BUILDER && !app.nativeDistributions.isSandboxed(it) }
    // The Mac App Store PKG is built from the sandboxed app (registerSandboxedMacGraalvmApp).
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
        // info, not warn: the configuration is legitimate and nothing is lost overall — the JVM
        // package task still builds the store package. Only the GraalVM-native variant is skipped,
        // and warning on every configuration would fire on any project combining the two.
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

                // The app image root is the output directory from the native packaging step
                appImageRoot.set(appRoot)

                destinationDir.set(
                    app.nativeDistributions.outputBaseDir.map {
                        it.dir("$appDirName/graalvm-${targetFormat.outputDirName}")
                    },
                )

                packageName.set(resolvedPackageNameProvider())
                macBundleName.set(resolvedMacBundleNameProvider())
                packageVersion.set(packageVersionFor(targetFormat))

                // Only wire platform-specific icons/entitlements for the current OS
                // to avoid validation errors from missing cross-platform files.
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
                // A PNG fallback for the logos left unset, as on the JVM pipeline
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
            // A sandboxed PKG is the Mac App Store one, built from the sandboxed app; any other
            // PKG is Developer ID.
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
// Project resource discovery
// ═══════════════════════════════════════════════════════════════════

/**
 * Resolves the resource source directories that belong to the project itself: its own source
 * sets plus those of every `project(...)` module dependency on the given runtime configuration.
 * Third-party JAR resources are intentionally excluded — they are covered by the L1/L2 metadata
 * and static analysis.
 *
 * Each entry is a [SourceDirectorySet.getSourceDirectories] file collection, which carries the
 * task dependencies of the directories it contains (e.g. Compose's generated resource dirs are
 * outputs of `assembleDesktopMainResources` / `generateAppProperties`). Wiring these — rather
 * than plain [File] paths — lets Gradle infer the producing tasks automatically. Sibling
 * projects that are not yet evaluated simply contribute nothing.
 */
private fun JvmApplicationContext.collectProjectResourceProjects(runtimeConfigName: String?): Set<Project> {
    val projects = linkedSetOf(project)
    // Transitive: a resource of a module the app only reaches through another module (an
    // `api(project(...))` of a direct dependency) is loaded at run time just the same.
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

/**
 * The runtime classpath configurations of [p]'s JVM side: `runtimeClasspath` for a Kotlin/JVM or
 * Java module, the JVM targets' main compilations for a Kotlin Multiplatform one
 * (`jvmRuntimeClasspath`, `desktopRuntimeClasspath`), which has no `runtimeClasspath` at all.
 */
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

/**
 * Resolved lazily: the app project is often evaluated before the modules it depends on (Gradle
 * configures projects in path order, and `:app` sorts before `:feature-*`), and an unevaluated
 * module has no source sets yet — read eagerly, its resources were silently left out of the image.
 */
private fun JvmApplicationContext.collectProjectResourceDirs(runtimeConfigName: String?): List<FileCollection> =
    listOf(
        project.files(
            Callable { collectProjectResourceProjects(runtimeConfigName).flatMap { resourceSrcDirsOf(it) } },
        ),
    )

/**
 * The `buildNative<OS>` tasks of the resource-contributing projects. They write the JNI `.so`/
 * `.dylib`/`.dll` into `src/main/resources/nucleus/native` — i.e. *into* a resource source
 * directory that [GenerateProjectResourceMetadataTask] reads — so that task must depend on them
 * or Gradle flags an implicit dependency. `src/main/resources` isn't a declared build output of
 * the source set, so the [FileCollection] dependency inference in [resourceSrcDirsOf] can't see
 * these producers; wire them explicitly. Non-host variants self-skip (`onlyIf`), so depending on
 * all of them is harmless.
 */
private fun JvmApplicationContext.collectNativeBuildTasks(runtimeConfigName: String?): List<Any> =
    collectProjectResourceProjects(runtimeConfigName).flatMap(::buildNativeTasksOf)

/**
 * [p]'s `buildNative<OS>` tasks, selected by name. `tasks.matching` would create every task the
 * project has registered in order to test it, and a task of another platform can refuse to be
 * created at all: the Kotlin plugin fails on the iOS tasks of a Linux arm64 host.
 */
internal fun buildNativeTasksOf(p: Project): List<TaskProvider<Task>> =
    p.tasks.names.filter { it.startsWith("buildNative") }.map(p.tasks::named)

/**
 * Wires the app's own compilation class directories into [AnalyzeStaticMetadataTask]
 * for orphan / project-class detection (#441).
 *
 * Prefers [JvmApplicationRuntimeFilesProvider.projectClassDirs] (target-aware:
 * `jvm("desktop")`, default `jvm`, Kotlin/JVM `main`, Java `main`). Falls back to
 * discovering every JVM main compilation when the app was configured via
 * `fromFiles` / custom jars without a provider.
 */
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

/**
 * Fallback: class-output collections for every JVM `main` compilation in the project
 * (KMP named targets, Kotlin/JVM, plain Java). Used when no runtime-files provider
 * is configured.
 */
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

/** Task names that produce [discoverProjectClassDirCollections] outputs. */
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

/** Resource source directory collections declared by a project, across KMP JVM, Kotlin/JVM and plain Java. */
private fun resourceSrcDirsOf(p: Project): List<FileCollection> {
    val collections = mutableListOf<FileCollection>()

    // Kotlin Multiplatform: resources of every JVM target's main compilation (and its
    // associated/depended-on source sets, e.g. commonMain).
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

    // Kotlin/JVM single-target projects.
    runCatching {
        p.kotlinJvmExtOrNull?.sourceSets?.findByName("main")?.resources?.sourceDirectories?.let(collections::add)
    }

    // Plain Java projects (or the java plugin applied alongside Kotlin).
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

/** The AWT libraries (and the libjava / libjvm shims they link) shipped beside a Linux executable. */
private val LINUX_AWT_COMPANION_LIBS =
    listOf(
        "libawt.so",
        "libawt_headless.so",
        "libawt_xawt.so",
        "libfontmanager.so",
        "libfreetype.so",
        "libjava.so",
        "libjavajpeg.so",
        "libjawt.so",
        "libjsound.so",
        "liblcms.so",
        "libmlib_image.so",
        "libjvm.so",
    )

/** The AWT DLLs (and the java.dll / jvm.dll shims they link) shipped beside a Windows executable. */
private val WINDOWS_AWT_COMPANION_LIBS =
    listOf(
        "awt.dll",
        "java.dll",
        "javajpeg.dll",
        "jsound.dll",
        "fontmanager.dll",
        "freetype.dll",
        "lcms.dll",
        "mlib_image.dll",
        "javaaccessbridge.dll",
        // javaaccessbridge.dll imports jawt.dll, which Windows resolves from the
        // executable's directory, not bin/: without this copy, AWT dies at startup
        // under Java Access Bridge (screen readers, `jabswitch -enable`) unless some
        // JDK on PATH happens to provide it — never the case in an MSIX install.
        "jawt.dll",
        "jvm.dll",
    )

/**
 * Services `java.desktop` provides (`java --describe-module java.desktop`), plus Java2D's engine and
 * the ones `jdk.accessibility` and `jdk.unsupported.desktop` provide to it.
 */
private val NO_JAVA_DESKTOP_SERVICES =
    listOf(
        "javax.accessibility.AccessibilityProvider",
        "sun.swing.InteropProvider",
        "sun.datatransfer.DesktopDatatransferService",
        "sun.java2d.pipe.RenderingEngine",
        "java.net.ContentHandlerFactory",
        "javax.print.PrintServiceLookup",
        "javax.print.StreamPrintServiceFactory",
        "javax.sound.midi.spi.MidiDeviceProvider",
        "javax.sound.midi.spi.MidiFileReader",
        "javax.sound.midi.spi.MidiFileWriter",
        "javax.sound.midi.spi.SoundbankReader",
        "javax.sound.sampled.spi.AudioFileReader",
        "javax.sound.sampled.spi.AudioFileWriter",
        "javax.sound.sampled.spi.FormatConversionProvider",
        "javax.sound.sampled.spi.MixerProvider",
    )
