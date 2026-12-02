// The offsets and sizes of ISO/IEC 14496-12 boxes are the format, not tunable numbers.
@file:Suppress("MagicNumber")

package dev.nucleusframework.mediaplayer.linux

import java.io.File
import java.io.RandomAccessFile

/**
 * The presentation times of the key frames of an MP4 / QuickTime file's first video track, read
 * from its sample tables (`stss`, `stts`, `ctts`, the edit list), in milliseconds rounded up (the
 * frame containing that millisecond is the key frame).
 *
 * GStreamer's MP4 demuxer answers a key-unit seek with the key frame before the target whatever
 * snap flag it gets, so the nearest one is found here and seeked to exactly (what the Apple
 * engines do with an `AVSampleCursor`). Null for anything else: a fragmented file (no sample
 * table in its `moov`), a stream, another container; GStreamer's own key-unit seek is used then.
 */
internal object Mp4KeyFrames {
    private val EXTENSIONS = setOf("mp4", "m4v", "mov", "3gp")

    // Sample tables of real files are a few MB at most; anything larger is not worth reading.
    private const val MAX_MOOV_BYTES = 64L * 1024 * 1024

    fun of(path: String): LongArray? {
        if (!path.startsWith("/") || path.substringAfterLast('.').lowercase() !in EXTENSIONS) return null
        val file = File(path)
        if (!file.isFile) return null
        return runCatching { RandomAccessFile(file, "r").use { read(it) } }.getOrNull()
    }

    /** The key frame closest to [targetMs] (the earlier one on a tie). */
    fun nearest(
        keyFrames: LongArray,
        targetMs: Long,
    ): Long {
        var index = keyFrames.binarySearch(targetMs)
        if (index >= 0) return keyFrames[index]
        index = -index - 1
        val before = keyFrames.getOrNull(index - 1)
        val after = keyFrames.getOrNull(index)
        return when {
            before == null -> after ?: targetMs
            after == null -> before
            after - targetMs < targetMs - before -> after
            else -> before
        }
    }

    private class Box(
        val type: String,
        val start: Long,
        val end: Long,
    ) {
        val body: Long get() = start + headerSize
        var headerSize: Int = 8
    }

    private fun boxes(
        f: RandomAccessFile,
        from: Long,
        to: Long,
    ): List<Box> {
        val out = mutableListOf<Box>()
        var at = from
        while (at + 8 <= to) {
            f.seek(at)
            var size = f.readInt().toLong() and 0xFFFFFFFFL
            val type = ByteArray(4).also { f.readFully(it) }.toString(Charsets.ISO_8859_1)
            var header = 8
            if (size == 1L) {
                size = f.readLong()
                header = 16
            } else if (size == 0L) {
                size = to - at
            }
            if (size < header || at + size > to) break
            out += Box(type, at, at + size).also { it.headerSize = header }
            at += size
        }
        return out
    }

    private fun List<Box>.child(type: String): Box? = firstOrNull { it.type == type }

    private fun read(f: RandomAccessFile): LongArray? {
        val moov = boxes(f, 0, f.length()).child("moov") ?: return null
        if (moov.end - moov.start > MAX_MOOV_BYTES) return null
        val video =
            boxes(f, moov.body, moov.end).filter { it.type == "trak" }.firstOrNull { trak ->
                val mdia = boxes(f, trak.body, trak.end).child("mdia")
                val hdlr = mdia?.let { boxes(f, it.body, it.end).child("hdlr") }
                hdlr != null && handlerOf(f, hdlr) == "vide"
            } ?: return null
        val trakChildren = boxes(f, video.body, video.end)
        val mdia = trakChildren.child("mdia") ?: return null
        val mdiaChildren = boxes(f, mdia.body, mdia.end)
        val mdhd = mdiaChildren.child("mdhd") ?: return null
        f.seek(mdhd.body)
        val timescale =
            if (f.readUnsignedByte() == 1) {
                f.skipBytes(3 + 16)
                f.readInt().toLong() and 0xFFFFFFFFL
            } else {
                f.skipBytes(3 + 8)
                f.readInt().toLong() and 0xFFFFFFFFL
            }
        if (timescale <= 0) return null
        val minf = mdiaChildren.child("minf") ?: return null
        val stbl = boxes(f, minf.body, minf.end).child("stbl") ?: return null
        val tables = boxes(f, stbl.body, stbl.end)
        // Without a sync sample table every sample is a key frame: nothing to snap to.
        val stss = tables.child("stss")
        val stts = tables.child("stts")
        if (stss == null || stts == null) return null
        val keys = syncSamples(f, stss)
        val decodeTimes = decodeTimes(f, stts, keys)
        val offsets = tables.child("ctts")?.let { compositionOffsets(f, it, keys) }
        val shift = editShift(f, trakChildren.child("edts"), moov, timescale)
        return LongArray(keys.size) { i ->
            val pts = decodeTimes[i] + (offsets?.get(i) ?: 0L) - shift
            // Rounded up: the frame containing that millisecond starts there.
            ((pts.coerceAtLeast(0L) * 1000 + timescale - 1) / timescale)
        }.sortedArray()
    }

    private fun handlerOf(
        f: RandomAccessFile,
        hdlr: Box,
    ): String {
        f.seek(hdlr.body + 8)
        return ByteArray(4).also { f.readFully(it) }.toString(Charsets.ISO_8859_1)
    }

    /** 1-based sample numbers of the key frames. */
    private fun syncSamples(
        f: RandomAccessFile,
        stss: Box,
    ): LongArray {
        f.seek(stss.body + 4)
        val count = f.readInt()
        return LongArray(count) { f.readInt().toLong() and 0xFFFFFFFFL }
    }

    /** Decode time of each of [samples] (sorted, 1-based), from the time-to-sample table. */
    private fun decodeTimes(
        f: RandomAccessFile,
        stts: Box,
        samples: LongArray,
    ): LongArray {
        f.seek(stts.body + 4)
        val entries = f.readInt()
        val out = LongArray(samples.size)
        var sample = 1L
        var time = 0L
        var next = 0
        repeat(entries) {
            val count = f.readInt().toLong() and 0xFFFFFFFFL
            val delta = f.readInt().toLong() and 0xFFFFFFFFL
            while (next < samples.size && samples[next] < sample + count) {
                out[next] = time + (samples[next] - sample) * delta
                next++
            }
            sample += count
            time += count * delta
        }
        return out
    }

    /** Composition offset of each of [samples]. */
    private fun compositionOffsets(
        f: RandomAccessFile,
        ctts: Box,
        samples: LongArray,
    ): LongArray {
        f.seek(ctts.body)
        val signed = f.readUnsignedByte() == 1
        f.skipBytes(3)
        val entries = f.readInt()
        val out = LongArray(samples.size)
        var sample = 1L
        var next = 0
        repeat(entries) {
            val count = f.readInt().toLong() and 0xFFFFFFFFL
            val raw = f.readInt()
            val offset = if (signed) raw.toLong() else raw.toLong() and 0xFFFFFFFFL
            while (next < samples.size && samples[next] < sample + count) {
                out[next] = offset
                next++
            }
            sample += count
        }
        return out
    }

    /**
     * What the edit list does to the track's times, in media time units: the media time the
     * first edit starts at, less the empty edits before it (a delay at the start).
     */
    private fun editShift(
        f: RandomAccessFile,
        edts: Box?,
        moov: Box,
        timescale: Long,
    ): Long {
        val elst = edts?.let { boxes(f, it.body, it.end).child("elst") } ?: return 0L
        val movieTimescale =
            boxes(f, moov.body, moov.end).child("mvhd")?.let { mvhd ->
                f.seek(mvhd.body)
                if (f.readUnsignedByte() == 1) f.skipBytes(3 + 16) else f.skipBytes(3 + 8)
                f.readInt().toLong() and 0xFFFFFFFFL
            } ?: return 0L
        f.seek(elst.body)
        val v1 = f.readUnsignedByte() == 1
        f.skipBytes(3)
        val entries = f.readInt()
        var delay = 0L
        repeat(entries) {
            val duration = if (v1) f.readLong() else f.readInt().toLong() and 0xFFFFFFFFL
            val mediaTime = if (v1) f.readLong() else f.readInt().toLong()
            f.skipBytes(4) // rate
            if (mediaTime == -1L) {
                if (movieTimescale > 0) delay += duration * timescale / movieTimescale
            } else {
                return mediaTime - delay
            }
        }
        return -delay
    }
}
