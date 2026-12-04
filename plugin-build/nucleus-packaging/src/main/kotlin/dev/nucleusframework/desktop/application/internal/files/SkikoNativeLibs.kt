package dev.nucleusframework.desktop.application.internal.files

import dev.nucleusframework.internal.utils.Arch
import dev.nucleusframework.internal.utils.OS
import dev.nucleusframework.internal.utils.currentArch
import dev.nucleusframework.internal.utils.currentOS
import dev.nucleusframework.packaging.InternalNucleusPackagingApi
import java.io.File

private val SKIKO_NATIVE_ENTRY = Regex("""^(lib)?skiko-(linux|macos|windows)-[a-z0-9]+\.(so|dylib|dll)$""")
private const val SKIKO_ICU_DATA = "icudtl.dat"

/**
 * Returns the Skiko native file names required at runtime for [os] / [arch].
 */
internal fun skikoNativeEntriesFor(
    os: OS = currentOS,
    arch: Arch = currentArch,
): Set<String> =
    when (os) {
        OS.MacOS -> setOf("libskiko-macos-${arch.id}.dylib")
        OS.Windows -> setOf("skiko-windows-${arch.id}.dll", SKIKO_ICU_DATA)
        OS.Linux -> setOf("libskiko-linux-${arch.id}.so")
    }

/**
 * Whether [fileName] (a jar entry's last path segment) is a Skiko native, its
 * `.sha256`, or the Windows-only ICU data, that [os] / [arch] never loads.
 * The uber jar drops them: `skiko-awt-runtime-all` carries every platform's.
 */
@InternalNucleusPackagingApi
public fun isForeignSkikoNative(
    fileName: String,
    os: OS = currentOS,
    arch: Arch = currentArch,
): Boolean {
    val name = fileName.removeSuffix(".sha256")
    if (name == SKIKO_ICU_DATA) return os != OS.Windows
    if (!SKIKO_NATIVE_ENTRY.matches(name)) return false
    val own =
        when (os) {
            OS.MacOS -> "libskiko-macos-${arch.id}.dylib"
            OS.Windows -> "skiko-windows-${arch.id}.dll"
            OS.Linux -> "libskiko-linux-${arch.id}.so"
        }
    return name != own
}

/**
 * Returns `true` if [jar] contains any Skiko native library entry (`libskiko-*.so`/`.dylib` or `skiko-*.dll`).
 */
internal fun jarContainsSkikoNative(jar: File): Boolean =
    runCatching {
        jar.hasZipEntry { entryName ->
            val fileName = entryName.substringAfterLast("/").removeSuffix(".sha256")
            SKIKO_NATIVE_ENTRY.matches(fileName) || fileName == SKIKO_ICU_DATA
        }
    }.getOrDefault(false)

/**
 * Unpacks host-platform Skiko native libraries (and their `.sha256` sidecars, plus `icudtl.dat` on Windows)
 * from [sourceJar] into [libsDir], drops foreign-platform Skiko natives, and writes the remaining entries
 * into [targetJar].
 *
 * Returns `[targetJar]` followed by every unpacked native file.
 */
internal fun unpackSkikoNatives(
    sourceJar: File,
    targetJar: File,
    libsDir: File,
    os: OS = currentOS,
    arch: Arch = currentArch,
): List<File> {
    val entriesToUnpack = skikoNativeEntriesFor(os, arch)
    val outputFiles = ArrayList<File>(entriesToUnpack.size * 2 + 1)
    outputFiles.add(targetJar)
    libsDir.mkdirs()

    transformJar(sourceJar, targetJar) { entry, zin, zout ->
        val rawFileName = entry.name.substringAfterLast("/")
        val entryFileName = rawFileName.removeSuffix(".sha256")
        if (entryFileName in entriesToUnpack) {
            val unpackedFile = libsDir.resolve(rawFileName)
            zin.copyTo(unpackedFile)
            outputFiles.add(unpackedFile)
        } else if (!SKIKO_NATIVE_ENTRY.matches(entryFileName) && entryFileName != SKIKO_ICU_DATA) {
            copyZipEntry(entry, zin, zout)
        }
    }
    return outputFiles
}
