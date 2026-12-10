@file:Suppress("MagicNumber")

// Ported from AndroidX Media3 1.10.1 (androidx.media3.extractor: Extractor, ExtractorInput,
// DefaultExtractorInput, ExtractorOutput, TrackOutput, SeekMap, SeekPoint, ChunkIndex,
// IndexSeekMap, PositionHolder, ExtractorUtil; androidx.media3.common.DataReader),
// Apache License 2.0.

package dev.nucleusframework.mediaplayer.demux

/** Reads bytes from a source, sequentially. */
internal fun interface DataReader {
    /**
     * Reads up to [length] bytes into [buffer] at [offset]; returns the number read, or
     * [C.RESULT_END_OF_INPUT]. Blocks until at least one byte is available.
     */
    fun read(
        buffer: ByteArray,
        offset: Int,
        length: Int,
    ): Int
}

/** What an [Extractor] reads from: a [DataReader] with a peek buffer and a position. */
@Suppress("TooManyFunctions")
internal interface ExtractorInput : DataReader {
    fun readFully(
        target: ByteArray,
        offset: Int,
        length: Int,
        allowEndOfInput: Boolean,
    ): Boolean

    fun readFully(
        target: ByteArray,
        offset: Int,
        length: Int,
    ) {
        readFully(target, offset, length, false)
    }

    fun skip(length: Int): Int

    fun skipFully(
        length: Int,
        allowEndOfInput: Boolean,
    ): Boolean

    fun skipFully(length: Int) {
        skipFully(length, false)
    }

    fun peek(
        target: ByteArray,
        offset: Int,
        length: Int,
    ): Int

    fun peekFully(
        target: ByteArray,
        offset: Int,
        length: Int,
        allowEndOfInput: Boolean,
    ): Boolean

    fun peekFully(
        target: ByteArray,
        offset: Int,
        length: Int,
    ) {
        peekFully(target, offset, length, false)
    }

    fun advancePeekPosition(
        length: Int,
        allowEndOfInput: Boolean,
    ): Boolean

    fun advancePeekPosition(length: Int) {
        advancePeekPosition(length, false)
    }

    fun resetPeekPosition()

    val peekPosition: Long

    val position: Long

    /** The input's length, or [C.LENGTH_UNSET]. */
    val length: Long

    /** Sets the position to read again from after [e] is thrown, and throws it. */
    fun setRetryPosition(
        position: Long,
        e: Throwable,
    ): Nothing
}

/** An [ExtractorInput] over a [DataReader] whose next byte is at [position]. */
@Suppress("TooManyFunctions")
internal class DefaultExtractorInput(
    private val dataReader: DataReader,
    position: Long,
    override val length: Long,
) : ExtractorInput {
    private val scratchSpace = ByteArray(SCRATCH_SPACE_SIZE)
    private var peekBuffer = ByteArray(PEEK_MIN_FREE_SPACE_AFTER_RESIZE)
    private var peekBufferPosition = 0
    private var peekBufferLength = 0

    override var position: Long = position
        private set

    override fun read(
        buffer: ByteArray,
        offset: Int,
        length: Int,
    ): Int {
        var bytesRead = readFromPeekBuffer(buffer, offset, length)
        if (bytesRead == 0) bytesRead = readFromUpstream(buffer, offset, length, 0, true)
        commitBytesRead(bytesRead)
        return bytesRead
    }

    override fun readFully(
        target: ByteArray,
        offset: Int,
        length: Int,
        allowEndOfInput: Boolean,
    ): Boolean {
        var bytesRead = readFromPeekBuffer(target, offset, length)
        while (bytesRead < length && bytesRead != C.RESULT_END_OF_INPUT) {
            bytesRead = readFromUpstream(target, offset, length, bytesRead, allowEndOfInput)
        }
        commitBytesRead(bytesRead)
        return bytesRead != C.RESULT_END_OF_INPUT
    }

    override fun skip(length: Int): Int {
        var bytesSkipped = skipFromPeekBuffer(length)
        if (bytesSkipped == 0) {
            bytesSkipped = readFromUpstream(scratchSpace, 0, minOf(length, scratchSpace.size), 0, true)
        }
        commitBytesRead(bytesSkipped)
        return bytesSkipped
    }

    override fun skipFully(
        length: Int,
        allowEndOfInput: Boolean,
    ): Boolean {
        var bytesSkipped = skipFromPeekBuffer(length)
        while (bytesSkipped < length && bytesSkipped != C.RESULT_END_OF_INPUT) {
            val minLength = minOf(length, bytesSkipped + scratchSpace.size)
            bytesSkipped = readFromUpstream(scratchSpace, -bytesSkipped, minLength, bytesSkipped, allowEndOfInput)
        }
        commitBytesRead(bytesSkipped)
        return bytesSkipped != C.RESULT_END_OF_INPUT
    }

    override fun peek(
        target: ByteArray,
        offset: Int,
        length: Int,
    ): Int {
        ensureSpaceForPeek(length)
        val remaining = peekBufferLength - peekBufferPosition
        val bytesPeeked: Int
        if (remaining == 0) {
            bytesPeeked = readFromUpstream(peekBuffer, peekBufferPosition, length, 0, true)
            if (bytesPeeked == C.RESULT_END_OF_INPUT) return C.RESULT_END_OF_INPUT
            peekBufferLength += bytesPeeked
        } else {
            bytesPeeked = minOf(length, remaining)
        }
        peekBuffer.copyInto(target, offset, peekBufferPosition, peekBufferPosition + bytesPeeked)
        peekBufferPosition += bytesPeeked
        return bytesPeeked
    }

    override fun peekFully(
        target: ByteArray,
        offset: Int,
        length: Int,
        allowEndOfInput: Boolean,
    ): Boolean {
        if (!advancePeekPosition(length, allowEndOfInput)) return false
        peekBuffer.copyInto(target, offset, peekBufferPosition - length, peekBufferPosition)
        return true
    }

    override fun advancePeekPosition(
        length: Int,
        allowEndOfInput: Boolean,
    ): Boolean {
        ensureSpaceForPeek(length)
        var bytesPeeked = peekBufferLength - peekBufferPosition
        while (bytesPeeked < length) {
            bytesPeeked = readFromUpstream(peekBuffer, peekBufferPosition, length, bytesPeeked, allowEndOfInput)
            if (bytesPeeked == C.RESULT_END_OF_INPUT) return false
            peekBufferLength = peekBufferPosition + bytesPeeked
        }
        peekBufferPosition += length
        return true
    }

    override fun resetPeekPosition() {
        peekBufferPosition = 0
    }

    override val peekPosition: Long get() = position + peekBufferPosition

    override fun setRetryPosition(
        position: Long,
        e: Throwable,
    ): Nothing {
        require(position >= 0)
        this.position = position
        throw e
    }

    private fun ensureSpaceForPeek(length: Int) {
        val requiredLength = peekBufferPosition + length
        if (requiredLength > peekBuffer.size) {
            val newCapacity =
                (peekBuffer.size * 2).coerceIn(
                    requiredLength + PEEK_MIN_FREE_SPACE_AFTER_RESIZE,
                    requiredLength + PEEK_MAX_FREE_SPACE,
                )
            peekBuffer = peekBuffer.copyOf(newCapacity)
        }
    }

    private fun skipFromPeekBuffer(length: Int): Int {
        val bytesSkipped = minOf(peekBufferLength, length)
        updatePeekBuffer(bytesSkipped)
        return bytesSkipped
    }

    private fun readFromPeekBuffer(
        target: ByteArray,
        offset: Int,
        length: Int,
    ): Int {
        if (peekBufferLength == 0) return 0
        val peekBytes = minOf(peekBufferLength, length)
        peekBuffer.copyInto(target, offset, 0, peekBytes)
        updatePeekBuffer(peekBytes)
        return peekBytes
    }

    private fun updatePeekBuffer(bytesConsumed: Int) {
        peekBufferLength -= bytesConsumed
        peekBufferPosition = 0
        var newPeekBuffer = peekBuffer
        if (peekBufferLength < peekBuffer.size - PEEK_MAX_FREE_SPACE) {
            newPeekBuffer = ByteArray(peekBufferLength + PEEK_MIN_FREE_SPACE_AFTER_RESIZE)
        }
        peekBuffer.copyInto(newPeekBuffer, 0, bytesConsumed, bytesConsumed + peekBufferLength)
        peekBuffer = newPeekBuffer
    }

    private fun readFromUpstream(
        target: ByteArray,
        offset: Int,
        length: Int,
        bytesAlreadyRead: Int,
        allowEndOfInput: Boolean,
    ): Int {
        val bytesRead = dataReader.read(target, offset + bytesAlreadyRead, length - bytesAlreadyRead)
        if (bytesRead == C.RESULT_END_OF_INPUT) {
            if (bytesAlreadyRead == 0 && allowEndOfInput) return C.RESULT_END_OF_INPUT
            throw EOFException()
        }
        return bytesAlreadyRead + bytesRead
    }

    private fun commitBytesRead(bytesRead: Int) {
        if (bytesRead != C.RESULT_END_OF_INPUT) position += bytesRead
    }

    private companion object {
        const val PEEK_MIN_FREE_SPACE_AFTER_RESIZE = 64 * 1024
        const val PEEK_MAX_FREE_SPACE = 512 * 1024
        const val SCRATCH_SPACE_SIZE = 4096
    }
}

/** Where an [Extractor] asks to be read from next ([Extractor.RESULT_SEEK]). */
internal class PositionHolder {
    var position: Long = 0
}

/** Receives the tracks and seek map an [Extractor] finds. */
internal interface ExtractorOutput {
    fun track(
        id: Int,
        type: Int,
    ): TrackOutput

    fun endTracks()

    fun seekMap(seekMap: SeekMap)

    /** The container's chapters (an addition to Media3, whose extractors skip them). */
    fun chapters(chapters: List<ContainerChapter>) {}
}

/** A chapter a container declares: [title] from [startUs] to [endUs] ([C.TIME_UNSET] when not given). */
internal class ContainerChapter(
    val title: String?,
    val startUs: Long,
    val endUs: Long,
)

/** Encryption of a sample; carried for completeness, never decrypted here. */
internal class CryptoData(
    val cryptoMode: Int,
    val encryptionKey: ByteArray,
    val encryptedBlocks: Int,
    val clearBlocks: Int,
)

/** Receives one track's format and samples. */
internal interface TrackOutput {
    fun format(format: Format)

    fun durationUs(durationUs: Long) {}

    fun sampleData(
        input: DataReader,
        length: Int,
        allowEndOfInput: Boolean,
        sampleDataPart: Int = SAMPLE_DATA_PART_MAIN,
    ): Int

    fun sampleData(
        data: ParsableByteArray,
        length: Int,
        sampleDataPart: Int = SAMPLE_DATA_PART_MAIN,
    )

    /**
     * Ends a sample: the last [size] bytes given to [sampleData], minus the [offset] bytes given
     * after it, are the sample at [timeUs].
     */
    fun sampleMetadata(
        timeUs: Long,
        flags: Int,
        size: Int,
        offset: Int,
        cryptoData: CryptoData?,
    )

    companion object {
        const val SAMPLE_DATA_PART_MAIN = 0
        const val SAMPLE_DATA_PART_ENCRYPTION = 1
        const val SAMPLE_DATA_PART_SUPPLEMENTAL = 2
    }
}

/** A track that discards everything (Media3's `DiscardingTrackOutput`). */
internal class DiscardingTrackOutput : TrackOutput {
    private val scratch = ByteArray(4096)

    override fun format(format: Format) = Unit

    override fun sampleData(
        input: DataReader,
        length: Int,
        allowEndOfInput: Boolean,
        sampleDataPart: Int,
    ): Int {
        val read = input.read(scratch, 0, minOf(scratch.size, length))
        if (read == C.RESULT_END_OF_INPUT) {
            if (allowEndOfInput) return C.RESULT_END_OF_INPUT
            throw EOFException()
        }
        return read
    }

    override fun sampleData(
        data: ParsableByteArray,
        length: Int,
        sampleDataPart: Int,
    ) = data.skipBytes(length)

    override fun sampleMetadata(
        timeUs: Long,
        flags: Int,
        size: Int,
        offset: Int,
        cryptoData: CryptoData?,
    ) = Unit
}

/** A seek position: the byte [position] to read from to reach [timeUs]. */
internal data class SeekPoint(
    val timeUs: Long,
    val position: Long,
) {
    companion object {
        val START = SeekPoint(0, 0)
    }
}

/** Maps times to byte positions. */
internal interface SeekMap {
    val isSeekable: Boolean

    /** Duration in microseconds, or [C.TIME_UNSET]. */
    val durationUs: Long

    fun getSeekPoints(timeUs: Long): SeekPoints

    /** One or two points: the second is after [first] when no point is at the time asked for. */
    data class SeekPoints(
        val first: SeekPoint,
        val second: SeekPoint = first,
    )

    /** A source that can only be read from the start. */
    open class Unseekable(
        override val durationUs: Long,
        startPosition: Long = 0,
    ) : SeekMap {
        private val startSeekPoints =
            SeekPoints(
                if (startPosition ==
                    0L
                ) {
                    SeekPoint.START
                } else {
                    SeekPoint(0, startPosition)
                },
            )

        override val isSeekable: Boolean get() = false

        override fun getSeekPoints(timeUs: Long): SeekPoints = startSeekPoints
    }
}

/** A seek map of chunks (Matroska cues). */
internal class ChunkIndex(
    val sizes: IntArray,
    val offsets: LongArray,
    val durationsUs: LongArray,
    val timesUs: LongArray,
) : SeekMap {
    val length: Int = sizes.size
    override val durationUs: Long = if (length > 0) durationsUs[length - 1] + timesUs[length - 1] else 0

    fun getChunkIndex(timeUs: Long): Int =
        DemuxUtil.binarySearchFloor(timesUs, timeUs, inclusive = true, stayInBounds = true)

    override val isSeekable: Boolean get() = true

    override fun getSeekPoints(timeUs: Long): SeekMap.SeekPoints {
        val chunkIndex = getChunkIndex(timeUs)
        val seekPoint = SeekPoint(timesUs[chunkIndex], offsets[chunkIndex])
        return if (seekPoint.timeUs >= timeUs || chunkIndex == length - 1) {
            SeekMap.SeekPoints(seekPoint)
        } else {
            SeekMap.SeekPoints(seekPoint, SeekPoint(timesUs[chunkIndex + 1], offsets[chunkIndex + 1]))
        }
    }
}

/** A seek map from a list of (time, position) points, which may grow (FLV key frames). */
internal class IndexSeekMap(
    positions: LongArray,
    timesUs: LongArray,
    override var durationUs: Long,
) : SeekMap {
    private val positions = ArrayList<Long>()
    private val timesUs = ArrayList<Long>()

    init {
        require(positions.size == timesUs.size)
        if (timesUs.isNotEmpty() && timesUs[0] > 0) {
            this.positions += 0L
            this.timesUs += 0L
        }
        this.positions += positions.toList()
        this.timesUs += timesUs.toList()
    }

    override val isSeekable: Boolean get() = timesUs.isNotEmpty()

    override fun getSeekPoints(timeUs: Long): SeekMap.SeekPoints {
        if (timesUs.isEmpty()) return SeekMap.SeekPoints(SeekPoint.START)
        val times = timesUs.toLongArray()
        val targetIndex = DemuxUtil.binarySearchFloor(times, timeUs, inclusive = true, stayInBounds = true)
        val left = SeekPoint(times[targetIndex], positions[targetIndex])
        return if (left.timeUs == timeUs || targetIndex == times.size - 1) {
            SeekMap.SeekPoints(left)
        } else {
            SeekMap.SeekPoints(left, SeekPoint(times[targetIndex + 1], positions[targetIndex + 1]))
        }
    }

    fun addSeekPoint(
        timeUs: Long,
        position: Long,
    ) {
        if (timesUs.isEmpty() && timeUs > 0) {
            positions += 0L
            timesUs += 0L
        }
        positions += position
        timesUs += timeUs
    }

    fun getTimeUs(position: Long): Long {
        if (timesUs.isEmpty()) return C.TIME_UNSET
        val index =
            DemuxUtil.binarySearchFloor(
                positions.toLongArray(),
                position,
                inclusive = true,
                stayInBounds = true,
            )
        return timesUs[index]
    }

    fun isTimeUsInIndex(
        timeUs: Long,
        minTimeBetweenPointsUs: Long,
    ): Boolean = timesUs.isNotEmpty() && timeUs - timesUs.last() < minTimeBetweenPointsUs
}

/** Extracts media samples from a container. */
internal interface Extractor {
    /** Whether [input] looks like this extractor's container; the peek position is left anywhere. */
    fun sniff(input: ExtractorInput): Boolean

    fun init(output: ExtractorOutput)

    /**
     * Reads from [input] until a sample or more was output; returns [RESULT_CONTINUE],
     * [RESULT_SEEK] (read from [seekPosition] next, on a new input) or [RESULT_END_OF_INPUT].
     */
    fun read(
        input: ExtractorInput,
        seekPosition: PositionHolder,
    ): Int

    /** The next input starts at byte [position], for the sample at [timeUs] (0, 0: the start). */
    fun seek(
        position: Long,
        timeUs: Long,
    )

    fun release() {}

    companion object {
        const val RESULT_CONTINUE = 0
        const val RESULT_SEEK = 1
        const val RESULT_END_OF_INPUT = C.RESULT_END_OF_INPUT
    }
}

/** Media3's `ExtractorUtil`. */
internal object ExtractorUtil {
    fun checkContainerInput(
        expression: Boolean,
        message: String?,
    ) {
        if (!expression) throw ParserException.createForMalformedContainer(message)
    }

    fun peekToLength(
        input: ExtractorInput,
        target: ByteArray,
        offset: Int,
        length: Int,
    ): Int {
        var total = 0
        while (total < length) {
            val peeked = input.peek(target, offset + total, length - total)
            if (peeked == C.RESULT_END_OF_INPUT) break
            total += peeked
        }
        return total
    }

    fun readFullyQuietly(
        input: ExtractorInput,
        output: ByteArray,
        offset: Int,
        length: Int,
    ): Boolean =
        try {
            input.readFully(output, offset, length)
            true
        } catch (_: EOFException) {
            false
        }

    fun skipFullyQuietly(
        input: ExtractorInput,
        length: Int,
    ): Boolean =
        try {
            input.skipFully(length)
            true
        } catch (_: EOFException) {
            false
        }

    fun peekFullyQuietly(
        input: ExtractorInput,
        output: ByteArray,
        offset: Int,
        length: Int,
        allowEndOfInput: Boolean,
    ): Boolean =
        try {
            input.peekFully(output, offset, length, allowEndOfInput)
        } catch (e: EOFException) {
            if (allowEndOfInput) false else throw e
        }
}
