@file:Suppress("MagicNumber")

package dev.nucleusframework.mediaplayer.demux

/**
 * A byte source read at any position: a file, or an HTTP resource fetched by range. Platform code
 * provides it; [read] blocks and may throw [IOException].
 */
internal interface RandomAccessSource {
    /** Length in bytes, or [C.LENGTH_UNSET]. */
    val length: Long

    /** Reads up to [length] bytes at [position]; returns the number read, or [C.RESULT_END_OF_INPUT]. */
    fun read(
        position: Long,
        buffer: ByteArray,
        offset: Int,
        length: Int,
    ): Int

    fun close()

    /** What the reads cost over the network (bytes, speed), or null for a local source. */
    val meter: dev.nucleusframework.mediaplayer.engine.BandwidthMeter? get() = null
}

/** A [RandomAccessSource] over a byte array (tests, small media). */
internal class ByteArraySource(
    private val bytes: ByteArray,
) : RandomAccessSource {
    override val length: Long get() = bytes.size.toLong()

    override fun read(
        position: Long,
        buffer: ByteArray,
        offset: Int,
        length: Int,
    ): Int {
        if (position >= bytes.size) return C.RESULT_END_OF_INPUT
        val n = minOf(length.toLong(), bytes.size - position).toInt()
        bytes.copyInto(buffer, offset, position.toInt(), position.toInt() + n)
        return n
    }

    override fun close() = Unit
}

/** One sample of a track: its bytes, its presentation time and its [C] buffer flags. */
internal class DemuxedSample(
    val trackId: Int,
    val timeUs: Long,
    val flags: Int,
    val data: ByteArray,
) {
    val isKeyFrame: Boolean get() = flags and C.BUFFER_FLAG_KEY_FRAME != 0
}

/** A track an extractor declared: its type ([C.TRACK_TYPE_VIDEO], …) and, once known, its format. */
internal class DemuxedTrack(
    val id: Int,
    val type: Int,
) {
    var format: Format? = null
        internal set
}

/**
 * Drives one of the ported Media3 extractors over a [RandomAccessSource]: finds the container
 * ([create] tries each extractor's sniff), then hands out samples in file order and seeks through
 * the extractor's [SeekMap]. Not thread-safe: one reader at a time.
 */
internal class Demuxer private constructor(
    private val source: RandomAccessSource,
    private val extractor: Extractor,
    /** The container's name, for messages ("Matroska", "Ogg", "FLV"). */
    val containerName: String,
) {
    private val output = Output()
    private val positionHolder = PositionHolder()
    private var input: ExtractorInput = inputAt(0)
    private var ended = false

    /** Tracks declared so far, by id. */
    val tracks: Map<Int, DemuxedTrack> get() = output.tracks

    /** Whether the extractor declared all its tracks. */
    val tracksEnded: Boolean get() = output.tracksEnded

    val seekMap: SeekMap? get() = output.seekMap

    /** The container's chapters, once read (Matroska declares them before its first cluster). */
    val chapters: List<ContainerChapter> get() = output.chapters

    init {
        extractor.init(output)
    }

    /**
     * Reads until every track has a format and the seek map is known (or the media ended); the
     * samples read meanwhile are kept for [readSample].
     */
    fun prepare(maxSamples: Int = PREPARE_MAX_SAMPLES) {
        while (!ended && output.pending.size < maxSamples) {
            val ready = output.tracksEnded && output.seekMap != null && output.tracks.values.all { it.format != null }
            if (ready) return
            step()
        }
    }

    /** The next sample in file order, or null at the end of the media. */
    fun readSample(): DemuxedSample? {
        while (output.pending.isEmpty() && !ended) step()
        return output.pending.removeFirstOrNull()
    }

    /**
     * Moves to the seek point at or before [timeUs] (the start of the media when the source is not
     * seekable); returns the time of the point the next samples start from.
     */
    fun seekTo(timeUs: Long): Long {
        output.pending.clear()
        output.discardPartial()
        ended = false
        val map = output.seekMap
        val point = if (map != null && map.isSeekable) map.getSeekPoints(timeUs).first else SeekPoint.START
        extractor.seek(point.position, point.timeUs)
        input = inputAt(point.position)
        return point.timeUs
    }

    /** The byte position [seekTo] ([timeUs]) reads from first. */
    fun seekPosition(timeUs: Long): Long {
        val map = output.seekMap
        return if (map != null && map.isSeekable) map.getSeekPoints(timeUs).first.position else 0
    }

    fun release() {
        extractor.release()
        source.close()
    }

    private fun step() {
        when (extractor.read(input, positionHolder)) {
            Extractor.RESULT_CONTINUE -> Unit
            Extractor.RESULT_SEEK -> input = inputAt(positionHolder.position)
            else -> ended = true
        }
    }

    private fun inputAt(position: Long): ExtractorInput {
        var cursor = position
        val reader =
            DataReader { buffer, offset, length ->
                val n = source.read(cursor, buffer, offset, length)
                if (n > 0) cursor += n
                n
            }
        return DefaultExtractorInput(reader, position, source.length)
    }

    /** Collects the extractor's tracks and turns its byte stream + metadata into samples. */
    private class Output : ExtractorOutput {
        val tracks = LinkedHashMap<Int, DemuxedTrack>()
        private val outputs = HashMap<Int, CollectingTrackOutput>()
        val pending = ArrayDeque<DemuxedSample>()
        var tracksEnded = false
        var seekMap: SeekMap? = null
        var chapters: List<ContainerChapter> = emptyList()

        override fun chapters(chapters: List<ContainerChapter>) {
            this.chapters = chapters
        }

        override fun track(
            id: Int,
            type: Int,
        ): TrackOutput =
            outputs.getOrPut(id) {
                val track = DemuxedTrack(id, type)
                tracks[id] = track
                CollectingTrackOutput(track, pending)
            }

        override fun endTracks() {
            tracksEnded = true
        }

        override fun seekMap(seekMap: SeekMap) {
            this.seekMap = seekMap
        }

        fun discardPartial() = outputs.values.forEach { it.discardPartial() }
    }

    companion object {
        private const val PREPARE_MAX_SAMPLES = 2_000

        /**
         * The demuxer of the first extractor of [extractors] (name to factory) that recognises
         * [source], or null when none does. [extractors] defaults to every ported container.
         */
        fun create(
            source: RandomAccessSource,
            extractors: List<Pair<String, () -> Extractor>> = DemuxerFormats.all,
        ): Demuxer? {
            for ((name, factory) in extractors) {
                val extractor = factory()
                val recognised =
                    try {
                        extractor.sniff(DefaultExtractorInput(sourceReader(source), 0, source.length))
                    } catch (_: EOFException) {
                        false
                    }
                if (recognised) return Demuxer(source, extractor, name)
                extractor.release()
            }
            return null
        }

        private fun sourceReader(source: RandomAccessSource): DataReader {
            var cursor = 0L
            return DataReader { buffer, offset, length ->
                val n = source.read(cursor, buffer, offset, length)
                if (n > 0) cursor += n
                n
            }
        }
    }
}

/** A [TrackOutput] that cuts the bytes it receives into [DemuxedSample]s. */
internal class CollectingTrackOutput(
    private val track: DemuxedTrack,
    private val sink: ArrayDeque<DemuxedSample>,
) : TrackOutput {
    private var buffer = ByteArray(INITIAL_CAPACITY)
    private var size = 0

    override fun format(format: Format) {
        track.format = format
    }

    override fun sampleData(
        input: DataReader,
        length: Int,
        allowEndOfInput: Boolean,
        sampleDataPart: Int,
    ): Int {
        ensure(size + length)
        val read = input.read(buffer, size, length)
        if (read == C.RESULT_END_OF_INPUT) {
            if (allowEndOfInput) return C.RESULT_END_OF_INPUT
            throw EOFException()
        }
        size += read
        return read
    }

    override fun sampleData(
        data: ParsableByteArray,
        length: Int,
        sampleDataPart: Int,
    ) {
        ensure(size + length)
        data.readBytes(buffer, size, length)
        size += length
    }

    override fun sampleMetadata(
        timeUs: Long,
        flags: Int,
        size: Int,
        offset: Int,
        cryptoData: CryptoData?,
    ) {
        val end = this.size - offset
        val start = end - size
        if (start < 0) {
            // Bytes from before a seek: the sample is incomplete.
            discardPartial()
            return
        }
        var bytes = buffer.copyOfRange(start, end)
        if (flags and C.BUFFER_FLAG_HAS_SUPPLEMENTAL_DATA != 0 && bytes.size >= 4) {
            // [main size (4 bytes, big endian)][main][supplemental]: keep the main data only.
            val mainSize =
                ((bytes[0].toInt() and 0xFF) shl 24) or ((bytes[1].toInt() and 0xFF) shl 16) or
                    ((bytes[2].toInt() and 0xFF) shl 8) or (bytes[3].toInt() and 0xFF)
            if (mainSize in 0..bytes.size - 4) bytes = bytes.copyOfRange(4, 4 + mainSize)
        }
        // Keep the offset bytes that already belong to the next sample.
        buffer.copyInto(buffer, 0, end, this.size)
        this.size = offset
        sink.addLast(
            DemuxedSample(track.id, timeUs, flags and C.BUFFER_FLAG_HAS_SUPPLEMENTAL_DATA.inv(), bytes),
        )
    }

    fun discardPartial() {
        size = 0
    }

    private fun ensure(capacity: Int) {
        if (capacity > buffer.size) buffer = buffer.copyOf(maxOf(capacity, buffer.size * 2))
    }

    private companion object {
        const val INITIAL_CAPACITY = 64 * 1024
    }
}
