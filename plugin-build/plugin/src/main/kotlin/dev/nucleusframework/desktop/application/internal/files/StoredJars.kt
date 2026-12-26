package dev.nucleusframework.desktop.application.internal.files

import java.io.File
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * Whether every entry of this archive is already `STORED` (no compression), read from the central
 * directory only.
 */
internal fun File.isStoredJar(): Boolean =
    ZipFile(this).use { zip ->
        zip.entries().asSequence().all { it.method == ZipEntry.STORED }
    }

/**
 * Rewrites [source] into [target] with every entry `STORED`: same entries, same order, same
 * content, timestamps, extra fields and comments, only without deflate.
 *
 * A JAR is a ZIP whose entries are deflated one by one. The installer formats compress the whole
 * app image again (xz for deb / rpm / AppImage, LZMA for NSIS…), and a second compressor finds
 * almost nothing left in deflated data: on the Lab, a 42 MB ProGuard JAR took 37.5 MB in xz, while
 * the same JAR stored took 15.4 MB, because xz then sees every class file in the clear and its
 * window spans many of them. The installed JAR is larger, the download much smaller.
 *
 * The output depends on [source]'s bytes alone, so rewriting the same JAR twice yields the same
 * archive: a differential update keeps reusing its blocks. JAR signatures stay valid, since they
 * cover entry contents, not how they are compressed.
 */
internal fun storeJarUncompressed(
    source: File,
    target: File,
) {
    ZipFile(source).use { zip ->
        ZipOutputStream(target.outputStream().buffered()).use { out ->
            out.setMethod(ZipOutputStream.STORED)
            zip.comment?.let { out.setComment(it) }
            zip.writeStoredEntriesTo(out)
        }
    }
}

/** Writes every entry of this archive into [out], stored, in central-directory order. */
private fun ZipFile.writeStoredEntriesTo(out: ZipOutputStream) {
    for (entry in entries()) {
        val bytes = if (entry.isDirectory) ByteArray(0) else getInputStream(entry).use { it.readBytes() }
        out.withNewEntry(storedCopyOf(entry, bytes)) { out.write(bytes) }
    }
}

/** A `STORED` entry for [bytes], carrying [source]'s name, comment, extra fields and time. */
private fun storedCopyOf(
    source: ZipEntry,
    bytes: ByteArray,
): ZipEntry =
    ZipEntry(source.name)
        .apply {
            method = ZipEntry.STORED
            size = bytes.size.toLong()
            compressedSize = bytes.size.toLong()
            crc = CRC32().apply { update(bytes) }.value
            comment = source.comment
            extra = source.extra
        }.withTimeOf(source)

/**
 * Copies JARs through [delegate], then stores them uncompressed (see [storeJarUncompressed]).
 * Other files, and JARs already fully stored, are left exactly as [delegate] wrote them.
 */
internal class StoredJarFileCopyingProcessor(
    private val delegate: FileCopyingProcessor,
) : FileCopyingProcessor {
    override fun copy(
        source: File,
        target: File,
    ) {
        delegate.copy(source, target)
        if (!target.isJarFile || target.isStoredJar()) return
        val tmp = File(target.parentFile, "${target.name}.stored.tmp")
        try {
            storeJarUncompressed(target, tmp)
            check(target.delete() && tmp.renameTo(target)) { "Could not replace $target with its stored copy" }
        } finally {
            tmp.delete()
        }
    }
}
