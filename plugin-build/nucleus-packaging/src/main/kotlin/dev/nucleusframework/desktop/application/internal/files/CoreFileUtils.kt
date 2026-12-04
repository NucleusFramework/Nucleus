/*
 * Copyright 2020-2022 JetBrains s.r.o. and respective authors and developers.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

@file:Suppress("TooManyFunctions")

package dev.nucleusframework.desktop.application.internal.files

import dev.nucleusframework.internal.utils.OS
import dev.nucleusframework.internal.utils.currentOS
import dev.nucleusframework.packaging.InternalNucleusPackagingApi
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

private const val HASH_BUFFER_SIZE = 8192
private const val HEX_BYTE_MASK = 0xFF
private const val HEX_TWO_DIGIT_THRESHOLD = 0x10

/** Returns `<nameWithoutExtension>-<md5>.<ext>` for deterministic deduplication. */
internal fun File.mangledName(): String =
    buildString {
        append(nameWithoutExtension)
        append("-")
        append(contentHash())
        val ext = extension
        if (ext.isNotBlank()) {
            append(".$ext")
        }
    }

private const val BYTE_MASK = 0xFF

/** Computes an MD5 hex digest over this file (or recursively over files in a directory). */
internal fun File.contentHash(): String {
    val md5 = MessageDigest.getInstance("MD5")
    if (isDirectory) {
        walk()
            .filter { it.isFile }
            .sortedBy { it.relativeTo(this).path }
            .forEach { md5.digestContent(it) }
    } else {
        md5.digestContent(this)
    }
    val digest = md5.digest()
    return buildString(digest.size * 2) {
        for (byte in digest) {
            append(Integer.toHexString(BYTE_MASK and byte.toInt()))
        }
    }
}

private fun MessageDigest.digestContent(file: File) {
    file.inputStream().buffered().use { fis ->
        DigestInputStream(fis, this).use { ds ->
            ds.readAllBytes()
        }
    }
}

/** Deletes [file] recursively, clearing read-only bits first (required on Windows). */
internal fun deleteRecursivelySafe(file: File) {
    if (!file.exists() && !Files.isSymbolicLink(file.toPath())) return
    if (file.isDirectory && !Files.isSymbolicLink(file.toPath())) {
        file.listFiles()?.forEach { deleteRecursivelySafe(it) }
    }
    file.setWritable(true)
    Files.deleteIfExists(file.toPath())
}

/** Clears and recreates [dir]. */
@InternalNucleusPackagingApi
public fun cleanDir(dir: File): File {
    deleteRecursivelySafe(dir)
    dir.mkdirs()
    return dir
}

/** Copies a directory tree preserving executable flags and symlinks. */
internal fun copyTree(
    source: File,
    target: File,
) {
    val srcRoot = source.toPath()
    val dstRoot = target.toPath()
    Files.walk(srcRoot).use { stream ->
        stream.forEach { src ->
            val rel = srcRoot.relativize(src)
            val dst = dstRoot.resolve(rel)
            when {
                Files.isSymbolicLink(src) -> {
                    dst.parent?.let { Files.createDirectories(it) }
                    Files.deleteIfExists(dst)
                    Files.createSymbolicLink(dst, Files.readSymbolicLink(src))
                }
                Files.isDirectory(src) -> Files.createDirectories(dst)
                else -> {
                    dst.parent?.let { Files.createDirectories(it) }
                    Files.copy(
                        src,
                        dst,
                        StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.COPY_ATTRIBUTES,
                    )
                }
            }
        }
    }
}

/** Returns a lowercase hex SHA-256 hash of [file]. */
internal fun sha256Hex(file: File): String = file.inputStream().buffered().use { sha256Hex(it) }

/** Returns a lowercase hex SHA-256 hash of [bytes]. */
internal fun sha256Hex(bytes: ByteArray): String = toHex(MessageDigest.getInstance("SHA-256").digest(bytes))

/** Returns a lowercase hex SHA-256 hash of all remaining bytes in [input]. */
internal fun sha256Hex(input: InputStream): String {
    val md = MessageDigest.getInstance("SHA-256")
    val buf = ByteArray(HASH_BUFFER_SIZE)
    while (true) {
        val n = input.read(buf)
        if (n < 0) break
        md.update(buf, 0, n)
    }
    return toHex(md.digest())
}

private fun toHex(bytes: ByteArray): String =
    buildString(bytes.size * 2) {
        for (b in bytes) {
            val v = b.toInt() and HEX_BYTE_MASK
            if (v < HEX_TWO_DIGIT_THRESHOLD) append('0')
            append(Integer.toHexString(v).lowercase(Locale.ROOT))
        }
    }

/** Sanitizes a product or executable name for safe filesystem paths. */
@InternalNucleusPackagingApi
public fun sanitizeFileName(name: String): String =
    name.trim().replace(Regex("[^A-Za-z0-9._-]+"), "-").trim('-').ifEmpty { "app" }

/** Returns [file]'s name, or `name (n).ext` with the first free `n`, recording it in [usedNames]. */
internal fun uniqueFileName(
    file: File,
    usedNames: MutableSet<String>,
): String {
    if (usedNames.add(file.name)) return file.name
    return generateSequence(1UL) { it + 1UL }
        .map { n -> "${file.nameWithoutExtension} ($n).${file.extension}" }
        .first { usedNames.add(it) }
}

/** Normalizes a filesystem path to forward slashes for ZIP entries and config files. */
internal fun normalizeSlashes(path: String): String = path.replace('\\', '/')

/** Resolves [path] against [baseDir] unless it is already absolute. */
@InternalNucleusPackagingApi
public fun resolvePath(
    baseDir: File,
    path: String,
): File {
    val file = File(path)
    return if (file.isAbsolute) file else baseDir.resolve(path).normalize()
}

/** Streams every entry of [sourceJar] through [fn] into [targetJar]. */
internal inline fun transformJar(
    sourceJar: File,
    targetJar: File,
    fn: (entry: ZipEntry, zin: ZipInputStream, zout: ZipOutputStream) -> Unit,
) {
    ZipInputStream(FileInputStream(sourceJar).buffered()).use { zin ->
        ZipOutputStream(FileOutputStream(targetJar).buffered()).use { zout ->
            for (sourceEntry in generateSequence { zin.nextEntry }) {
                fn(sourceEntry, zin, zout)
            }
        }
    }
}

/** Copies [entry] and its payload from [from] into [to], preserving entry metadata and timestamps. */
internal fun copyZipEntry(
    entry: ZipEntry,
    from: InputStream,
    to: ZipOutputStream,
) {
    val newEntry =
        ZipEntry(entry.name)
            .apply {
                comment = entry.comment
                extra = entry.extra
            }.withTimeOf(entry)
    to.withNewEntry(newEntry) {
        from.copyTo(to)
    }
}

/**
 * Carries [source]'s last-modification time over, so rewriting a jar twice from the same input
 * produces the same bytes.
 */
internal fun ZipEntry.withTimeOf(source: ZipEntry): ZipEntry =
    apply {
        if (source.time != NO_TIME) time = source.time
    }

/** What [ZipEntry.getTime] returns for an entry whose modification time was never set. */
private const val NO_TIME = -1L

/** Writes a single [zipEntry] to this [ZipOutputStream], closing it after [fn] completes. */
internal inline fun ZipOutputStream.withNewEntry(
    zipEntry: ZipEntry,
    fn: () -> Unit,
) {
    putNextEntry(zipEntry)
    fn()
    closeEntry()
}

/** Copies this [InputStream] into [file] using a buffered output stream. */
internal fun InputStream.copyTo(file: File) {
    file.outputStream().buffered().use { os ->
        copyTo(os)
    }
}

/** Verifies this file exists and is a regular file, returning `this`. */
@InternalNucleusPackagingApi
public fun File.checkExistingFile(): File =
    apply {
        check(isFile) { "'$absolutePath' does not exist" }
    }

/** True when this is an existing file with a `.jar` extension. */
@InternalNucleusPackagingApi
public val File.isJarFile: Boolean
    get() = name.endsWith(".jar", ignoreCase = true) && isFile

/** Returns this path (optionally relative to [base]) with Windows backslashes escaped. */
@InternalNucleusPackagingApi
public fun File.normalizedPath(base: File? = null): String {
    val path = base?.let { relativeToOrNull(it)?.path } ?: absolutePath
    return when (currentOS) {
        OS.Windows -> path.replace("\\", "\\\\")
        else -> path
    }
}
