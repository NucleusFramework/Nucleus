package dev.nucleusframework.cli.pipeline

import dev.nucleusframework.cli.core.CliLogger
import dev.nucleusframework.cli.core.HostArch
import dev.nucleusframework.cli.core.HostOs
import dev.nucleusframework.cli.core.OsUtils
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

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
 * removes `META-INF/nucleus/packaging-only/` entries from shipped JARs (exact parity with
 * `nucleusNativeLibs.kt` in `plugin-build/plugin`).
 */
internal object NucleusNativeUnpacker {
    private const val NATIVE_LIBRARIES_DIR = "META-INF/nucleus/native-libraries/"
    private const val PACKAGING_ONLY_DIR = "META-INF/nucleus/packaging-only/"
    private const val BUNDLED_NATIVES_MARKER = "META-INF/nucleus/bundled-native-libraries"
    const val NATIVE_LIBRARY_PATH_PROP = "nucleus.native.libraryPath"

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
        val hasBundledMarker = jars.any { hasZipEntry(it, BUNDLED_NATIVES_MARKER) }
        val platformPrefix = "nucleus/native/${OsUtils.nucleusNativeDir(targetOs, targetArch)}/"

        var extractedCount = 0
        var resolvedMain = mainJar
        val outJars = mutableListOf<File>()

        for (jar in jars) {
            val declaredNatives = if (hasBundledMarker) readManifestLines(jar, NATIVE_LIBRARIES_DIR) else emptySet()
            val packagingOnly = readManifestLines(jar, PACKAGING_ONLY_DIR)
            if (declaredNatives.isEmpty() && packagingOnly.isEmpty()) {
                outJars += jar
                continue
            }

            val destJar = outJarsDir.resolve(jar.name)
            extractedCount +=
                unpackSingleJar(jar, destJar, declaredNatives, packagingOnly, platformPrefix, nativesDir)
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

    private fun unpackSingleJar(
        jar: File,
        destJar: File,
        declaredNatives: Set<String>,
        packagingOnly: Set<String>,
        platformPrefix: String,
        nativesDir: File,
    ): Int {
        var extracted = 0
        ZipInputStream(BufferedInputStream(jar.inputStream())).use { zis ->
            ZipOutputStream(BufferedOutputStream(FileOutputStream(destJar))).use { zos ->
                var entry = zis.nextEntry
                while (entry != null) {
                    if (handleJarEntry(entry, zis, zos, declaredNatives, packagingOnly, platformPrefix, nativesDir)) {
                        extracted++
                    }
                    entry = zis.nextEntry
                }
            }
        }
        return extracted
    }

    private fun handleJarEntry(
        entry: ZipEntry,
        zis: ZipInputStream,
        zos: ZipOutputStream,
        declaredNatives: Set<String>,
        packagingOnly: Set<String>,
        platformPrefix: String,
        nativesDir: File,
    ): Boolean {
        val name = entry.name
        val isPackOnly = packagingOnly.any { if (it.endsWith('/')) name.startsWith(it) else name == it }
        if (isPackOnly) return false
        if (!entry.isDirectory && name in declaredNatives) {
            if (name.startsWith(platformPrefix)) {
                val libFile = nativesDir.resolve(name.substringAfterLast('/'))
                libFile.outputStream().buffered().use { zis.copyTo(it) }
                return true
            }
            return false
        }
        zos.putNextEntry(ZipEntry(name).apply { time = entry.time })
        if (!entry.isDirectory) zis.copyTo(zos)
        zos.closeEntry()
        return false
    }

    private fun hasZipEntry(
        jar: File,
        entryName: String,
    ): Boolean =
        runCatching {
            ZipFile(jar).use { it.getEntry(entryName) != null }
        }.getOrDefault(false)

    private fun readManifestLines(
        jar: File,
        dirPrefix: String,
    ): Set<String> =
        runCatching {
            ZipFile(jar).use { zip ->
                zip
                    .entries()
                    .asSequence()
                    .filter { !it.isDirectory && it.name.startsWith(dirPrefix) }
                    .flatMap { entry ->
                        zip.getInputStream(entry).bufferedReader(Charsets.UTF_8).use { it.readLines() }
                    }.map(String::trim)
                    .filter { it.isNotEmpty() && !it.startsWith("#") }
                    .toSet()
            }
        }.getOrDefault(emptySet())
}
