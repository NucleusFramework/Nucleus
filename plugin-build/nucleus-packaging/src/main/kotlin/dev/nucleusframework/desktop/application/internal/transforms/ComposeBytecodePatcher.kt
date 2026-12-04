package dev.nucleusframework.desktop.application.internal.transforms

import dev.nucleusframework.desktop.application.internal.files.isJarFile
import dev.nucleusframework.packaging.InternalNucleusPackagingApi
import java.io.File

/**
 * Shared artifact matching and output naming for Compose Desktop bytecode transforms
 * (`LcdTextDefault` and `LayerDamage`), used by both the Gradle artifact transforms and the CLI.
 */
@InternalNucleusPackagingApi
public object ComposeBytecodePatcher {
    internal const val UI_TEXT_ARTIFACT_PREFIX: String = "ui-text-desktop"
    internal const val UI_ARTIFACT_PREFIX: String = "ui-desktop-"
    internal const val UI_GRAPHICS_ARTIFACT_PREFIX: String = "ui-graphics-desktop-"
    internal const val LCD_JAR_SUFFIX: String = "-nucleus-lcd"
    internal const val DAMAGE_JAR_SUFFIX: String = "-nucleus-damage"

    /** Outcome of attempting a partial-redraw bytecode patch on a JAR. */
    @InternalNucleusPackagingApi
    public enum class PartialRedrawOutcome {
        /** The JAR is not a target Compose artifact (copied or skipped unchanged). */
        NOT_APPLICABLE,

        /** The JAR was patched successfully. */
        PATCHED,

        /** The JAR matched the artifact prefix, but the expected Compose methods were missing. */
        INCOMPATIBLE,
    }

    /** Returns `true` if [jar] is a `ui-text-desktop` JAR eligible for LCD text patching. */
    internal fun isLcdTextArtifact(jar: File): Boolean =
        jar.isJarFile && jar.name.startsWith(UI_TEXT_ARTIFACT_PREFIX)

    /** Returns `true` if [jar] is a `ui-desktop` JAR with an unpatched `GraphicsLayerOwnerLayer`. */
    internal fun isLayerDamageArtifact(jar: File): Boolean =
        jar.isJarFile && jar.name.startsWith(UI_ARTIFACT_PREFIX) && LayerDamageClassPatcher.hasLayerClass(jar)

    /** Returns `true` if [jar] is a `ui-graphics-desktop` JAR with an unpatched `GraphicsLayer`. */
    internal fun isGraphicsLayerArtifact(jar: File): Boolean =
        jar.isJarFile &&
            jar.name.startsWith(UI_GRAPHICS_ARTIFACT_PREFIX) &&
            GraphicsLayerHooksPatcher.hasGraphicsLayerClass(jar)

    /**
     * Patches [input] with [LcdTextClassPatcher] into the file returned by [outputFile] when [input]
     * is an eligible `ui-text-desktop` JAR, returning `true` if patched.
     */
    public fun patchLcdTextIfApplicable(
        input: File,
        requireCompanionClass: Boolean = false,
        outputFile: (suggestedName: String) -> File,
    ): Boolean {
        if (!isLcdTextArtifact(input)) return false
        if (requireCompanionClass && !LcdTextClassPatcher.hasCompanionClass(input)) return false
        val target = outputFile("${input.nameWithoutExtension}$LCD_JAR_SUFFIX.jar")
        LcdTextClassPatcher.patchJar(input, target)
        return true
    }

    /**
     * Patches [input] with [LayerDamageClassPatcher] or [GraphicsLayerHooksPatcher] into the file
     * returned by [outputFile] when [input] is an eligible Compose artifact.
     */
    public fun patchPartialRedrawIfApplicable(
        input: File,
        outputFile: (suggestedName: String) -> File,
    ): PartialRedrawOutcome {
        val suggested = "${input.nameWithoutExtension}$DAMAGE_JAR_SUFFIX.jar"
        return when {
            isLayerDamageArtifact(input) -> {
                if (LayerDamageClassPatcher.patchJar(input, outputFile(suggested))) {
                    PartialRedrawOutcome.PATCHED
                } else {
                    PartialRedrawOutcome.INCOMPATIBLE
                }
            }
            isGraphicsLayerArtifact(input) -> {
                if (GraphicsLayerHooksPatcher.patchJar(input, outputFile(suggested))) {
                    PartialRedrawOutcome.PATCHED
                } else {
                    PartialRedrawOutcome.INCOMPATIBLE
                }
            }
            else -> PartialRedrawOutcome.NOT_APPLICABLE
        }
    }
}
