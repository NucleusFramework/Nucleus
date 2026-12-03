/*
 * Copyright 2020-2022 JetBrains s.r.o. and respective authors and developers.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

package dev.nucleusframework.desktop.application.internal

import dev.nucleusframework.desktop.application.internal.NativeLibArchDetector.NativeArch
import dev.nucleusframework.desktop.application.internal.NativeLibArchDetector.NativeOs
import dev.nucleusframework.internal.utils.Arch
import dev.nucleusframework.internal.utils.OS
import dev.nucleusframework.internal.utils.currentArch
import dev.nucleusframework.internal.utils.currentOS
import org.gradle.api.Project
import org.gradle.api.artifacts.transform.InputArtifact
import org.gradle.api.artifacts.transform.TransformAction
import org.gradle.api.artifacts.transform.TransformOutputs
import org.gradle.api.artifacts.transform.TransformParameters
import org.gradle.api.attributes.Attribute
import org.gradle.api.attributes.LibraryElements
import org.gradle.api.file.FileSystemLocation
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.work.DisableCachingByDefault

@DisableCachingByDefault(because = "Stripping native libs from JARs is fast and not worth caching")
internal abstract class CleanNativeLibsTransform : TransformAction<CleanNativeLibsTransform.Parameters> {
    interface Parameters : TransformParameters {
        @get:org.gradle.api.tasks.Input
        val targetOs: Property<String>

        @get:org.gradle.api.tasks.Input
        val targetArch: Property<String>
    }

    @get:InputArtifact
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val inputArtifact: Provider<FileSystemLocation>

    override fun transform(outputs: TransformOutputs) {
        val inputFile = inputArtifact.get().asFile
        if (!inputFile.name.endsWith(".jar")) {
            outputs.file(inputFile)
            return
        }

        val expectedOs =
            mapOs(parameters.targetOs.get()) ?: run {
                outputs.file(inputFile)
                return
            }
        val expectedArch =
            mapArch(parameters.targetArch.get()) ?: run {
                outputs.file(inputFile)
                return
            }

        val entriesToRemove = NativeLibArchDetector.collectForeignNativeEntries(inputFile, expectedOs, expectedArch)
        if (entriesToRemove.isEmpty()) {
            outputs.file(inputFile)
            return
        }

        NativeLibArchDetector.copyJarWithout(inputFile, outputs.file(inputFile.name), entriesToRemove)
    }

    private fun mapOs(os: String): NativeOs? =
        when (os) {
            "windows" -> NativeOs.WINDOWS
            "linux" -> NativeOs.LINUX
            "macos" -> NativeOs.MACOS
            else -> null
        }

    private fun mapArch(arch: String): NativeArch? =
        when (arch) {
            "x64" -> NativeArch.X64
            "arm64" -> NativeArch.ARM64
            else -> null
        }
}

private val NATIVE_LIBS_CLEANED = Attribute.of("native-libs-cleaned", Boolean::class.javaObjectType)

internal fun registerCleanNativeLibsTransform(project: Project) {
    val osName =
        when (currentOS) {
            OS.Windows -> "windows"
            OS.Linux -> "linux"
            OS.MacOS -> "macos"
        }
    val archName =
        when (currentArch) {
            Arch.X64 -> "x64"
            Arch.Arm64 -> "arm64"
        }

    project.dependencies.registerTransform(CleanNativeLibsTransform::class.java) { spec ->
        spec.from.attribute(NATIVE_LIBS_CLEANED, false)
        spec.to.attribute(NATIVE_LIBS_CLEANED, true)
        spec.parameters.targetOs.set(osName)
        spec.parameters.targetArch.set(archName)
    }

    val isMultiplatform = project.plugins.hasPlugin("org.jetbrains.kotlin.multiplatform")
    val jarLibraryElements =
        project.objects.named(LibraryElements::class.java, LibraryElements.JAR)

    project.configurations.configureEach { configuration ->
        val name = configuration.name
        if (name.endsWith("RuntimeClasspath", ignoreCase = true) && !name.contains("Test", ignoreCase = true)) {
            val isAndroid = configuration.attributes.keySet().any { it.name.startsWith("com.android") }
            val isHotReload = name.contains("HotReload", ignoreCase = true)
            if (!isAndroid && !isHotReload) {
                configuration.attributes.attribute(NATIVE_LIBS_CLEANED, true)
                if (isMultiplatform) {
                    configuration.attributes.attribute(
                        LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE,
                        jarLibraryElements,
                    )
                }
            }
        }
    }

    project.dependencies.artifactTypes.configureEach { artifactType ->
        if (artifactType.name == "jar") {
            artifactType.attributes.attribute(NATIVE_LIBS_CLEANED, false)
        }
    }
}
