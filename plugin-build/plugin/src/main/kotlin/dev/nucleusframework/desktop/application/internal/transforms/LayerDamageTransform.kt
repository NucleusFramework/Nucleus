package dev.nucleusframework.desktop.application.internal.transforms

import org.gradle.api.Project
import org.gradle.api.artifacts.transform.CacheableTransform
import org.gradle.api.artifacts.transform.InputArtifact
import org.gradle.api.artifacts.transform.TransformAction
import org.gradle.api.artifacts.transform.TransformOutputs
import org.gradle.api.artifacts.transform.TransformParameters
import org.gradle.api.attributes.Attribute
import org.gradle.api.file.FileSystemLocation
import org.gradle.api.logging.Logging
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.Classpath
import java.io.File

/**
 * Gradle artifact transform wrapper around `:core`'s [LayerDamageClassPatcher] and
 * [GraphicsLayerHooksPatcher] for partial redraw (#755).
 */
@CacheableTransform
internal abstract class LayerDamageTransform : TransformAction<TransformParameters.None> {
    @get:Classpath
    @get:InputArtifact
    abstract val inputArtifact: Provider<FileSystemLocation>

    override fun transform(outputs: TransformOutputs) {
        val input = inputArtifact.get().asFile
        val isJar = input.extension == "jar"
        val patched =
            when {
                isJar && input.name.startsWith(UI_ARTIFACT_PREFIX) && LayerDamageClassPatcher.hasLayerClass(input) ->
                    LayerDamageClassPatcher.patchJar(input, patchedOutput(outputs, input))
                isJar && input.name.startsWith(UI_GRAPHICS_ARTIFACT_PREFIX) &&
                    GraphicsLayerHooksPatcher.hasGraphicsLayerClass(input) ->
                    GraphicsLayerHooksPatcher.patchJar(input, patchedOutput(outputs, input))
                else -> {
                    outputs.file(inputArtifact)
                    true
                }
            }
        if (!patched) {
            Logging.getLogger(LayerDamageTransform::class.java).warn(
                "Nucleus partialRedraw: {} does not have the Compose layer methods this Nucleus " +
                    "version patches; partial redraw is disabled and every frame repaints in full.",
                input.name,
            )
        }
    }

    private fun patchedOutput(
        outputs: TransformOutputs,
        input: File,
    ): File = outputs.file("${input.nameWithoutExtension}$PATCHED_JAR_SUFFIX.jar")
}

private const val UI_ARTIFACT_PREFIX = "ui-desktop-"
private const val UI_GRAPHICS_ARTIFACT_PREFIX = "ui-graphics-desktop-"
private const val PATCHED_JAR_SUFFIX = "-nucleus-damage"

private val LAYER_DAMAGE_PATCHED: Attribute<Boolean> =
    Attribute.of("dev.nucleusframework.layer-damage", Boolean::class.javaObjectType)

internal fun configureLayerDamageTransform(project: Project) {
    project.dependencies.registerTransform(LayerDamageTransform::class.java) { spec ->
        spec.from.attribute(LAYER_DAMAGE_PATCHED, false)
        spec.to.attribute(LAYER_DAMAGE_PATCHED, true)
    }
    requestPatchedRuntimeVariant(project, LAYER_DAMAGE_PATCHED)
}
