package dev.nucleusframework.cli.pipeline

import dev.nucleusframework.cli.core.CliLogger
import dev.nucleusframework.desktop.application.internal.transforms.GraphicsLayerHooksPatcher
import dev.nucleusframework.desktop.application.internal.transforms.LayerDamageClassPatcher
import dev.nucleusframework.desktop.application.internal.transforms.LcdTextClassPatcher
import java.io.File

/**
 * Applies Nucleus's build-time Compose Desktop bytecode transforms to resolved runtime JARs
 * by delegating to `:core`'s [LcdTextClassPatcher], [LayerDamageClassPatcher], and
 * [GraphicsLayerHooksPatcher].
 */
internal object BytecodeTransformsProcessor {
    private const val UI_TEXT_PREFIX = "ui-text-desktop"
    private const val UI_DESKTOP_PREFIX = "ui-desktop-"
    private const val UI_GRAPHICS_PREFIX = "ui-graphics-desktop-"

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
            if (!jar.isFile || !jar.extension.equals("jar", ignoreCase = true)) return@map jar
            when {
                enableLcdText && jar.name.startsWith(UI_TEXT_PREFIX) && LcdTextClassPatcher.hasCompanionClass(jar) -> {
                    val out = outputDir.resolve("${jar.nameWithoutExtension}-nucleus-lcd.jar")
                    LcdTextClassPatcher.patchJar(jar, out)
                    logger.debug("Patched Compose LCD text default in ${jar.name}")
                    out
                }
                enablePartialRedraw &&
                    jar.name.startsWith(UI_DESKTOP_PREFIX) &&
                    LayerDamageClassPatcher.hasLayerClass(jar) -> {
                    val out = outputDir.resolve("${jar.nameWithoutExtension}-nucleus-damage.jar")
                    if (LayerDamageClassPatcher.patchJar(jar, out)) {
                        logger.debug("Patched Compose LayerDamage counter in ${jar.name}")
                        out
                    } else {
                        logger.warn("Nucleus partialRedraw: ${jar.name} does not match expected Compose layer methods")
                        jar
                    }
                }
                enablePartialRedraw &&
                    jar.name.startsWith(UI_GRAPHICS_PREFIX) &&
                    GraphicsLayerHooksPatcher.hasGraphicsLayerClass(jar) -> {
                    val out = outputDir.resolve("${jar.nameWithoutExtension}-nucleus-damage.jar")
                    if (GraphicsLayerHooksPatcher.patchJar(jar, out)) {
                        logger.debug("Patched Compose GraphicsLayer hooks in ${jar.name}")
                        out
                    } else {
                        logger.warn("Nucleus partialRedraw: ${jar.name} does not match expected GraphicsLayer methods")
                        jar
                    }
                }
                else -> jar
            }
        }
    }
}
