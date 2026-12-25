@file:Suppress("MagicNumber") // PKWARE's signatures and field sizes

package dev.nucleusframework.document.internal

import dev.nucleusframework.document.DocumentOutput

/** A ZIP archive written in order, without dates: the same parts give the same bytes. */
internal class Zip(
    private val output: DocumentOutput,
) {
    private class Entry(
        val name: ByteArray,
        val method: Int,
        val crc: Int,
        val stored: Int,
        val size: Int,
        val offset: Long,
    )

    private val entries = ArrayList<Entry>()
    private var position = 0L

    /** Adds [part], which starts with a slash as in an OPC package, compressed. */
    fun deflated(
        part: String,
        content: Bytes,
    ) {
        // A zlib stream, without its header and checksum
        val zlib = Zlib.compress(content.data, content.size)
        add(part, DEFLATED, zlib, 2, zlib.size - 4, content.size, Crc32.of(content.data, content.size))
    }

    /** Adds [part] as it is: images are compressed already. */
    fun stored(
        part: String,
        content: ByteArray,
    ) = add(part, STORED, content, 0, content.size, content.size, Crc32.of(content, content.size))

    @Suppress("LongParameterList") // What an entry is.
    private fun add(
        part: String,
        method: Int,
        data: ByteArray,
        from: Int,
        to: Int,
        size: Int,
        crc: Int,
    ) {
        check(
            entries.size < MAX_ENTRIES && position + (to - from) < MAX_SIZE,
        ) { "The document is too large for its format" }
        val entry = Entry(part.removePrefix("/").encodeToByteArray(), method, crc, to - from, size, position)
        entries += entry
        write(
            Bytes(64)
                .le32(0x04034B50)
                .fields(entry)
                .le16(0)
                .bytes(entry.name),
        )
        output.write(data, from, to - from)
        position += to - from
    }

    fun finish() {
        val start = position
        for (entry in entries) {
            write(
                Bytes(96)
                    .le32(0x02014B50)
                    .le16(VERSION)
                    .fields(entry)
                    // No extra field, comment, disk nor attributes
                    .le16(0)
                    .le16(0)
                    .le16(0)
                    .le16(0)
                    .le32(0)
                    .le32(entry.offset.toInt())
                    .bytes(entry.name),
            )
        }
        val size = position - start
        write(
            Bytes(32)
                .le32(0x06054B50)
                .le32(0)
                .le16(entries.size)
                .le16(entries.size)
                .le32(size.toInt())
                .le32(start.toInt())
                .le16(0),
        )
    }

    /** What the local header and the directory both say. */
    private fun Bytes.fields(entry: Entry): Bytes =
        le16(VERSION)
            .le16(0)
            .le16(entry.method)
            .le16(0)
            // The first day dates can tell
            .le16(0x21)
            .le32(entry.crc)
            .le32(entry.stored)
            .le32(entry.size)
            .le16(entry.name.size)

    private fun write(bytes: Bytes) {
        output.write(bytes.data, 0, bytes.size)
        position += bytes.size
    }

    private fun Bytes.le16(value: Int): Bytes = byte(value).byte(value ushr 8)

    private fun Bytes.le32(value: Int): Bytes = le16(value).le16(value ushr 16)

    private companion object {
        const val STORED = 0
        const val DEFLATED = 8
        const val VERSION = 20
        const val MAX_ENTRIES = 0xFFFF
        const val MAX_SIZE = 0xFFFFFFFFL - (1 shl 24)
    }
}

/** The checksum of ZIP and PNG. */
internal object Crc32 {
    private val TABLE =
        IntArray(256) { n ->
            var c = n
            repeat(8) { c = if (c and 1 != 0) 0xEDB88320.toInt() xor (c ushr 1) else c ushr 1 }
            c
        }

    fun of(
        data: ByteArray,
        to: Int,
        from: Int = 0,
    ): Int {
        var crc = -1
        for (i in from until to) crc = TABLE[(crc xor data[i].toInt()) and 0xFF] xor (crc ushr 8)
        return crc.inv()
    }
}
