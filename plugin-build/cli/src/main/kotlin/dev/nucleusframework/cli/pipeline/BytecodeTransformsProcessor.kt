package dev.nucleusframework.cli.pipeline

import dev.nucleusframework.cli.core.CliLogger
import dev.nucleusframework.desktop.application.internal.transforms.ComposeBytecodePatcher
import dev.nucleusframework.desktop.application.internal.transforms.ComposeBytecodePatcher.PartialRedrawOutcome
import java.io.File

/**
 * Applies Nucleus's build-time Compose Desktop bytecode transforms to resolved runtime JARs
 * by delegating to `:core`'s [ComposeBytecodePatcher].
 */
internal object BytecodeTransformsProcessor {
    /** Transforms applicable JARs into [outputDir] and returns the updated JAR list. */
    fun process(
        jars: List<File>,
        outputDir: File,
        enableLcdText: Boolean,
        enablePartialRedraw: Boolean,
        logger: CliLogger,
    ): List<File> {
        if (!enableLcdText && !enablePartialRedraw) return jars
        outputDir.mkdirs()

        return jars.map { jar ->
            var resultJar = jar
            if (enableLcdText) {
                var target: File? = null
                val patched =
                    ComposeBytecodePatcher.patchLcdTextIfApplicable(
                        resultJar,
                        requireCompanionClass = true,
                    ) { name ->
                        outputDir.resolve(name).also { target = it }
                    }
                val patchedTarget = target
                if (patched && patchedTarget != null) {
                    logger.debug("Patched Compose LCD text default in ${jar.name}")
                    resultJar = patchedTarget
                }
            }
            if (enablePartialRedraw) {
                var target: File? = null
                when (ComposeBytecodePatcher.patchPartialRedrawIfApplicable(resultJar) { name ->
                    outputDir.resolve(name).also { target = it }
                }) {
                    PartialRedrawOutcome.PATCHED -> {
                        logger.debug("Patched Compose partial redraw hooks in ${jar.name}")
                        resultJar = target ?: resultJar
                    }
                    PartialRedrawOutcome.INCOMPATIBLE ->
                        logger.warn("Nucleus partialRedraw: ${jar.name} does not match expected Compose methods")
                    PartialRedrawOutcome.NOT_APPLICABLE -> Unit
                }
            }
            resultJar
        }
    }
}
