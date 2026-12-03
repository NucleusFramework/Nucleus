package dev.nucleusframework.cli.pipeline

import dev.nucleusframework.cli.core.CliLogger
import dev.nucleusframework.cli.core.CoreBridge
import dev.nucleusframework.cli.core.HostArch
import dev.nucleusframework.cli.core.HostOs
import dev.nucleusframework.desktop.application.internal.files.NUCLEUS_BUNDLED_NATIVES_MARKER
import dev.nucleusframework.desktop.application.internal.files.NUCLEUS_NATIVE_LIBRARY_PATH
import dev.nucleusframework.desktop.application.internal.files.hasZipEntry
import dev.nucleusframework.desktop.application.internal.files.nucleusNativeDir
import dev.nucleusframework.desktop.application.internal.files.nucleusNativeEntries
import dev.nucleusframework.desktop.application.internal.files.nucleusPackagingOnlyEntries
import dev.nucleusframework.desktop.application.internal.files.unpackNucleusNativeLibs
import java.io.File

/** Result of unpacking Nucleus JNI native libraries out of runtime JARs. */
data class UnpackedNativesResult(
    val processedJars: List<File>,
    val mainJar: File,
    val nativesDir: File,
    val hasBundledMarker: Boolean,
    val extractedCount: Int,
)

/**
 * Unpacks Nucleus JNI native libraries declared under `META-INF/nucleus/native-libraries/` out of
 * dependency JARs into a loose directory (passed via `-Dnucleus.native.libraryPath=...`) and
 * removes `META-INF/nucleus/packaging-only/` entries by delegating to `:core`'s
 * [unpackNucleusNativeLibs].
 */
internal object NucleusNativeUnpacker {
    const val NATIVE_LIBRARY_PATH_PROP: String = NUCLEUS_NATIVE_LIBRARY_PATH

    /** Unpacks host-platform Nucleus JNI libraries from [jars] into [nativesDir]. */
    fun unpack(
        jars: List<File>,
        mainJar: File,
        targetOs: HostOs,
        targetArch: HostArch,
        outJarsDir: File,
        nativesDir: File,
        logger: CliLogger,
    ): UnpackedNativesResult {
        outJarsDir.mkdirs()
        nativesDir.mkdirs()
        val hasBundledMarker =
            jars.any { jar ->
                runCatching { jar.hasZipEntry { it == NUCLEUS_BUNDLED_NATIVES_MARKER } }.getOrDefault(false)
            }
        val platformDir = nucleusNativeDir(CoreBridge.toCoreOs(targetOs), CoreBridge.toCoreArch(targetArch))

        var extractedCount = 0
        var resolvedMain = mainJar
        val outJars = mutableListOf<File>()

        for (jar in jars) {
            val declaredNatives =
                if (hasBundledMarker) {
                    runCatching { jar.nucleusNativeEntries() }.getOrDefault(emptySet())
                } else {
                    emptySet()
                }
            val packagingOnly = runCatching { jar.nucleusPackagingOnlyEntries() }.getOrDefault(emptySet())
            if (declaredNatives.isEmpty() && packagingOnly.isEmpty()) {
                outJars += jar
                continue
            }

            val destJar = outJarsDir.resolve(jar.name)
            val written =
                unpackNucleusNativeLibs(
                    sourceJar = jar,
                    targetJar = destJar,
                    libsDir = nativesDir,
                    platformDir = platformDir,
                    nucleusEntries = declaredNatives,
                    packagingOnly = packagingOnly,
                )
            extractedCount += written.size - 1
            outJars += destJar
            if (jar.canonicalFile == mainJar.canonicalFile) resolvedMain = destJar
        }

        if (extractedCount > 0) {
            logger.info("Unpacked $extractedCount Nucleus JNI native libraries into ${nativesDir.name}")
        }
        return UnpackedNativesResult(
            processedJars = outJars,
            mainJar = resolvedMain,
            nativesDir = nativesDir,
            hasBundledMarker = hasBundledMarker,
            extractedCount = extractedCount,
        )
    }
}
