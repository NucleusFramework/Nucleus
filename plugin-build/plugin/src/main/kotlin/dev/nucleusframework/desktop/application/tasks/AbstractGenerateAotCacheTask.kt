/*
 * Copyright 2020-2022 JetBrains s.r.o. and respective authors and developers.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

package dev.nucleusframework.desktop.application.tasks

import dev.nucleusframework.desktop.application.dsl.AotCacheCompatibility
import dev.nucleusframework.desktop.application.dsl.WindowsSigningSettings
import dev.nucleusframework.desktop.application.internal.CoreAotCache
import dev.nucleusframework.desktop.application.internal.CoreArgFile
import dev.nucleusframework.desktop.application.internal.JvmRuntimeProperties
import dev.nucleusframework.desktop.application.internal.WindowsAppImageSigner
import dev.nucleusframework.desktop.application.internal.asPackagingServices
import dev.nucleusframework.desktop.tasks.AbstractNucleusTask
import dev.nucleusframework.internal.utils.currentArch
import dev.nucleusframework.internal.utils.notNullProperty
import dev.nucleusframework.internal.utils.nullableProperty
import dev.nucleusframework.packaging.AotCacheConfig
import dev.nucleusframework.packaging.AotCacheRequest
import dev.nucleusframework.packaging.DistributionsConfig
import dev.nucleusframework.packaging.ExperimentalNucleusPackagingApi
import dev.nucleusframework.packaging.NucleusPackaging
import dev.nucleusframework.packaging.PackagingConfig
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

internal const val AOT_CACHE_FILENAME = CoreAotCache.AOT_CACHE_FILENAME

internal fun buildAotJavaArgs(
    classpath: String,
    javaOptions: List<String>,
    mainClass: String,
    aotCacheFile: File,
    tuningArgs: List<String> = emptyList(),
): List<String> = CoreAotCache.buildAotJavaArgs(classpath, javaOptions, mainClass, aotCacheFile, tuningArgs)

internal fun buildAotAdapterCachingArgs(adapterCaching: Boolean): List<String> =
    CoreAotCache.buildAotAdapterCachingArgs(adapterCaching)

internal fun buildAotTrainingTuningArgs(
    adapterCachingArgs: List<String>,
    extraArgs: List<String>,
): List<String> = CoreAotCache.buildAotTrainingTuningArgs(adapterCachingArgs, extraArgs)

internal fun writeJavaArgFile(
    file: File,
    args: List<String>,
) = CoreArgFile.writeArgFile(file, args)

internal fun escapeArgForArgFile(arg: String): String = CoreArgFile.escapeToken(arg)

internal fun buildAotTempFileCandidateDirs(
    appDir: File,
    aotCacheFile: File,
    tmpDirPath: String? = System.getProperty("java.io.tmpdir"),
): List<File> = CoreAotCache.buildAotTempFileCandidateDirs(appDir, aotCacheFile, tmpDirPath)

internal fun createAotTempFileWithFallback(
    prefix: String,
    suffix: String,
    candidateDirs: List<File>,
): File = CoreAotCache.createAotTempFileWithFallback(prefix, suffix, candidateDirs)

/**
 * Generates a JDK 25+ AOT cache for a Compose Desktop distributable.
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
            set(CoreAotCache.DEFAULT_SAFETY_TIMEOUT_SECONDS)
        }

    /**
     * Whether the cache may contain CPU-specific adapter code. `false` (the default) keeps the
     * cache portable across CPUs.
     */
    @get:Input
    val adapterCaching: Property<Boolean> =
        objects.notNullProperty<Boolean>().apply {
            set(false)
        }

    /** Windows signing settings, read to sign the DLLs inside JARs before training. */
    @get:Internal
    internal var windowsSigning: WindowsSigningSettings? = null

    /** Description stamped on those signatures, the product name electron-builder uses. */
    @get:Internal
    internal val windowsSigningDescription: Property<String> = objects.nullableProperty()

    /** Whether DLLs inside JARs are signed before training. */
    @get:Input
    internal val signJarLibraries: Property<Boolean> = objects.notNullProperty(false)

    /** Extra JVM arguments passed to the training run only. */
    @get:Input
    val extraTrainingJvmArgs: ListProperty<String> = objects.listProperty(String::class.java)

    /**
     * Trains the AOT cache by running the packaged app with the options of its launcher `.cfg`, then adds the
     * cache to the `.cfg` so the launcher uses it.
     */
    @OptIn(ExperimentalNucleusPackagingApi::class)
    @TaskAction
    fun execute() {
        val baseDir = distributableDir.get().asFile
        val appDir = CoreAotCache.findAppDir(baseDir)
        signJarLibrariesBeforeTraining(appDir)

        val jdkMajorVersion =
            javaRuntimePropertiesFile.orNull?.asFile
                ?.takeIf { it.exists() }
                ?.let { JvmRuntimeProperties.readFromFile(it).majorVersion }
        val allowAdapters = adapterCaching.get()
        val config =
            PackagingConfig(
                nativeDistributions =
                    DistributionsConfig(
                        aotCache =
                            AotCacheConfig(
                                enabled = true,
                                compatibility =
                                    if (allowAdapters) {
                                        AotCacheCompatibility.NATIVE
                                    } else {
                                        AotCacheCompatibility.COMPATIBILITY
                                    },
                                safetyTimeoutSeconds = safetyTimeoutSeconds.get(),
                                adapterCaching = allowAdapters,
                                extraTrainingJvmArgs = extraTrainingJvmArgs.get(),
                            ),
                    ),
            )
        try {
            NucleusPackaging.generateAotCache(
                config = config,
                request =
                    AotCacheRequest(
                        appDir = appDir,
                        javaHome = File(javaHome.get()),
                        jdkMajorVersion = jdkMajorVersion,
                        macRuntimeEntitlementsFile = macRuntimeEntitlementsFile.orNull?.asFile,
                    ),
                services = logger.asPackagingServices(),
            )
        } catch (e: IllegalStateException) {
            throw GradleException(e.message ?: "AOT cache generation failed", e)
        }
    }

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
}
