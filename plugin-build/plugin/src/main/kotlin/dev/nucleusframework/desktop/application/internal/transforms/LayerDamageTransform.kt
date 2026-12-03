package dev.nucleusframework.desktop.application.internal.transforms

import dev.nucleusframework.desktop.application.internal.transforms.ComposeBytecodePatcher.PartialRedrawOutcome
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
        val outcome =
            ComposeBytecodePatcher.patchPartialRedrawIfApplicable(input) { suggestedName ->
                outputs.file(suggestedName)
            }
        when (outcome) {
            PartialRedrawOutcome.NOT_APPLICABLE -> outputs.file(inputArtifact)
            PartialRedrawOutcome.PATCHED -> Unit
            PartialRedrawOutcome.INCOMPATIBLE -> {
                Logging.getLogger(LayerDamageTransform::class.java).warn(
                    "Nucleus partialRedraw: {} does not have the Compose layer methods this Nucleus " +
                        "version patches; partial redraw is disabled and every frame repaints in full.",
                    input.name,
                )
            }
        }
    }
}

private val LAYER_DAMAGE_PATCHED: Attribute<Boolean> =
    Attribute.of("dev.nucleusframework.layer-damage", Boolean::class.javaObjectType)

internal fun configureLayerDamageTransform(project: Project) {
    project.dependencies.registerTransform(LayerDamageTransform::class.java) { spec ->
        spec.from.attribute(LAYER_DAMAGE_PATCHED, false)
        spec.to.attribute(LAYER_DAMAGE_PATCHED, true)
    }
    requestPatchedRuntimeVariant(project, LAYER_DAMAGE_PATCHED)
}
