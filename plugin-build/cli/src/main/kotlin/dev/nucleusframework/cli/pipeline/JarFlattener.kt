package dev.nucleusframework.cli.pipeline

import dev.nucleusframework.cli.core.CliLogger
import dev.nucleusframework.desktop.application.internal.files.CoreJarFlattenOptions
import dev.nucleusframework.desktop.application.internal.files.CoreJarFlattener
import java.io.File

/**
 * Merges multiple runtime JARs into a single self-contained uber JAR (used for `uber-jar`,
 * `nucleusOptimization.singleJar`, and GraalVM compilation) via `:core`'s [CoreJarFlattener].
 */
internal object JarFlattener {
    private const val BYTES_PER_KIB = 1024L

    /** Flattens [jars] into [outputJar] with `Main-Class` set to [mainClass]. */
    fun flatten(
        jars: List<File>,
        outputJar: File,
        mainClass: String,
        logger: CliLogger,
        dropEntries: Set<String> = emptySet(),
    ): File {
        CoreJarFlattener.flatten(
            jars = jars,
            outputJar = outputJar,
            options =
                CoreJarFlattenOptions(
                    mainClass = mainClass,
                    dropEntries = dropEntries,
                    stripSignatures = true,
                    stripModuleInfo = true,
                    preserveManifest = false,
                    deduplicateServices = true,
                    preserveTimestamps = false,
                ),
        )
        logger.info("Flattened ${jars.size} JARs into ${outputJar.name} (${outputJar.length() / BYTES_PER_KIB} KiB)")
        return outputJar
    }
}
