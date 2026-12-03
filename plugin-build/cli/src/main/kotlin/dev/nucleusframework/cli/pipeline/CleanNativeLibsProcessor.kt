package dev.nucleusframework.cli.pipeline

import dev.nucleusframework.cli.core.CliLogger
import dev.nucleusframework.cli.core.HostArch
import dev.nucleusframework.cli.core.HostOs
import dev.nucleusframework.desktop.application.internal.NativeLibArchDetector
import dev.nucleusframework.desktop.application.internal.NativeLibArchDetector.NativeArch
import dev.nucleusframework.desktop.application.internal.NativeLibArchDetector.NativeOs
import java.io.File

/**
 * Strips native libraries (`.so`, `.dll`, `.dylib`, `.jnilib`) compiled for non-target OSes or
 * CPU architectures from dependency JARs by delegating to `:core`'s [NativeLibArchDetector].
 */
internal object CleanNativeLibsProcessor {
    /** Processes [jars] into [outputDir], stripping foreign binaries for [targetOs]/[targetArch]. */
    fun process(
        jars: List<File>,
        targetOs: HostOs,
        targetArch: HostArch,
        outputDir: File,
        logger: CliLogger,
    ): List<File> {
        outputDir.mkdirs()
        val expectedOs =
            when (targetOs) {
                HostOs.Linux -> NativeOs.LINUX
                HostOs.MacOS -> NativeOs.MACOS
                HostOs.Windows -> NativeOs.WINDOWS
            }
        val expectedArch =
            when (targetArch) {
                HostArch.X64 -> NativeArch.X64
                HostArch.Arm64 -> NativeArch.ARM64
            }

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
