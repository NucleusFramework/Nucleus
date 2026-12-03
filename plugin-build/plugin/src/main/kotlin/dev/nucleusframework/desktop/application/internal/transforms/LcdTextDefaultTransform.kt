package dev.nucleusframework.desktop.application.internal.transforms

import org.gradle.api.Project
import org.gradle.api.artifacts.transform.CacheableTransform
import org.gradle.api.artifacts.transform.InputArtifact
import org.gradle.api.artifacts.transform.TransformAction
import org.gradle.api.artifacts.transform.TransformOutputs
import org.gradle.api.artifacts.transform.TransformParameters
import org.gradle.api.attributes.Attribute
import org.gradle.api.attributes.LibraryElements
import org.gradle.api.file.FileSystemLocation
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.Classpath

/**
 * Gradle artifact transform wrapper around `:core`'s [LcdTextClassPatcher] enabling
 * LCD / ClearType text on Windows (Compose issue #875).
 */
@CacheableTransform
internal abstract class LcdTextDefaultTransform : TransformAction<TransformParameters.None> {
    @get:Classpath
    @get:InputArtifact
    abstract val inputArtifact: Provider<FileSystemLocation>

    override fun transform(outputs: TransformOutputs) {
        val input = inputArtifact.get().asFile
        if (!input.name.startsWith(UI_TEXT_ARTIFACT_PREFIX) || input.extension != "jar") {
            outputs.file(inputArtifact)
            return
        }
        val output = outputs.file("${input.nameWithoutExtension}$PATCHED_JAR_SUFFIX.jar")
        LcdTextClassPatcher.patchJar(input, output)
    }
}

private const val UI_TEXT_ARTIFACT_PREFIX = "ui-text-desktop"
private const val PATCHED_JAR_SUFFIX = "-nucleus-lcd"

private val LCD_TEXT_PATCHED: Attribute<Boolean> =
    Attribute.of("dev.nucleusframework.lcd-text-default", Boolean::class.javaObjectType)

private const val PATCH_OPT_OUT_PROPERTY = "nucleus.text.lcd.patch"

internal fun configureLcdTextDefaultTransform(project: Project) {
    val enabled =
        project.providers
            .gradleProperty(PATCH_OPT_OUT_PROPERTY)
            .map { it != "false" }
            .getOrElse(true)
    if (!enabled) return

    project.dependencies.registerTransform(LcdTextDefaultTransform::class.java) { spec ->
        spec.from.attribute(LCD_TEXT_PATCHED, false)
        spec.to.attribute(LCD_TEXT_PATCHED, true)
    }

    requestPatchedRuntimeVariant(project, LCD_TEXT_PATCHED)
}

internal fun requestPatchedRuntimeVariant(
    project: Project,
    attribute: Attribute<Boolean>,
) {
    val isMultiplatform = project.plugins.hasPlugin("org.jetbrains.kotlin.multiplatform")
    val jarLibraryElements =
        project.objects.named(LibraryElements::class.java, LibraryElements.JAR)

    project.configurations.configureEach { configuration ->
        val name = configuration.name
        if (name.endsWith("RuntimeClasspath", ignoreCase = true) && !name.contains("Test", ignoreCase = true)) {
            val isAndroid = configuration.attributes.keySet().any { it.name.startsWith("com.android") }
            val isHotReload = name.contains("HotReload", ignoreCase = true)
            if (!isAndroid && !isHotReload) {
                configuration.attributes.attribute(attribute, true)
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
            artifactType.attributes.attribute(attribute, false)
        }
    }
}
