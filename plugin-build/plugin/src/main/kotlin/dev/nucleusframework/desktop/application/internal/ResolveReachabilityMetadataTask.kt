package dev.nucleusframework.desktop.application.internal

import dev.nucleusframework.packaging.GraalvmConfig
import dev.nucleusframework.packaging.GraalvmMetadataRepoConfig
import dev.nucleusframework.packaging.NucleusPackaging
import dev.nucleusframework.packaging.PackagingConfig
import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.SetProperty
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault
import java.io.File

/**
 * Gradle task wrapper delegating L2 Oracle GraalVM reachability metadata repository resolution to
 * [NucleusPackaging.resolveGraalvmMetadataRepository].
 */
@DisableCachingByDefault(because = "Resolves external metadata repository; output depends on extracted ZIP contents")
abstract class ResolveReachabilityMetadataTask : DefaultTask() {
    @get:Input
    abstract val repoEnabled: Property<Boolean>

    @get:Input
    abstract val repoVersion: Property<String>

    @get:Input
    abstract val excludedModules: SetProperty<String>

    @get:Input
    abstract val moduleToConfigVersion: MapProperty<String, String>

    /** The metadata repository ZIP file(s) resolved from Maven. */
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val metadataZipFiles: ConfigurableFileCollection

    /** The runtime classpath JARs — used to list dependency coordinates. */
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val runtimeClasspath: ConfigurableFileCollection

    @get:Input
    abstract val outputDirsFile: Property<File>

    @get:Input
    abstract val extractionDir: Property<File>

    /** Extracts matching repository entries into [extractionDir] and records paths in [outputDirsFile]. */
    @TaskAction
    fun resolve() {
        NucleusPackaging.resolveGraalvmMetadataRepository(
            config =
                PackagingConfig(
                    graalvm =
                        GraalvmConfig(
                            metadataRepository =
                                GraalvmMetadataRepoConfig(
                                    enabled = repoEnabled.get(),
                                    version = repoVersion.get(),
                                    excludedModules = excludedModules.getOrElse(emptySet()),
                                    moduleToConfigVersion = moduleToConfigVersion.getOrElse(emptyMap()),
                                ),
                        ),
                ),
            jars = runtimeClasspath.files.toList(),
            zipFile = metadataZipFiles.files.firstOrNull(),
            outputDir = extractionDir.get(),
            outputDirsFile = outputDirsFile.get(),
            services = logger.asPackagingServices(),
        )
    }
}
