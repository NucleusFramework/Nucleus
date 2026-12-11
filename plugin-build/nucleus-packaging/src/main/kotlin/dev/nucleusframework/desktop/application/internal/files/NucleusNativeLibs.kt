package dev.nucleusframework.desktop.application.internal.files

import dev.nucleusframework.internal.utils.Arch
import dev.nucleusframework.internal.utils.OS
import dev.nucleusframework.packaging.InternalNucleusPackagingApi
import java.io.File
import java.util.zip.ZipFile

private const val NUCLEUS_NATIVE_LIBRARIES_DIR = "META-INF/nucleus/native-libraries/"
private const val NUCLEUS_PACKAGING_ONLY_DIR = "META-INF/nucleus/packaging-only/"

/**
 * Resource shipped by `core-runtime` once its `NativeLibraryLoader` reads
 * [NUCLEUS_NATIVE_LIBRARY_PATH]. An older runtime can only extract its libraries from the JARs,
 * so without this marker on the classpath they must stay there.
 */
internal const val NUCLEUS_BUNDLED_NATIVES_MARKER: String = "META-INF/nucleus/bundled-native-libraries"

/** System property naming the directory the packaged application's Nucleus libraries sit in. */
internal const val NUCLEUS_NATIVE_LIBRARY_PATH: String = "nucleus.native.libraryPath"

/** The `nucleus/native/<dir>/` a runtime module stores [os]/[arch]'s libraries in. */
@InternalNucleusPackagingApi
public fun nucleusNativeDir(
    os: OS,
    arch: Arch,
): String {
    val osDir =
        when (os) {
            OS.Windows -> "win32"
            OS.MacOS -> "darwin"
            OS.Linux -> "linux"
        }
    val archDir =
        when (arch) {
            Arch.X64 -> "x64"
            Arch.Arm64 -> "aarch64"
        }
    return "$osDir-$archDir"
}

/** Skiko's native library for [os]/[arch], as packed at the root of its runtime JAR. */
internal fun skikoLibraryFileName(
    os: OS,
    arch: Arch,
): String {
    val name = "skiko-${os.id}-${arch.id}"
    return when (os) {
        OS.Windows -> "$name.dll"
        OS.MacOS -> "lib$name.dylib"
        OS.Linux -> "lib$name.so"
    }
}

/**
 * Skiko's native libraries for every architecture of [os]. Only the current one is ever loaded, and
 * a runtime JAR may pack several.
 */
internal fun skikoLibraryFileNames(os: OS): Set<String> =
    Arch.entries.mapTo(mutableSetOf()) { skikoLibraryFileName(os, it) }

/**
 * Whether the GraalVM packaging copies Skiko's library next to the executable — and therefore
 * compiles the image without it: macOS always, elsewhere unless headless.
 */
internal fun shipsSkikoBesideExecutable(
    os: OS,
    headless: Boolean,
): Boolean = os == OS.MacOS || !headless

/** The entries left out of the JAR a GraalVM image of [os] is compiled from (#821). */
@InternalNucleusPackagingApi
public fun skikoEntriesDroppedFromImage(
    os: OS,
    headless: Boolean,
): Set<String> = if (shipsSkikoBesideExecutable(os, headless)) skikoLibraryFileNames(os) else emptySet()

/** Reads the central directory only, so scanning every runtime JAR stays cheap. */
internal fun File.hasZipEntry(predicate: (String) -> Boolean): Boolean =
    ZipFile(this).use { zip -> zip.entries().asSequence().any { predicate(it.name) } }

/** The JAR entries the Nucleus modules packed into this JAR declare as their JNI libraries. */
internal fun File.nucleusNativeEntries(): Set<String> = manifestLines(NUCLEUS_NATIVE_LIBRARIES_DIR)

/** The JAR entries (or `/`-ended prefixes) the Nucleus modules packed into this JAR need at packaging only. */
internal fun File.nucleusPackagingOnlyEntries(): Set<String> = manifestLines(NUCLEUS_PACKAGING_ONLY_DIR)

/** Whether [name] is one of [packagingOnly], or below one of its `/`-ended prefixes. */
internal fun isPackagingOnly(
    name: String,
    packagingOnly: Set<String>,
): Boolean = packagingOnly.any { if (it.endsWith('/')) name.startsWith(it) else name == it }

private fun File.manifestLines(dir: String): Set<String> =
    ZipFile(this).use { zip ->
        zip
            .entries()
            .asSequence()
            .filter { !it.isDirectory && it.name.startsWith(dir) }
            .flatMap { entry -> zip.getInputStream(entry).bufferedReader().use { it.readLines() } }
            .map(String::trim)
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .toSet()
    }

/**
 * Rewrites [sourceJar] to [targetJar], moving the [platformDir] libraries listed in
 * [nucleusEntries] into [libsDir] and dropping the other platforms' listed ones.
 * [droppedEntries] and [packagingOnly] entries are left out too. Every other entry is copied as is.
 *
 * @return [targetJar] followed by the extracted libraries
 */
@Suppress("LongParameterList")
internal fun unpackNucleusNativeLibs(
    sourceJar: File,
    targetJar: File,
    libsDir: File,
    platformDir: String,
    nucleusEntries: Set<String>,
    droppedEntries: Set<String> = emptySet(),
    packagingOnly: Set<String> = emptySet(),
): List<File> {
    val platformRoot = "nucleus/native/$platformDir/"
    val outputFiles = mutableListOf(targetJar)

    targetJar.parentFile.mkdirs()
    libsDir.mkdirs()
    transformJar(sourceJar, targetJar) { entry, zin, zout ->
        val name = entry.name
        when {
            name in droppedEntries -> Unit
            isPackagingOnly(name, packagingOnly) -> Unit
            entry.isDirectory || name !in nucleusEntries -> copyZipEntry(entry, zin, zout)
            name.startsWith(platformRoot) -> {
                val lib = libsDir.resolve(name.removePrefix(platformRoot))
                zin.copyTo(lib)
                outputFiles += lib
            }
            else -> Unit
        }
    }
    return outputFiles
}
