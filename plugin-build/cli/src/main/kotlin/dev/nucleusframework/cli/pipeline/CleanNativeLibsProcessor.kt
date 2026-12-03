package dev.nucleusframework.cli.pipeline

import dev.nucleusframework.cli.core.CliLogger
import dev.nucleusframework.desktop.application.internal.NativeLibArchDetector
import dev.nucleusframework.desktop.application.internal.nativeArchFor
import dev.nucleusframework.desktop.application.internal.nativeOsFor
import dev.nucleusframework.internal.utils.Arch
import dev.nucleusframework.internal.utils.OS
import java.io.File

/**
 * Strips native libraries (`.so`, `.dll`, `.dylib`, `.jnilib`) compiled for non-target OSes or
 * CPU architectures from dependency JARs by delegating to `:core`'s [NativeLibArchDetector].
 */
internal object CleanNativeLibsProcessor {
    /** Processes [jars] into [outputDir], stripping foreign binaries for [targetOs]/[targetArch]. */
    fun process(
        jars: List<File>,
        targetOs: OS,
        targetArch: Arch,
        outputDir: File,
        logger: CliLogger,
    ): List<File> {
        outputDir.mkdirs()
        val expectedOs = nativeOsFor(targetOs)
        val expectedArch = nativeArchFor(targetArch)

        var strippedTotal = 0
        val out =
            jars.map { jar ->
                val toRemove = NativeLibArchDetector.collectForeignNativeEntries(jar, expectedOs, expectedArch)
                if (toRemove.isEmpty()) {
                    jar
                } else {
                    strippedTotal += toRemove.size
                    val cleaned = outputDir.resolve(jar.name)
                    NativeLibArchDetector.copyJarWithout(jar, cleaned, toRemove)
                    cleaned
                }
            }
        if (strippedTotal > 0) {
            logger.info("Stripped $strippedTotal foreign native library entries across ${jars.size} JARs")
        }
        return out
    }
}
