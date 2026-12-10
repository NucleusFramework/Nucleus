// Ported from AndroidX Media3 1.10.1 (androidx.media3.extractor.mkv.MatroskaExtractor), Apache License 2.0.
// Left out: encryption / DRM (an encrypted track fails with an unsupported-feature ParserException),
// Dolby Vision configuration, the TrueHD sample rechunker, DTS / DTS-HD sample analysis, thumbnail
// metadata, subtitle transcoding (raw subtitle samples are emitted, as with Media3's
// FLAG_EMIT_RAW_SUBTITLE_DATA), colour / HDR information, projection private data, and the
// track-aware seek map (a plain ChunkIndex of the primary seek track's cues is emitted).
package dev.nucleusframework.mediaplayer.demux.mkv

import dev.nucleusframework.mediaplayer.demux.AvcConfig
import dev.nucleusframework.mediaplayer.demux.C
import dev.nucleusframework.mediaplayer.demux.ChunkIndex
import dev.nucleusframework.mediaplayer.demux.CodecSpecificDataUtil
import dev.nucleusframework.mediaplayer.demux.ContainerChapter
import dev.nucleusframework.mediaplayer.demux.DemuxUtil
import dev.nucleusframework.mediaplayer.demux.Extractor
import dev.nucleusframework.mediaplayer.demux.ExtractorInput
import dev.nucleusframework.mediaplayer.demux.ExtractorOutput
import dev.nucleusframework.mediaplayer.demux.Format
import dev.nucleusframework.mediaplayer.demux.HevcConfig
import dev.nucleusframework.mediaplayer.demux.MimeTypes
import dev.nucleusframework.mediaplayer.demux.ParsableByteArray
import dev.nucleusframework.mediaplayer.demux.ParserException
import dev.nucleusframework.mediaplayer.demux.PositionHolder
import dev.nucleusframework.mediaplayer.demux.SeekMap
import dev.nucleusframework.mediaplayer.demux.TrackOutput
import dev.nucleusframework.mediaplayer.util.TaggedLogger

private val logger = TaggedLogger("MatroskaExtractor")

/** Extracts data from the Matroska and WebM container formats. */
@Suppress(
    "LargeClass",
    "TooManyFunctions",
    "MagicNumber",
    "CyclomaticComplexMethod",
    "LongMethod",
    "ComplexCondition",
    "NestedBlockDepth",
    "ThrowsCount",
)
internal class MatroskaExtractor(
    flags: Int = 0,
) : Extractor {
    private val reader: EbmlReader = DefaultEbmlReader()
    private val varintReader = VarintReader()
    private val tracks = HashMap<Int, Track>()
    private val seekForCuesEnabled = (flags and FLAG_DISABLE_SEEK_FOR_CUES) == 0

    // Temporary arrays.
    private val nalStartCode = ParsableByteArray(CodecSpecificDataUtil.NAL_START_CODE)
    private val nalLength = ParsableByteArray(4)
    private val scratch = ParsableByteArray(4)
    private val vorbisNumPageSamples = ParsableByteArray(byteArrayOf(-1, -1, -1, -1))
    private val seekEntryIdBytes = ParsableByteArray(4)
    private val sampleStrippedBytes = ParsableByteArray()
    private val subtitleSample = ParsableByteArray()
    private val supplementalData = ParsableByteArray()

    private var segmentContentSize = 0L
    private var segmentContentPosition = C.INDEX_UNSET.toLong()
    private var timecodeScale = C.TIME_UNSET
    private var durationTimecode = C.TIME_UNSET
    private var durationUs = C.TIME_UNSET
    private var isWebm = false
    private var pendingEndTracks = true

    // The track corresponding to the current TrackEntry element, or null.
    private var currentTrack: Track? = null

    // Whether a seek map has been sent to the output.
    private var sentSeekMap = false

    // Master seek entry related elements.
    private var seekEntryId = 0
    private var seekEntryPosition = 0L

    // Cue related elements.
    private val perTrackCues = HashMap<Int, MutableList<CuePointData>>()
    private var inCuesElement = false
    private var currentCueTimeUs = C.TIME_UNSET
    private var currentCueTrackNumber = C.INDEX_UNSET
    private var currentCueClusterPosition = C.INDEX_UNSET.toLong()
    private var currentCueRelativePosition = C.INDEX_UNSET.toLong()
    private var primarySeekTrackNumber = C.INDEX_UNSET
    private var seekForCues = false
    private var cuesContentPosition = C.INDEX_UNSET.toLong()
    private var seekPositionAfterBuildingCues = C.INDEX_UNSET.toLong()
    private var clusterTimecodeUs = C.TIME_UNSET

    // Reading state.
    private var haveOutputSample = false

    // Block reading state.
    private var blockState = BLOCK_STATE_START
    private var blockTimeUs = 0L
    private var blockDurationUs = 0L
    private var blockSampleIndex = 0
    private var blockSampleCount = 0
    private var blockSampleSizes = IntArray(1)
    private var blockTrackNumber = 0
    private var blockTrackNumberLength = 0
    private var blockFlags = 0
    private var blockAdditionalId = 0
    private var blockHasReferenceBlock = false
    private var blockGroupDiscardPaddingNs = 0L

    // Sample writing state.
    private var sampleBytesRead = 0
    private var sampleBytesWritten = 0
    private var sampleCurrentNalBytesRemaining = 0
    private var sampleEncodingHandled = false

    // Extractor outputs.
    private var extractorOutput: ExtractorOutput? = null

    // Chapters (not in Media3): the default edition's top-level atoms, else the first edition's.
    private var chaptersSent = false
    private val editions = ArrayList<Edition>()
    private var currentEdition: Edition? = null
    private var chapterDepth = 0
    private var currentChapter: ChapterAtom? = null
    private var inChapterDisplay = false

    private class Edition {
        var isDefault = false
        val atoms = ArrayList<ChapterAtom>()
    }

    private class ChapterAtom {
        var startNs = C.TIME_UNSET
        var endNs = C.TIME_UNSET
        var hidden = false
        var enabled = true
        var title: String? = null
        var titleIsFirst = true
    }

    init {
        reader.init(InnerEbmlProcessor())
    }

    override fun sniff(input: ExtractorInput): Boolean = Sniffer().sniff(input)

    override fun init(output: ExtractorOutput) {
        extractorOutput = output
    }

    override fun seek(
        position: Long,
        timeUs: Long,
    ) {
        clusterTimecodeUs = C.TIME_UNSET
        blockState = BLOCK_STATE_START
        reader.reset()
        varintReader.reset()
        resetWriteSampleData()
        inCuesElement = false
        currentCueTimeUs = C.TIME_UNSET
        currentCueTrackNumber = C.INDEX_UNSET
        currentCueClusterPosition = C.INDEX_UNSET.toLong()
        currentCueRelativePosition = C.INDEX_UNSET.toLong()
        // To prevent creating duplicate cue points on a re-parse, clear any existing cue data if the
        // seek map has not yet been sent. Once sent, the cue data is considered final, and subsequent
        // Cues elements will be ignored by the parsing logic.
        if (!sentSeekMap) {
            perTrackCues.clear()
        }
        // Track.reset() only reset the TrueHD rechunker, which is not ported.
    }

    override fun release() {
        // Do nothing
    }

    override fun read(
        input: ExtractorInput,
        seekPosition: PositionHolder,
    ): Int {
        haveOutputSample = false
        var continueReading = true
        while (continueReading && !haveOutputSample) {
            continueReading = reader.read(input)
            if (continueReading && maybeSeekForCues(seekPosition, input.position)) {
                return Extractor.RESULT_SEEK
            }
        }
        if (!continueReading) {
            for (track in sortedTracks()) {
                track.requireOutput()
                // Track.outputPendingSampleMetadata() only flushed the TrueHD rechunker.
            }
            return Extractor.RESULT_END_OF_INPUT
        }
        return Extractor.RESULT_CONTINUE
    }

    /** The tracks in the order of their numbers, as Media3's SparseArray iterates them. */
    private fun sortedTracks(): List<Track> = tracks.keys.sorted().map { tracks.getValue(it) }

    /** Maps an element ID to a corresponding type. See [EbmlProcessor.getElementType]. */
    private fun getElementType(id: Int): Int =
        when (id) {
            ID_EBML, ID_SEGMENT, ID_SEEK_HEAD, ID_SEEK, ID_SEGMENT_INFO, ID_CLUSTER, ID_TRACKS,
            ID_TRACK_ENTRY, ID_AUDIO, ID_VIDEO, ID_CONTENT_ENCODINGS, ID_CONTENT_ENCODING,
            ID_CONTENT_COMPRESSION, ID_CONTENT_ENCRYPTION, ID_CUES, ID_CUE_POINT, ID_CUE_TRACK_POSITIONS,
            ID_BLOCK_GROUP, ID_BLOCK_ADDITIONS, ID_BLOCK_MORE, ID_PROJECTION,
            ID_CHAPTERS, ID_EDITION_ENTRY, ID_CHAPTER_ATOM, ID_CHAPTER_DISPLAY,
            -> EbmlProcessor.ELEMENT_TYPE_MASTER
            ID_EBML_READ_VERSION, ID_DOC_TYPE_READ_VERSION, ID_SEEK_POSITION, ID_TIMECODE_SCALE,
            ID_TIME_CODE, ID_BLOCK_DURATION, ID_PIXEL_WIDTH, ID_PIXEL_HEIGHT, ID_DISPLAY_WIDTH,
            ID_DISPLAY_HEIGHT, ID_DISPLAY_UNIT, ID_TRACK_NUMBER, ID_TRACK_TYPE, ID_FLAG_DEFAULT,
            ID_FLAG_FORCED, ID_DEFAULT_DURATION, ID_MAX_BLOCK_ADDITION_ID, ID_CODEC_DELAY,
            ID_SEEK_PRE_ROLL, ID_DISCARD_PADDING, ID_CHANNELS, ID_AUDIO_BIT_DEPTH,
            ID_CONTENT_ENCODING_ORDER, ID_CONTENT_ENCODING_SCOPE, ID_CONTENT_COMPRESSION_ALGORITHM,
            ID_CUE_TIME, ID_CUE_CLUSTER_POSITION, ID_CUE_RELATIVE_POSITION, ID_CUE_TRACK,
            ID_REFERENCE_BLOCK, ID_STEREO_MODE, ID_PROJECTION_TYPE, ID_BLOCK_ADD_ID,
            ID_EDITION_FLAG_DEFAULT, ID_CHAPTER_TIME_START, ID_CHAPTER_TIME_END,
            ID_CHAPTER_FLAG_HIDDEN, ID_CHAPTER_FLAG_ENABLED,
            -> EbmlProcessor.ELEMENT_TYPE_UNSIGNED_INT
            ID_DOC_TYPE, ID_NAME, ID_CODEC_ID, ID_LANGUAGE, ID_CHAP_STRING -> EbmlProcessor.ELEMENT_TYPE_STRING
            ID_SEEK_ID, ID_CONTENT_COMPRESSION_SETTINGS, ID_SIMPLE_BLOCK, ID_BLOCK, ID_CODEC_PRIVATE,
            ID_BLOCK_ADDITIONAL,
            -> EbmlProcessor.ELEMENT_TYPE_BINARY
            ID_DURATION, ID_SAMPLING_FREQUENCY, ID_PROJECTION_POSE_YAW, ID_PROJECTION_POSE_PITCH,
            ID_PROJECTION_POSE_ROLL,
            -> EbmlProcessor.ELEMENT_TYPE_FLOAT
            else -> EbmlProcessor.ELEMENT_TYPE_UNKNOWN
        }

    /** Whether [id] is that of a level 1 element. See [EbmlProcessor.isLevel1Element]. */
    private fun isLevel1Element(id: Int): Boolean =
        id == ID_SEGMENT_INFO || id == ID_CLUSTER || id == ID_CUES || id == ID_TRACKS || id == ID_CHAPTERS

    /** Called when the start of a master element is encountered. */
    private fun startMasterElement(
        id: Int,
        contentPosition: Long,
        contentSize: Long,
    ) {
        val extractorOutput = checkNotNull(extractorOutput)
        when (id) {
            ID_SEGMENT -> {
                if (segmentContentPosition != C.INDEX_UNSET.toLong() && segmentContentPosition != contentPosition) {
                    throw ParserException.createForMalformedContainer("Multiple Segment elements not supported")
                }
                segmentContentPosition = contentPosition
                segmentContentSize = contentSize
            }
            ID_SEEK -> {
                seekEntryId = UNSET_ENTRY_ID
                seekEntryPosition = C.INDEX_UNSET.toLong()
            }
            ID_CUES -> {
                if (!sentSeekMap) {
                    inCuesElement = true
                }
            }
            ID_CUE_POINT -> {
                if (!sentSeekMap) {
                    assertInCues(id)
                    currentCueTimeUs = C.TIME_UNSET
                }
            }
            ID_CUE_TRACK_POSITIONS -> {
                if (!sentSeekMap) {
                    assertInCues(id)
                    currentCueTrackNumber = C.INDEX_UNSET
                    currentCueClusterPosition = C.INDEX_UNSET.toLong()
                    currentCueRelativePosition = C.INDEX_UNSET.toLong()
                }
            }
            ID_CLUSTER -> {
                if (!sentSeekMap) {
                    // We need to build cues before parsing the cluster.
                    if (seekForCuesEnabled && cuesContentPosition != C.INDEX_UNSET.toLong()) {
                        // We know where the Cues element is located. Seek to request it.
                        seekForCues = true
                    } else {
                        // We don't know where the Cues element is located. It's most likely omitted.
                        // Allow playback, but disable seeking.
                        extractorOutput.seekMap(SeekMap.Unseekable(durationUs))
                        sentSeekMap = true
                    }
                }
            }
            ID_BLOCK_GROUP -> {
                blockHasReferenceBlock = false
                blockGroupDiscardPaddingNs = 0L
            }
            ID_CONTENT_ENCRYPTION -> {
                getCurrentTrack(id)
                // Media3 reads the key ID and outputs DRM init data here; decryption is not ported.
                throw ParserException.createForUnsupportedContainerFeature(
                    "Encrypted Matroska tracks are not supported",
                )
            }
            ID_TRACK_ENTRY -> {
                currentTrack = Track().also { it.isWebm = isWebm }
            }
            ID_EDITION_ENTRY -> currentEdition = Edition().also { editions += it }
            ID_CHAPTER_ATOM -> {
                chapterDepth++
                // Nested atoms are sub-chapters: only the edition's own level is listed.
                if (chapterDepth == 1) currentChapter = ChapterAtom().also { currentEdition?.atoms?.add(it) }
            }
            ID_CHAPTER_DISPLAY -> inChapterDisplay = true
            else -> Unit
        }
    }

    /** Called when the end of a master element is encountered. */
    private fun endMasterElement(id: Int) {
        val extractorOutput = checkNotNull(extractorOutput)
        when (id) {
            ID_CHAPTER_DISPLAY -> {
                inChapterDisplay = false
                currentChapter?.titleIsFirst = false
            }
            ID_CHAPTER_ATOM -> {
                if (chapterDepth == 1) currentChapter = null
                chapterDepth = maxOf(0, chapterDepth - 1)
            }
            ID_EDITION_ENTRY -> currentEdition = null
            ID_CHAPTERS -> sendChapters(extractorOutput)
            ID_SEGMENT_INFO -> {
                if (timecodeScale == C.TIME_UNSET) {
                    // timecodeScale was omitted. Use the default value.
                    timecodeScale = 1000000
                }
                if (durationTimecode != C.TIME_UNSET) {
                    durationUs = scaleTimecodeToUs(durationTimecode)
                }
            }
            ID_SEEK -> {
                if (seekEntryId == UNSET_ENTRY_ID || seekEntryPosition == C.INDEX_UNSET.toLong()) {
                    throw ParserException.createForMalformedContainer(
                        "Mandatory element SeekID or SeekPosition not found",
                    )
                }
                if (seekEntryId == ID_CUES) {
                    cuesContentPosition = seekEntryPosition
                }
            }
            ID_CUES -> {
                if (!sentSeekMap) {
                    val hasAnyCues = perTrackCues.values.any { it.isNotEmpty() }
                    if (!hasAnyCues || durationUs == C.TIME_UNSET) {
                        // Cues are missing, empty, or duration is unknown.
                        extractorOutput.seekMap(SeekMap.Unseekable(durationUs))
                    } else {
                        for (cues in perTrackCues.values) {
                            // Stable, as Java's Collections.sort.
                            cues.sortBy { it.timeUs }
                        }
                        extractorOutput.seekMap(
                            buildSeekMap(
                                perTrackCues,
                                durationUs,
                                primarySeekTrackNumber,
                                segmentContentPosition,
                                segmentContentSize,
                            ),
                        )
                    }
                    sentSeekMap = true
                    inCuesElement = false
                    for (track in sortedTracks()) {
                        // Thumbnail metadata (Track.maybeAddThumbnailMetadata) is not ported.
                        track.requireOutput().format(checkNotNull(track.format))
                    }
                    maybeEndTracks()
                }
            }
            ID_CUE_TRACK_POSITIONS -> {
                if (!sentSeekMap) {
                    assertInCues(id)
                    if (currentCueTimeUs != C.TIME_UNSET &&
                        currentCueTrackNumber != C.INDEX_UNSET &&
                        currentCueClusterPosition != C.INDEX_UNSET.toLong()
                    ) {
                        perTrackCues.getOrPut(currentCueTrackNumber) { ArrayList() } +=
                            CuePointData(
                                timeUs = currentCueTimeUs,
                                clusterPosition = segmentContentPosition + currentCueClusterPosition,
                                relativePosition = currentCueRelativePosition,
                            )
                    }
                }
            }
            ID_BLOCK_GROUP -> {
                if (blockState != BLOCK_STATE_DATA) {
                    // We've skipped this block (due to incompatible track number).
                    return
                }
                val track = tracks.getValue(blockTrackNumber)
                track.requireOutput()
                if (blockGroupDiscardPaddingNs > 0L && CODEC_ID_OPUS == track.codecId) {
                    // For Opus, attach DiscardPadding to the block group samples as supplemental data.
                    supplementalData.reset(longToLittleEndian(blockGroupDiscardPaddingNs))
                }

                // Commit sample metadata.
                var sampleOffset = 0
                for (i in 0 until blockSampleCount) {
                    sampleOffset += blockSampleSizes[i]
                }
                for (i in 0 until blockSampleCount) {
                    val sampleTimeUs = blockTimeUs + (i * track.defaultSampleDurationNs) / 1000
                    var sampleFlags = blockFlags
                    if (i == 0 && !blockHasReferenceBlock) {
                        // If the ReferenceBlock element was not found in this block, then the first
                        // frame is a keyframe.
                        sampleFlags = sampleFlags or C.BUFFER_FLAG_KEY_FRAME
                    }
                    val sampleSize = blockSampleSizes[i]
                    sampleOffset -= sampleSize // The offset is to the end of the sample.
                    commitSampleToOutput(track, sampleTimeUs, sampleFlags, sampleSize, sampleOffset)
                }
                blockState = BLOCK_STATE_START
            }
            ID_CONTENT_ENCODING -> {
                assertInTrackEntry(id)
                // Media3 builds the DRM init data of an encrypted track here; encryption is refused earlier.
            }
            ID_CONTENT_ENCODINGS -> assertInTrackEntry(id)
            ID_TRACK_ENTRY -> {
                val currentTrack = checkNotNull(this.currentTrack)
                val codecId =
                    currentTrack.codecId
                        ?: throw ParserException.createForMalformedContainer("CodecId is missing in TrackEntry element")
                if (isCodecSupported(codecId)) {
                    currentTrack.initializeFormat(currentTrack.number)
                    currentTrack.output = extractorOutput.track(currentTrack.number, currentTrack.type)
                    tracks[currentTrack.number] = currentTrack
                }
                this.currentTrack = null
            }
            ID_TRACKS -> {
                if (tracks.isEmpty()) {
                    throw ParserException.createForMalformedContainer("No valid tracks were found")
                }

                // Determine the track to use for default seeking.
                var defaultVideoTrackNumber = C.INDEX_UNSET
                var firstVideoTrackNumber = C.INDEX_UNSET
                var defaultAudioTrackNumber = C.INDEX_UNSET
                var firstAudioTrackNumber = C.INDEX_UNSET

                // If we're not going to seek for cues, output the formats immediately.
                val mayBeSendFormatsEarly = !seekForCuesEnabled || cuesContentPosition == C.INDEX_UNSET.toLong()

                val sortedTracks = sortedTracks()
                for (trackItem in sortedTracks) {
                    if (trackItem.type == C.TRACK_TYPE_VIDEO) {
                        if (trackItem.flagDefault) {
                            defaultVideoTrackNumber = trackItem.number
                        }
                        if (firstVideoTrackNumber == C.INDEX_UNSET) {
                            firstVideoTrackNumber = trackItem.number
                        }
                    } else if (trackItem.type == C.TRACK_TYPE_AUDIO) {
                        if (trackItem.flagDefault) {
                            defaultAudioTrackNumber = trackItem.number
                        }
                        if (firstAudioTrackNumber == C.INDEX_UNSET) {
                            firstAudioTrackNumber = trackItem.number
                        }
                    }

                    if (mayBeSendFormatsEarly) {
                        trackItem.requireOutput().format(checkNotNull(trackItem.format))
                    }
                }

                primarySeekTrackNumber =
                    when {
                        defaultVideoTrackNumber != C.INDEX_UNSET -> defaultVideoTrackNumber
                        firstVideoTrackNumber != C.INDEX_UNSET -> firstVideoTrackNumber
                        defaultAudioTrackNumber != C.INDEX_UNSET -> defaultAudioTrackNumber
                        firstAudioTrackNumber != C.INDEX_UNSET -> firstAudioTrackNumber
                        else -> sortedTracks.firstOrNull()?.number ?: C.INDEX_UNSET
                    }

                if (mayBeSendFormatsEarly) {
                    maybeEndTracks()
                }
            }
            else -> Unit
        }
    }

    /** Called when an integer element is encountered. */
    private fun integerElement(
        id: Int,
        value: Long,
    ) {
        when (id) {
            ID_EBML_READ_VERSION -> {
                // Validate that EBMLReadVersion is supported. This extractor only supports v1.
                if (value != 1L) {
                    throw ParserException.createForMalformedContainer("EBMLReadVersion $value not supported")
                }
            }
            ID_DOC_TYPE_READ_VERSION -> {
                // Validate that DocTypeReadVersion is supported. This extractor only supports up to v2.
                if (value < 1 || value > 2) {
                    throw ParserException.createForMalformedContainer("DocTypeReadVersion $value not supported")
                }
            }
            // Seek Position is the relative offset beginning from the Segment. So to get absolute
            // offset from the beginning of the file, we need to add segmentContentPosition to it.
            ID_SEEK_POSITION -> seekEntryPosition = value + segmentContentPosition
            ID_TIMECODE_SCALE -> timecodeScale = value
            ID_EDITION_FLAG_DEFAULT -> currentEdition?.isDefault = value == 1L
            ID_CHAPTER_TIME_START -> if (chapterDepth == 1) currentChapter?.startNs = value
            ID_CHAPTER_TIME_END -> if (chapterDepth == 1) currentChapter?.endNs = value
            ID_CHAPTER_FLAG_HIDDEN -> if (chapterDepth == 1) currentChapter?.hidden = value == 1L
            ID_CHAPTER_FLAG_ENABLED -> if (chapterDepth == 1) currentChapter?.enabled = value != 0L
            ID_PIXEL_WIDTH -> getCurrentTrack(id).width = value.toInt()
            ID_PIXEL_HEIGHT -> getCurrentTrack(id).height = value.toInt()
            ID_DISPLAY_WIDTH -> getCurrentTrack(id).displayWidth = value.toInt()
            ID_DISPLAY_HEIGHT -> getCurrentTrack(id).displayHeight = value.toInt()
            ID_DISPLAY_UNIT -> getCurrentTrack(id).displayUnit = value.toInt()
            ID_TRACK_NUMBER -> getCurrentTrack(id).number = value.toInt()
            ID_FLAG_DEFAULT -> getCurrentTrack(id).flagDefault = value == 1L
            ID_FLAG_FORCED -> getCurrentTrack(id).flagForced = value == 1L
            ID_TRACK_TYPE ->
                getCurrentTrack(id).type =
                    when (value.toInt()) {
                        1 -> C.TRACK_TYPE_VIDEO // Matroska video
                        2 -> C.TRACK_TYPE_AUDIO // Matroska audio
                        17 -> C.TRACK_TYPE_TEXT // Matroska subtitle
                        33 -> C.TRACK_TYPE_METADATA // Matroska metadata
                        else -> C.TRACK_TYPE_UNKNOWN
                    }
            ID_DEFAULT_DURATION -> getCurrentTrack(id).defaultSampleDurationNs = value.toInt()
            ID_MAX_BLOCK_ADDITION_ID -> getCurrentTrack(id).maxBlockAdditionId = value.toInt()
            ID_CODEC_DELAY -> getCurrentTrack(id).codecDelayNs = value
            ID_SEEK_PRE_ROLL -> getCurrentTrack(id).seekPreRollNs = value
            ID_DISCARD_PADDING -> blockGroupDiscardPaddingNs = value
            ID_CHANNELS -> getCurrentTrack(id).channelCount = value.toInt()
            ID_AUDIO_BIT_DEPTH -> getCurrentTrack(id).audioBitDepth = value.toInt()
            ID_REFERENCE_BLOCK -> blockHasReferenceBlock = true
            ID_CONTENT_ENCODING_ORDER -> {
                // This extractor only supports one ContentEncoding element and hence the order has to be 0.
                if (value != 0L) {
                    throw ParserException.createForMalformedContainer("ContentEncodingOrder $value not supported")
                }
            }
            ID_CONTENT_ENCODING_SCOPE -> {
                // This extractor only supports the scope of all frames.
                if (value != 1L) {
                    throw ParserException.createForMalformedContainer("ContentEncodingScope $value not supported")
                }
            }
            ID_CONTENT_COMPRESSION_ALGORITHM -> {
                // This extractor only supports header stripping.
                if (value != 3L) {
                    throw ParserException.createForMalformedContainer("ContentCompAlgo $value not supported")
                }
            }
            ID_CUE_TIME -> {
                if (!sentSeekMap) {
                    assertInCues(id)
                    currentCueTimeUs = scaleTimecodeToUs(value)
                }
            }
            ID_CUE_TRACK -> {
                if (!sentSeekMap) {
                    assertInCues(id)
                    currentCueTrackNumber = value.toInt()
                }
            }
            ID_CUE_CLUSTER_POSITION -> {
                if (!sentSeekMap) {
                    assertInCues(id)
                    if (currentCueClusterPosition == C.INDEX_UNSET.toLong()) {
                        currentCueClusterPosition = value
                    }
                }
            }
            ID_CUE_RELATIVE_POSITION -> {
                if (!sentSeekMap) {
                    assertInCues(id)
                    if (currentCueRelativePosition == C.INDEX_UNSET.toLong()) {
                        currentCueRelativePosition = value
                    }
                }
            }
            ID_TIME_CODE -> clusterTimecodeUs = scaleTimecodeToUs(value)
            ID_BLOCK_DURATION -> blockDurationUs = scaleTimecodeToUs(value)
            ID_STEREO_MODE -> {
                val track = getCurrentTrack(id)
                when (value.toInt()) {
                    0 -> track.stereoMode = C.STEREO_MODE_MONO
                    1 -> track.stereoMode = C.STEREO_MODE_LEFT_RIGHT
                    3 -> track.stereoMode = C.STEREO_MODE_TOP_BOTTOM
                    15 -> track.stereoMode = C.STEREO_MODE_STEREO_MESH
                    else -> Unit
                }
            }
            ID_PROJECTION_TYPE -> {
                val track = getCurrentTrack(id)
                when (value.toInt()) {
                    0 -> track.projectionType = PROJECTION_RECTANGULAR
                    1 -> track.projectionType = PROJECTION_EQUIRECTANGULAR
                    2 -> track.projectionType = PROJECTION_CUBEMAP
                    3 -> track.projectionType = PROJECTION_MESH
                    else -> Unit
                }
            }
            ID_BLOCK_ADD_ID -> blockAdditionalId = value.toInt()
            else -> Unit
        }
    }

    /** Called when a float element is encountered. */
    private fun floatElement(
        id: Int,
        value: Double,
    ) {
        when (id) {
            ID_DURATION -> durationTimecode = value.toLong()
            ID_SAMPLING_FREQUENCY -> getCurrentTrack(id).sampleRate = value.toInt()
            ID_PROJECTION_POSE_YAW -> getCurrentTrack(id).projectionPoseYaw = value.toFloat()
            ID_PROJECTION_POSE_PITCH -> getCurrentTrack(id).projectionPosePitch = value.toFloat()
            ID_PROJECTION_POSE_ROLL -> getCurrentTrack(id).projectionPoseRoll = value.toFloat()
            else -> Unit
        }
    }

    /** Called when a string element is encountered. */
    private fun stringElement(
        id: Int,
        value: String,
    ) {
        when (id) {
            ID_DOC_TYPE -> {
                // Validate that DocType is supported.
                if (DOC_TYPE_WEBM != value && DOC_TYPE_MATROSKA != value) {
                    throw ParserException.createForMalformedContainer("DocType $value not supported")
                }
                isWebm = value == DOC_TYPE_WEBM
            }
            ID_NAME -> getCurrentTrack(id).name = value
            ID_CHAP_STRING -> {
                // The first display is the chapter's own language's.
                val chapter = currentChapter
                if (chapterDepth == 1 && inChapterDisplay && chapter != null && chapter.titleIsFirst) {
                    chapter.title = value
                }
            }
            ID_CODEC_ID -> getCurrentTrack(id).codecId = value
            ID_LANGUAGE -> getCurrentTrack(id).language = value
            else -> Unit
        }
    }

    /** Called when a binary element is encountered. */
    private fun binaryElement(
        id: Int,
        contentSize: Int,
        input: ExtractorInput,
    ) {
        when (id) {
            ID_SEEK_ID -> {
                seekEntryIdBytes.data.fill(0)
                input.readFully(seekEntryIdBytes.data, 4 - contentSize, contentSize)
                seekEntryIdBytes.setPosition(0)
                seekEntryId = seekEntryIdBytes.readUnsignedInt().toInt()
            }
            ID_CODEC_PRIVATE -> {
                val track = getCurrentTrack(id)
                val codecPrivate = ByteArray(contentSize)
                input.readFully(codecPrivate, 0, contentSize)
                track.codecPrivate = codecPrivate
            }
            ID_CONTENT_COMPRESSION_SETTINGS -> {
                val track = getCurrentTrack(id)
                // This extractor only supports header stripping, so the payload is the stripped bytes.
                val strippedBytes = ByteArray(contentSize)
                input.readFully(strippedBytes, 0, contentSize)
                track.sampleStrippedBytes = strippedBytes
            }
            ID_SIMPLE_BLOCK, ID_BLOCK -> readBlock(id, contentSize, input)
            ID_BLOCK_ADDITIONAL -> {
                if (blockState != BLOCK_STATE_DATA) {
                    return
                }
                handleBlockAdditionalData(tracks.getValue(blockTrackNumber), blockAdditionalId, input, contentSize)
            }
            else -> throw ParserException.createForMalformedContainer("Unexpected id: $id")
        }
    }

    /**
     * Reads a SimpleBlock or Block element. See the Matroska specification of the SimpleBlock and
     * Block structures: they differ only in the way flags are specified.
     */
    private fun readBlock(
        id: Int,
        contentSize: Int,
        input: ExtractorInput,
    ) {
        if (blockState == BLOCK_STATE_START) {
            blockTrackNumber = varintReader.readUnsignedVarint(input, false, true, 8).toInt()
            blockTrackNumberLength = varintReader.lastLength
            blockDurationUs = C.TIME_UNSET
            blockState = BLOCK_STATE_HEADER
            scratch.reset(0)
        }

        // Ignore the block if we don't know about the track to which it belongs.
        val track = tracks[blockTrackNumber]
        if (track == null) {
            input.skipFully(contentSize - blockTrackNumberLength)
            blockState = BLOCK_STATE_START
            return
        }

        track.requireOutput()

        if (blockState == BLOCK_STATE_HEADER) {
            // Read the relative timecode (2 bytes) and flags (1 byte).
            readScratch(input, 3)
            val lacing = (scratch.data[2].toInt() and 0x06) shr 1
            if (lacing == LACING_NONE) {
                blockSampleCount = 1
                blockSampleSizes = ensureArrayCapacity(blockSampleSizes, 1)
                blockSampleSizes[0] = contentSize - blockTrackNumberLength - 3
            } else {
                // Read the sample count (1 byte).
                readScratch(input, 4)
                blockSampleCount = (scratch.data[3].toInt() and 0xFF) + 1
                blockSampleSizes = ensureArrayCapacity(blockSampleSizes, blockSampleCount)
                when (lacing) {
                    LACING_FIXED_SIZE -> {
                        val blockLacingSampleSize = (contentSize - blockTrackNumberLength - 4) / blockSampleCount
                        blockSampleSizes.fill(blockLacingSampleSize, 0, blockSampleCount)
                    }
                    LACING_XIPH -> {
                        var totalSamplesSize = 0
                        var headerSize = 4
                        for (sampleIndex in 0 until blockSampleCount - 1) {
                            blockSampleSizes[sampleIndex] = 0
                            var byteValue: Int
                            do {
                                readScratch(input, ++headerSize)
                                byteValue = scratch.data[headerSize - 1].toInt() and 0xFF
                                blockSampleSizes[sampleIndex] += byteValue
                            } while (byteValue == 0xFF)
                            totalSamplesSize += blockSampleSizes[sampleIndex]
                        }
                        blockSampleSizes[blockSampleCount - 1] =
                            contentSize - blockTrackNumberLength - headerSize - totalSamplesSize
                    }
                    LACING_EBML -> {
                        var totalSamplesSize = 0
                        var headerSize = 4
                        for (sampleIndex in 0 until blockSampleCount - 1) {
                            blockSampleSizes[sampleIndex] = 0
                            readScratch(input, ++headerSize)
                            if (scratch.data[headerSize - 1].toInt() == 0) {
                                throw ParserException.createForMalformedContainer("No valid varint length mask found")
                            }
                            var readValue = 0L
                            for (i in 0 until 8) {
                                val lengthMask = 1 shl (7 - i)
                                if (scratch.data[headerSize - 1].toInt() and lengthMask != 0) {
                                    var readPosition = headerSize - 1
                                    headerSize += i
                                    readScratch(input, headerSize)
                                    readValue =
                                        ((scratch.data[readPosition++].toInt() and 0xFF) and lengthMask.inv()).toLong()
                                    while (readPosition < headerSize) {
                                        readValue = readValue shl 8
                                        readValue = readValue or (scratch.data[readPosition++].toLong() and 0xFF)
                                    }
                                    // The first read value is the first size. Later values are signed offsets.
                                    if (sampleIndex > 0) {
                                        readValue -= (1L shl (6 + i * 7)) - 1
                                    }
                                    break
                                }
                            }
                            if (readValue < Int.MIN_VALUE || readValue > Int.MAX_VALUE) {
                                throw ParserException.createForMalformedContainer(
                                    "EBML lacing sample size out of range.",
                                )
                            }
                            val intReadValue = readValue.toInt()
                            blockSampleSizes[sampleIndex] =
                                if (sampleIndex == 0) intReadValue else blockSampleSizes[sampleIndex - 1] + intReadValue
                            totalSamplesSize += blockSampleSizes[sampleIndex]
                        }
                        blockSampleSizes[blockSampleCount - 1] =
                            contentSize - blockTrackNumberLength - headerSize - totalSamplesSize
                    }
                    // Lacing is always in the range 0--3.
                    else -> throw ParserException.createForMalformedContainer("Unexpected lacing value: $lacing")
                }
            }

            val timecode = (scratch.data[0].toInt() shl 8) or (scratch.data[1].toInt() and 0xFF)
            blockTimeUs = clusterTimecodeUs + scaleTimecodeToUs(timecode.toLong())
            val isKeyframe =
                track.type == C.TRACK_TYPE_AUDIO ||
                    (id == ID_SIMPLE_BLOCK && (scratch.data[2].toInt() and 0x80) == 0x80)
            blockFlags = if (isKeyframe) C.BUFFER_FLAG_KEY_FRAME else 0
            blockState = BLOCK_STATE_DATA
            blockSampleIndex = 0
        }

        if (id == ID_SIMPLE_BLOCK) {
            // For SimpleBlock, we can write sample data and immediately commit the corresponding
            // sample metadata.
            while (blockSampleIndex < blockSampleCount) {
                val sampleSize = writeSampleData(input, track, blockSampleSizes[blockSampleIndex], isBlockGroup = false)
                val sampleTimeUs = blockTimeUs + (blockSampleIndex * track.defaultSampleDurationNs) / 1000
                commitSampleToOutput(track, sampleTimeUs, blockFlags, sampleSize, 0)
                blockSampleIndex++
            }
            blockState = BLOCK_STATE_START
        } else {
            // For Block, we need to wait until the end of the BlockGroup element before committing
            // sample metadata. This is so that we can handle ReferenceBlock (which can be used to
            // infer whether the first sample in the block is a keyframe), and BlockAdditions (which
            // can contain additional sample data to append) contained in the block group. Just output
            // the sample data, storing the final sample sizes for when we commit the metadata.
            while (blockSampleIndex < blockSampleCount) {
                blockSampleSizes[blockSampleIndex] =
                    writeSampleData(input, track, blockSampleSizes[blockSampleIndex], isBlockGroup = true)
                blockSampleIndex++
            }
        }
    }

    private fun handleBlockAdditionalData(
        track: Track,
        blockAdditionalId: Int,
        input: ExtractorInput,
        contentSize: Int,
    ) {
        if (blockAdditionalId == BLOCK_ADDITIONAL_ID_VP9_ITU_T_35 && CODEC_ID_VP9 == track.codecId) {
            supplementalData.reset(contentSize)
            input.readFully(supplementalData.data, 0, contentSize)
        } else {
            // Unhandled block additional data.
            input.skipFully(contentSize)
        }
    }

    private fun assertInTrackEntry(id: Int): Track =
        currentTrack ?: throw ParserException.createForMalformedContainer("Element $id must be in a TrackEntry")

    private fun assertInCues(id: Int) {
        if (!inCuesElement) {
            throw ParserException.createForMalformedContainer("Element $id must be in a Cues")
        }
    }

    /** The track of the current TrackEntry element; throws if [currentElementId] is not in one. */
    private fun getCurrentTrack(currentElementId: Int): Track = assertInTrackEntry(currentElementId)

    private fun commitSampleToOutput(
        track: Track,
        timeUs: Long,
        flags: Int,
        sampleSize: Int,
        offset: Int,
    ) {
        var size = sampleSize
        val output = track.requireOutput()
        if (CODEC_ID_SUBRIP == track.codecId ||
            CODEC_ID_ASS == track.codecId ||
            CODEC_ID_SSA == track.codecId ||
            CODEC_ID_VTT == track.codecId
        ) {
            if (blockSampleCount > 1) {
                logger.w { "Skipping subtitle sample in laced block." }
            } else if (blockDurationUs == C.TIME_UNSET) {
                logger.w { "Skipping subtitle sample with no duration." }
            } else {
                setSubtitleEndTime(checkNotNull(track.codecId), blockDurationUs, subtitleSample.data)
                // The Matroska spec doesn't clearly define whether subtitle samples are null-terminated
                // or the sample should instead be sized precisely. We truncate the sample at a null-byte
                // to gracefully handle null-terminated strings followed by garbage bytes.
                for (i in subtitleSample.getPosition() until subtitleSample.limit()) {
                    if (subtitleSample.data[i].toInt() == 0) {
                        subtitleSample.setLimit(i)
                        break
                    }
                }
                output.sampleData(subtitleSample, subtitleSample.limit())
                size += subtitleSample.limit()
            }
        }

        if ((flags and C.BUFFER_FLAG_HAS_SUPPLEMENTAL_DATA) != 0) {
            if (blockSampleCount > 1) {
                // There were multiple samples in the block. Appending the additional data to the last
                // sample doesn't make sense. Skip instead.
                supplementalData.reset(0)
            } else {
                // Append supplemental data.
                val supplementalDataSize = supplementalData.limit()
                output.sampleData(supplementalData, supplementalDataSize, TrackOutput.SAMPLE_DATA_PART_SUPPLEMENTAL)
                size += supplementalDataSize
            }
        }
        output.sampleMetadata(timeUs, flags, size, offset, null)
        haveOutputSample = true
    }

    /** Ensures [scratch] contains at least [requiredLength] bytes, reading from [input] if necessary. */
    private fun readScratch(
        input: ExtractorInput,
        requiredLength: Int,
    ) {
        if (scratch.limit() >= requiredLength) {
            return
        }
        if (scratch.capacity() < requiredLength) {
            scratch.ensureCapacity(maxOf(scratch.capacity() * 2, requiredLength))
        }
        input.readFully(scratch.data, scratch.limit(), requiredLength - scratch.limit())
        scratch.setLimit(requiredLength)
    }

    /**
     * Writes data for a single sample of [size] bytes on the input side to the track output;
     * returns the final size of the written sample.
     */
    private fun writeSampleData(
        input: ExtractorInput,
        track: Track,
        inputSize: Int,
        isBlockGroup: Boolean,
    ): Int {
        var size = inputSize
        when (track.codecId) {
            CODEC_ID_SUBRIP -> {
                writeSubtitleSampleData(input, SUBRIP_PREFIX, size)
                return finishWriteSampleData()
            }
            CODEC_ID_ASS, CODEC_ID_SSA -> {
                writeSubtitleSampleData(input, SSA_PREFIX, size)
                return finishWriteSampleData()
            }
            CODEC_ID_VTT -> {
                writeSubtitleSampleData(input, VTT_PREFIX, size)
                return finishWriteSampleData()
            }
        }

        val output = track.requireOutput()
        if (!sampleEncodingHandled) {
            // Encrypted tracks are refused while parsing the track entry, so only header stripping is left.
            val strippedBytes = track.sampleStrippedBytes
            if (strippedBytes != null) {
                // If the sample has header stripping, prepare to read/output the stripped bytes first.
                sampleStrippedBytes.reset(strippedBytes, strippedBytes.size)
            }

            if (track.samplesHaveSupplementalData(isBlockGroup)) {
                blockFlags = blockFlags or C.BUFFER_FLAG_HAS_SUPPLEMENTAL_DATA
                supplementalData.reset(0)
                // If there is supplemental data, the structure of the sample data is:
                // sample size (4 bytes) || sample data || supplemental data
                val sampleSize = size + sampleStrippedBytes.limit() - sampleBytesRead
                scratch.reset(4)
                scratch.data[0] = ((sampleSize shr 24) and 0xFF).toByte()
                scratch.data[1] = ((sampleSize shr 16) and 0xFF).toByte()
                scratch.data[2] = ((sampleSize shr 8) and 0xFF).toByte()
                scratch.data[3] = (sampleSize and 0xFF).toByte()
                output.sampleData(scratch, 4, TrackOutput.SAMPLE_DATA_PART_SUPPLEMENTAL)
                sampleBytesWritten += 4
            }

            sampleEncodingHandled = true
        }
        size += sampleStrippedBytes.limit()

        if (CODEC_ID_H264 == track.codecId || CODEC_ID_H265 == track.codecId) {
            // Zero the top three bytes of the array that we'll use to decode nal unit lengths, in case
            // they're only 1 or 2 bytes long.
            val nalLengthData = nalLength.data
            nalLengthData[0] = 0
            nalLengthData[1] = 0
            nalLengthData[2] = 0
            val nalUnitLengthFieldLength = track.nalUnitLengthFieldLength
            val nalUnitLengthFieldLengthDiff = 4 - track.nalUnitLengthFieldLength
            // NAL units are length delimited, but the decoder requires start code delimited units.
            // Loop until we've written the sample to the track output, replacing length delimiters with
            // start codes as we encounter them.
            while (sampleBytesRead < size) {
                if (sampleCurrentNalBytesRemaining == 0) {
                    // Read the NAL length so that we know where we find the next one.
                    writeToTarget(input, nalLengthData, nalUnitLengthFieldLengthDiff, nalUnitLengthFieldLength)
                    sampleBytesRead += nalUnitLengthFieldLength
                    nalLength.setPosition(0)
                    sampleCurrentNalBytesRemaining = nalLength.readUnsignedIntToInt()
                    // Write a start code for the current NAL unit.
                    nalStartCode.setPosition(0)
                    output.sampleData(nalStartCode, 4)
                    sampleBytesWritten += 4
                } else {
                    // Write the payload of the NAL unit.
                    val bytesWritten = writeToOutput(input, output, sampleCurrentNalBytesRemaining)
                    sampleBytesRead += bytesWritten
                    sampleBytesWritten += bytesWritten
                    sampleCurrentNalBytesRemaining -= bytesWritten
                }
            }
        } else {
            while (sampleBytesRead < size) {
                val bytesWritten = writeToOutput(input, output, size - sampleBytesRead)
                sampleBytesRead += bytesWritten
                sampleBytesWritten += bytesWritten
            }
        }

        if (CODEC_ID_VORBIS == track.codecId) {
            // Vorbis decoder in android MediaCodec expects the last 4 bytes of the sample to be the
            // number of samples in the current page. This definition holds good only for Ogg and
            // irrelevant for Matroska. So we always set this to -1 (the decoder will ignore this value if
            // we set it to -1). The android platform media extractor does the same.
            vorbisNumPageSamples.setPosition(0)
            output.sampleData(vorbisNumPageSamples, 4)
            sampleBytesWritten += 4
        }

        return finishWriteSampleData()
    }

    /** Called when a sample has been written: returns its final size and resets the writing state. */
    private fun finishWriteSampleData(): Int {
        val sampleSize = sampleBytesWritten
        resetWriteSampleData()
        return sampleSize
    }

    /** Resets the state used by [writeSampleData]. */
    private fun resetWriteSampleData() {
        sampleBytesRead = 0
        sampleBytesWritten = 0
        sampleCurrentNalBytesRemaining = 0
        sampleEncodingHandled = false
        sampleStrippedBytes.reset(0)
    }

    private fun writeSubtitleSampleData(
        input: ExtractorInput,
        samplePrefix: ByteArray,
        size: Int,
    ) {
        val sizeWithPrefix = samplePrefix.size + size
        if (subtitleSample.capacity() < sizeWithPrefix) {
            // Initialize subtitleSample to contain the required prefix and have space to hold a subtitle
            // twice as long as this one.
            subtitleSample.reset(samplePrefix.copyOf(sizeWithPrefix + size))
        } else {
            samplePrefix.copyInto(subtitleSample.data, 0)
        }
        input.readFully(subtitleSample.data, samplePrefix.size, size)
        subtitleSample.setPosition(0)
        subtitleSample.setLimit(sizeWithPrefix)
        // Defer writing the data to the track output. We need to modify the sample data by setting
        // the correct end timecode, which we might not have yet.
    }

    /**
     * Writes [length] bytes of sample data into [target] at [offset], consisting of pending
     * [sampleStrippedBytes] and any remaining data read from [input].
     */
    private fun writeToTarget(
        input: ExtractorInput,
        target: ByteArray,
        offset: Int,
        length: Int,
    ) {
        val pendingStrippedBytes = minOf(length, sampleStrippedBytes.bytesLeft())
        input.readFully(target, offset + pendingStrippedBytes, length - pendingStrippedBytes)
        if (pendingStrippedBytes > 0) {
            sampleStrippedBytes.readBytes(target, offset, pendingStrippedBytes)
        }
    }

    /**
     * Outputs up to [length] bytes of sample data to [output], consisting of either
     * [sampleStrippedBytes] or data read from [input].
     */
    private fun writeToOutput(
        input: ExtractorInput,
        output: TrackOutput,
        length: Int,
    ): Int {
        val strippedBytesLeft = sampleStrippedBytes.bytesLeft()
        return if (strippedBytesLeft > 0) {
            val bytesWritten = minOf(length, strippedBytesLeft)
            output.sampleData(sampleStrippedBytes, bytesWritten)
            bytesWritten
        } else {
            output.sampleData(input, length, false)
        }
    }

    /**
     * Updates the position of the holder to the Cues element's position if the extractor
     * configuration permits use of the master seek entry. After building the Cues, sets the holder's
     * position back to where it was before. Returns whether the seek position was updated.
     */
    private fun maybeSeekForCues(
        seekPosition: PositionHolder,
        currentPosition: Long,
    ): Boolean {
        if (seekForCues) {
            seekPositionAfterBuildingCues = currentPosition
            seekPosition.position = cuesContentPosition
            seekForCues = false
            return true
        }
        // After parsing Cues, seek back to original position if available. We will not do this unless
        // we seeked to get to the Cues in the first place.
        if (sentSeekMap && seekPositionAfterBuildingCues != C.INDEX_UNSET.toLong()) {
            seekPosition.position = seekPositionAfterBuildingCues
            seekPositionAfterBuildingCues = C.INDEX_UNSET.toLong()
            return true
        }
        return false
    }

    private fun scaleTimecodeToUs(unscaledTimecode: Long): Long {
        if (timecodeScale == C.TIME_UNSET) {
            throw ParserException.createForMalformedContainer("Can't scale timecode prior to timecodeScale being set.")
        }
        return DemuxUtil.scaleLargeTimestamp(unscaledTimecode, timecodeScale, 1000)
    }

    private fun maybeEndTracks() {
        if (!pendingEndTracks) {
            return
        }
        // Media3 also waits for the DTS tracks' first sample here; DTS analysis is not ported.
        checkNotNull(extractorOutput).endTracks()
        pendingEndTracks = false
    }

    /**
     * Hands the chapters of the default edition (else the first) to the output, in time order:
     * visible, enabled atoms of its top level; an atom without an end ends where the next starts.
     * Ordered editions (segments linked from other files) are not played as such.
     */
    private fun sendChapters(output: ExtractorOutput) {
        if (chaptersSent) return
        chaptersSent = true
        val edition = editions.firstOrNull { it.isDefault } ?: editions.firstOrNull() ?: return
        val atoms =
            edition.atoms
                .filter { !it.hidden && it.enabled && it.startNs != C.TIME_UNSET }
                .sortedBy { it.startNs }
        val chapters =
            atoms.mapIndexed { i, atom ->
                val end =
                    when {
                        atom.endNs != C.TIME_UNSET && atom.endNs > atom.startNs -> atom.endNs / 1000
                        i + 1 < atoms.size -> atoms[i + 1].startNs / 1000
                        else -> C.TIME_UNSET
                    }
                ContainerChapter(atom.title, atom.startNs / 1000, end)
            }
        if (chapters.isNotEmpty()) output.chapters(chapters)
    }

    /** Passes events through to the outer [MatroskaExtractor]. */
    private inner class InnerEbmlProcessor : EbmlProcessor {
        override fun getElementType(id: Int): Int = this@MatroskaExtractor.getElementType(id)

        override fun isLevel1Element(id: Int): Boolean = this@MatroskaExtractor.isLevel1Element(id)

        override fun startMasterElement(
            id: Int,
            contentPosition: Long,
            contentSize: Long,
        ) = this@MatroskaExtractor.startMasterElement(id, contentPosition, contentSize)

        override fun endMasterElement(id: Int) = this@MatroskaExtractor.endMasterElement(id)

        override fun integerElement(
            id: Int,
            value: Long,
        ) = this@MatroskaExtractor.integerElement(id, value)

        override fun floatElement(
            id: Int,
            value: Double,
        ) = this@MatroskaExtractor.floatElement(id, value)

        override fun stringElement(
            id: Int,
            value: String,
        ) = this@MatroskaExtractor.stringElement(id, value)

        override fun binaryElement(
            id: Int,
            contentsSize: Int,
            input: ExtractorInput,
        ) = this@MatroskaExtractor.binaryElement(id, contentsSize, input)
    }

    /** Holds data corresponding to a single track. */
    private class Track {
        // Common elements.
        var isWebm = false
        var name: String? = null
        var codecId: String? = null
        var number = 0
        var type = 0
        var defaultSampleDurationNs = 0
        var maxBlockAdditionId = 0
        var sampleStrippedBytes: ByteArray? = null
        var codecPrivate: ByteArray? = null

        // Video elements.
        var width = Format.NO_VALUE
        var height = Format.NO_VALUE
        var displayWidth = Format.NO_VALUE
        var displayHeight = Format.NO_VALUE
        var displayUnit = DISPLAY_UNIT_PIXELS
        var projectionType = Format.NO_VALUE
        var projectionPoseYaw = 0f
        var projectionPosePitch = 0f
        var projectionPoseRoll = 0f
        var stereoMode = Format.NO_VALUE

        // Audio elements. Initially set to their default values.
        var channelCount = 1
        var audioBitDepth = Format.NO_VALUE
        var sampleRate = 8000
        var codecDelayNs = 0L
        var seekPreRollNs = 0L

        // Text elements.
        var flagForced = false

        // Common track elements.
        var flagDefault = true
        var language = "eng"

        // Set when the output is initialized. nalUnitLengthFieldLength is only set for H264/H265.
        var output: TrackOutput? = null
        var format: Format? = null
        var nalUnitLengthFieldLength = 0

        /** Builds the [Format] for the track. */
        fun initializeFormat(trackId: Int) {
            val codecId = checkNotNull(codecId)
            var mimeType: String
            var maxInputSize = Format.NO_VALUE
            var pcmEncoding = Format.NO_VALUE
            var initializationData: List<ByteArray>? = null
            var codecs: String? = null
            when (codecId) {
                CODEC_ID_VP8 -> mimeType = MimeTypes.VIDEO_VP8
                CODEC_ID_VP9 -> {
                    mimeType = MimeTypes.VIDEO_VP9
                    initializationData = codecPrivate?.let { listOf(it) }
                }
                CODEC_ID_AV1 -> {
                    mimeType = MimeTypes.VIDEO_AV1
                    initializationData = codecPrivate?.let { listOf(it) }
                }
                CODEC_ID_MPEG2 -> {
                    mimeType = MimeTypes.VIDEO_MPEG2
                    // The sequence header, for decoders that take it out of band (Media Foundation).
                    initializationData = codecPrivate?.let { listOf(it) }
                }
                CODEC_ID_MPEG4_SP, CODEC_ID_MPEG4_ASP, CODEC_ID_MPEG4_AP -> {
                    mimeType = MimeTypes.VIDEO_MP4V
                    initializationData = codecPrivate?.let { listOf(it) }
                }
                CODEC_ID_H264 -> {
                    mimeType = MimeTypes.VIDEO_H264
                    val avcConfig = AvcConfig.parse(ParsableByteArray(getCodecPrivate(codecId)))
                    initializationData = avcConfig.initializationData
                    nalUnitLengthFieldLength = avcConfig.nalUnitLengthFieldLength
                    codecs = avcConfig.codecs
                }
                CODEC_ID_H265 -> {
                    mimeType = MimeTypes.VIDEO_H265
                    val hevcConfig = HevcConfig.parse(ParsableByteArray(getCodecPrivate(codecId)))
                    initializationData = hevcConfig.initializationData
                    nalUnitLengthFieldLength = hevcConfig.nalUnitLengthFieldLength
                    codecs = hevcConfig.codecs
                }
                CODEC_ID_FOURCC -> {
                    val pair = parseFourCcPrivate(ParsableByteArray(getCodecPrivate(codecId)))
                    mimeType = pair.first
                    initializationData = pair.second
                }
                // This could be set to the real mimeType if/when the initializationData is worked out.
                CODEC_ID_THEORA -> mimeType = MimeTypes.VIDEO_UNKNOWN
                CODEC_ID_VORBIS -> {
                    mimeType = MimeTypes.AUDIO_VORBIS
                    maxInputSize = VORBIS_MAX_INPUT_SIZE
                    initializationData = parseVorbisCodecPrivate(getCodecPrivate(codecId))
                }
                CODEC_ID_OPUS -> {
                    mimeType = MimeTypes.AUDIO_OPUS
                    maxInputSize = OPUS_MAX_INPUT_SIZE
                    initializationData =
                        listOf(
                            getCodecPrivate(codecId),
                            longToLittleEndian(codecDelayNs),
                            longToLittleEndian(seekPreRollNs),
                        )
                }
                CODEC_ID_AAC -> {
                    mimeType = MimeTypes.AUDIO_AAC
                    val codecPrivate = getCodecPrivate(codecId)
                    initializationData = listOf(codecPrivate)
                    val aacConfig = AacUtil.parseAudioSpecificConfig(codecPrivate)
                    // Update sampleRate and channelCount from the AudioSpecificConfig initialization data,
                    // which is more reliable.
                    sampleRate = aacConfig.sampleRateHz
                    channelCount = aacConfig.channelCount
                    codecs = aacConfig.codecs
                }
                CODEC_ID_MP2 -> {
                    mimeType = MimeTypes.AUDIO_MPEG_L2
                    maxInputSize = MpegAudioUtil.MAX_FRAME_SIZE_BYTES
                }
                CODEC_ID_MP3 -> {
                    mimeType = MimeTypes.AUDIO_MPEG
                    maxInputSize = MpegAudioUtil.MAX_FRAME_SIZE_BYTES
                }
                CODEC_ID_AC3 -> mimeType = MimeTypes.AUDIO_AC3
                CODEC_ID_E_AC3 -> mimeType = MimeTypes.AUDIO_E_AC3
                // Media3 rechunks TrueHD samples; the rechunker is not ported.
                CODEC_ID_TRUEHD -> mimeType = MimeTypes.AUDIO_TRUEHD
                // Media3 inspects the first sample to tell DTS from DTS-HD; not ported.
                CODEC_ID_DTS, CODEC_ID_DTS_EXPRESS -> mimeType = MimeTypes.AUDIO_DTS
                CODEC_ID_DTS_LOSSLESS -> mimeType = MimeTypes.AUDIO_DTS_HD
                CODEC_ID_FLAC -> {
                    mimeType = MimeTypes.AUDIO_FLAC
                    initializationData = listOf(getCodecPrivate(codecId))
                }
                CODEC_ID_ACM -> {
                    mimeType = MimeTypes.AUDIO_RAW
                    if (parseMsAcmCodecPrivate(ParsableByteArray(getCodecPrivate(codecId)))) {
                        pcmEncoding = DemuxUtil.getPcmEncoding(audioBitDepth)
                        if (pcmEncoding == C.ENCODING_INVALID) {
                            pcmEncoding = Format.NO_VALUE
                            mimeType = MimeTypes.AUDIO_UNKNOWN
                            warnUnsupportedPcmBitDepth("")
                        }
                    } else {
                        mimeType = MimeTypes.AUDIO_UNKNOWN
                        logger.w { "Non-PCM MS/ACM is unsupported. Setting mimeType to ${MimeTypes.AUDIO_UNKNOWN}" }
                    }
                }
                CODEC_ID_PCM_INT_LIT -> {
                    mimeType = MimeTypes.AUDIO_RAW
                    pcmEncoding = DemuxUtil.getPcmEncoding(audioBitDepth)
                    if (pcmEncoding == C.ENCODING_INVALID) {
                        pcmEncoding = Format.NO_VALUE
                        mimeType = MimeTypes.AUDIO_UNKNOWN
                        warnUnsupportedPcmBitDepth("little endian ")
                    }
                }
                CODEC_ID_PCM_INT_BIG -> {
                    mimeType = MimeTypes.AUDIO_RAW
                    pcmEncoding =
                        when (audioBitDepth) {
                            8 -> C.ENCODING_PCM_8BIT
                            16 -> C.ENCODING_PCM_16BIT_BIG_ENDIAN
                            24 -> C.ENCODING_PCM_24BIT_BIG_ENDIAN
                            32 -> C.ENCODING_PCM_32BIT_BIG_ENDIAN
                            else -> {
                                mimeType = MimeTypes.AUDIO_UNKNOWN
                                warnUnsupportedPcmBitDepth("big endian ")
                                Format.NO_VALUE
                            }
                        }
                }
                CODEC_ID_PCM_FLOAT -> {
                    mimeType = MimeTypes.AUDIO_RAW
                    if (audioBitDepth == 32) {
                        pcmEncoding = C.ENCODING_PCM_FLOAT
                    } else {
                        pcmEncoding = Format.NO_VALUE
                        mimeType = MimeTypes.AUDIO_UNKNOWN
                        warnUnsupportedPcmBitDepth("floating point ")
                    }
                }
                CODEC_ID_SUBRIP -> mimeType = MimeTypes.APPLICATION_SUBRIP
                CODEC_ID_ASS, CODEC_ID_SSA -> {
                    mimeType = MimeTypes.TEXT_SSA
                    initializationData = listOf(SSA_DIALOGUE_FORMAT, getCodecPrivate(codecId))
                }
                CODEC_ID_VTT -> mimeType = MimeTypes.TEXT_VTT
                CODEC_ID_VOBSUB -> {
                    mimeType = MimeTypes.APPLICATION_VOBSUB
                    initializationData = listOf(getCodecPrivate(codecId))
                }
                CODEC_ID_PGS -> mimeType = MimeTypes.APPLICATION_PGS
                CODEC_ID_DVBSUB -> {
                    mimeType = MimeTypes.APPLICATION_DVBSUBS
                    // Init data: composition_page (2), ancillary_page (2)
                    initializationData = listOf(getCodecPrivate(codecId).copyOf(4))
                }
                else -> throw ParserException.createForMalformedContainer("Unrecognized codec identifier.")
            }

            // Dolby Vision configuration (BlockAddIDExtraData) is not ported.

            var selectionFlags = 0
            selectionFlags = selectionFlags or if (flagDefault) C.SELECTION_FLAG_DEFAULT else 0
            selectionFlags = selectionFlags or if (flagForced) C.SELECTION_FLAG_FORCED else 0

            val formatBuilder = Format.Builder()
            if (isAudioMimeType(mimeType)) {
                formatBuilder
                    .setChannelCount(channelCount)
                    .setSampleRate(sampleRate)
                    .setPcmEncoding(pcmEncoding)
            } else if (isVideoMimeType(mimeType)) {
                if (displayUnit == DISPLAY_UNIT_PIXELS) {
                    displayWidth = if (displayWidth == Format.NO_VALUE) width else displayWidth
                    displayHeight = if (displayHeight == Format.NO_VALUE) height else displayHeight
                }
                var pixelWidthHeightRatio = Format.NO_VALUE.toFloat()
                if (displayWidth != Format.NO_VALUE && displayHeight != Format.NO_VALUE) {
                    pixelWidthHeightRatio = (height * displayWidth).toFloat() / (width * displayHeight)
                }
                var rotationDegrees = Format.NO_VALUE
                val name = name
                if (name != null && name in TRACK_NAME_TO_ROTATION_DEGREES) {
                    rotationDegrees = TRACK_NAME_TO_ROTATION_DEGREES.getValue(name)
                }
                if (projectionType == PROJECTION_RECTANGULAR &&
                    projectionPoseYaw.compareTo(0f) == 0 &&
                    projectionPosePitch.compareTo(0f) == 0
                ) {
                    // The range of projectionPoseRoll is [-180, 180].
                    rotationDegrees =
                        when {
                            projectionPoseRoll.compareTo(0f) == 0 -> 0
                            projectionPoseRoll.compareTo(90f) == 0 -> 90
                            projectionPoseRoll.compareTo(-180f) == 0 || projectionPoseRoll.compareTo(180f) == 0 -> 180
                            projectionPoseRoll.compareTo(-90f) == 0 -> 270
                            else -> rotationDegrees
                        }
                }
                formatBuilder
                    .setWidth(width)
                    .setHeight(height)
                    .setStereoMode(stereoMode)
                // Media3's Format turns a NO_VALUE ratio into 1 and a NO_VALUE rotation into 0, the
                // lean Format's defaults: only set them when known.
                if (pixelWidthHeightRatio != Format.NO_VALUE.toFloat()) {
                    formatBuilder.setPixelWidthHeightRatio(pixelWidthHeightRatio)
                }
                if (rotationDegrees != Format.NO_VALUE) {
                    formatBuilder.setRotationDegrees(rotationDegrees)
                }
                // Beyond Media3: the frame rate the DefaultDuration implies.
                if (defaultSampleDurationNs > 0) {
                    formatBuilder.setFrameRate((C.NANOS_PER_SECOND.toDouble() / defaultSampleDurationNs).toFloat())
                }
            } else if (mimeType != MimeTypes.APPLICATION_SUBRIP &&
                mimeType != MimeTypes.TEXT_SSA &&
                mimeType != MimeTypes.TEXT_VTT &&
                mimeType != MimeTypes.APPLICATION_VOBSUB &&
                mimeType != MimeTypes.APPLICATION_PGS &&
                mimeType != MimeTypes.APPLICATION_DVBSUBS
            ) {
                throw ParserException.createForMalformedContainer("Unexpected MIME type.")
            }

            val name = name
            if (name != null && name !in TRACK_NAME_TO_ROTATION_DEGREES) {
                formatBuilder.setLabel(name)
            }

            format =
                formatBuilder
                    .setId(trackId)
                    .setContainerMimeType(if (isWebm) MimeTypes.VIDEO_WEBM else MimeTypes.VIDEO_MATROSKA)
                    .setSampleMimeType(mimeType)
                    .setMaxInputSize(maxInputSize)
                    .setLanguage(language)
                    .setSelectionFlags(selectionFlags)
                    .setInitializationData(initializationData)
                    .setCodecs(codecs)
                    .build()
        }

        /** Media3's warning for a PCM [audioBitDepth] it cannot play; [kind] is e.g. "big endian ". */
        private fun warnUnsupportedPcmBitDepth(kind: String) {
            val mimeType = MimeTypes.AUDIO_UNKNOWN
            logger.w { "Unsupported ${kind}PCM bit depth: $audioBitDepth. Setting mimeType to $mimeType" }
        }

        /** Whether supplemental data will be attached to the samples of a BlockGroup or not. */
        fun samplesHaveSupplementalData(isBlockGroup: Boolean): Boolean {
            if (CODEC_ID_OPUS == codecId) {
                // At the end of a BlockGroup, a positive DiscardPadding value will be written out as
                // supplemental data for Opus codec. Otherwise (i.e. DiscardPadding <= 0) supplemental
                // data size will be 0.
                return isBlockGroup
            }
            return maxBlockAdditionId > 0
        }

        /** The track's output, which every track in `tracks` has. */
        fun requireOutput(): TrackOutput = checkNotNull(output)

        private fun getCodecPrivate(codecId: String): ByteArray =
            codecPrivate ?: throw ParserException.createForMalformedContainer("Missing CodecPrivate for codec $codecId")

        private companion object {
            const val DISPLAY_UNIT_PIXELS = 0

            /**
             * The codec MIME type and initialization data of FourCC codec private data. If the
             * compression type is not supported, the MIME type is [MimeTypes.VIDEO_UNKNOWN] and the
             * initialization data null.
             */
            fun parseFourCcPrivate(buffer: ParsableByteArray): Pair<String, List<ByteArray>?> {
                try {
                    buffer.skipBytes(16) // size(4), width(4), height(4), planes(2), bitcount(2).
                    val compression = buffer.readLittleEndianUnsignedInt()
                    // BITMAPINFOHEADER is 40 bytes; what follows is the codec's own extra data.
                    val extra =
                        buffer.data.takeIf { it.size > BITMAPINFOHEADER_SIZE }?.copyOfRange(
                            BITMAPINFOHEADER_SIZE,
                            buffer.data.size,
                        )
                    if (compression in FOURCC_MPEG4_PART2) {
                        // DivX / Xvid are MPEG-4 Part 2 (the VOL header in the stream or the extra data).
                        return Pair(MimeTypes.VIDEO_MP4V, extra?.let { listOf(it) })
                    } else if (compression == FOURCC_COMPRESSION_WMV3) {
                        // VC-1 Simple / Main profile: its 4-byte STRUCT_C is the extra data.
                        return Pair(MimeTypes.VIDEO_WMV3, extra?.let { listOf(it) })
                    } else if (compression == FOURCC_COMPRESSION_H263) {
                        return Pair(MimeTypes.VIDEO_H263, null)
                    } else if (compression == FOURCC_COMPRESSION_VC1) {
                        // Search for the initialization data from the end of the BITMAPINFOHEADER. The
                        // last 20 bytes of which are: sizeImage(4), xPel/m (4), yPel/m (4), clrUsed(4),
                        // clrImportant(4).
                        val startOffset = buffer.getPosition() + 20
                        val bufferData = buffer.data
                        for (offset in startOffset until bufferData.size - 4) {
                            if (bufferData[offset].toInt() == 0x00 &&
                                bufferData[offset + 1].toInt() == 0x00 &&
                                bufferData[offset + 2].toInt() == 0x01 &&
                                bufferData[offset + 3].toInt() == 0x0F
                            ) {
                                // We've found the initialization data.
                                val initializationData = bufferData.copyOfRange(offset, bufferData.size)
                                return Pair(MimeTypes.VIDEO_VC1, listOf(initializationData))
                            }
                        }
                        throw ParserException.createForMalformedContainer(
                            "Failed to find FourCC VC1 initialization data",
                        )
                    }
                } catch (_: IndexOutOfBoundsException) {
                    throw ParserException.createForMalformedContainer("Error parsing FourCC private data")
                }

                logger.w { "Unknown FourCC. Setting mimeType to ${MimeTypes.VIDEO_UNKNOWN}" }
                return Pair(MimeTypes.VIDEO_UNKNOWN, null)
            }

            /** The initialization data of a Vorbis track from its codec private data. */
            fun parseVorbisCodecPrivate(codecPrivate: ByteArray): List<ByteArray> {
                try {
                    if (codecPrivate[0].toInt() != 0x02) {
                        throw ParserException.createForMalformedContainer("Error parsing vorbis codec private")
                    }
                    var offset = 1
                    var vorbisInfoLength = 0
                    while ((codecPrivate[offset].toInt() and 0xFF) == 0xFF) {
                        vorbisInfoLength += 0xFF
                        offset++
                    }
                    vorbisInfoLength += codecPrivate[offset++].toInt() and 0xFF

                    var vorbisSkipLength = 0
                    while ((codecPrivate[offset].toInt() and 0xFF) == 0xFF) {
                        vorbisSkipLength += 0xFF
                        offset++
                    }
                    vorbisSkipLength += codecPrivate[offset++].toInt() and 0xFF

                    if (codecPrivate[offset].toInt() != 0x01) {
                        throw ParserException.createForMalformedContainer("Error parsing vorbis codec private")
                    }
                    val vorbisInfo = codecPrivate.copyOfRange(offset, offset + vorbisInfoLength)
                    offset += vorbisInfoLength
                    if (codecPrivate[offset].toInt() != 0x03) {
                        throw ParserException.createForMalformedContainer("Error parsing vorbis codec private")
                    }
                    offset += vorbisSkipLength
                    if (codecPrivate[offset].toInt() != 0x05) {
                        throw ParserException.createForMalformedContainer("Error parsing vorbis codec private")
                    }
                    val vorbisBooks = codecPrivate.copyOfRange(offset, codecPrivate.size)
                    return listOf(vorbisInfo, vorbisBooks)
                } catch (_: IndexOutOfBoundsException) {
                    throw ParserException.createForMalformedContainer("Error parsing vorbis codec private")
                }
            }

            /** Parses an MS/ACM codec private, returning whether it indicates PCM audio. */
            fun parseMsAcmCodecPrivate(buffer: ParsableByteArray): Boolean {
                try {
                    val formatTag = buffer.readLittleEndianUnsignedShort()
                    return when (formatTag) {
                        WAVE_FORMAT_PCM -> true
                        WAVE_FORMAT_EXTENSIBLE -> {
                            buffer.setPosition(WAVE_FORMAT_SIZE + 6) // unionSamples(2), channelMask(4)
                            buffer.readLong() == WAVE_SUBFORMAT_PCM_MOST_SIGNIFICANT_BITS &&
                                buffer.readLong() == WAVE_SUBFORMAT_PCM_LEAST_SIGNIFICANT_BITS
                        }
                        else -> false
                    }
                } catch (_: IndexOutOfBoundsException) {
                    throw ParserException.createForMalformedContainer("Error parsing MS/ACM codec private")
                } catch (_: IllegalArgumentException) {
                    // ParsableByteArray.setPosition past the limit: Media3 throws an
                    // ArrayIndexOutOfBoundsException from the read that follows instead.
                    throw ParserException.createForMalformedContainer("Error parsing MS/ACM codec private")
                }
            }
        }
    }

    /** A cue point of one track. */
    private class CuePointData(
        /** The timestamp of the cue point, in microseconds. */
        val timeUs: Long,
        /** The absolute byte offset of the start of the cluster containing this cue point. */
        val clusterPosition: Long,
        /**
         * The relative byte offset of the cue point's data block within its cluster. For seeking,
         * [clusterPosition] is used, to prevent A/V desync.
         */
        val relativePosition: Long,
    )

    companion object {
        /**
         * Flag to disable seeking for cues. Normally the extractor seeks to the cues element if its
         * position is specified in the seek head and if it's after the first cluster. With this flag,
         * cues after the first cluster leave the media unseekable.
         */
        const val FLAG_DISABLE_SEEK_FOR_CUES = 1

        private const val UNSET_ENTRY_ID = -1

        private const val BLOCK_STATE_START = 0
        private const val BLOCK_STATE_HEADER = 1
        private const val BLOCK_STATE_DATA = 2

        private const val DOC_TYPE_MATROSKA = "matroska"
        private const val DOC_TYPE_WEBM = "webm"
        private const val CODEC_ID_VP8 = "V_VP8"
        private const val CODEC_ID_VP9 = "V_VP9"
        private const val CODEC_ID_AV1 = "V_AV1"
        private const val CODEC_ID_MPEG2 = "V_MPEG2"
        private const val CODEC_ID_MPEG4_SP = "V_MPEG4/ISO/SP"
        private const val CODEC_ID_MPEG4_ASP = "V_MPEG4/ISO/ASP"
        private const val CODEC_ID_MPEG4_AP = "V_MPEG4/ISO/AP"
        private const val CODEC_ID_H264 = "V_MPEG4/ISO/AVC"
        private const val CODEC_ID_H265 = "V_MPEGH/ISO/HEVC"
        private const val CODEC_ID_FOURCC = "V_MS/VFW/FOURCC"
        private const val CODEC_ID_THEORA = "V_THEORA"
        private const val CODEC_ID_VORBIS = "A_VORBIS"
        private const val CODEC_ID_OPUS = "A_OPUS"
        private const val CODEC_ID_AAC = "A_AAC"
        private const val CODEC_ID_MP2 = "A_MPEG/L2"
        private const val CODEC_ID_MP3 = "A_MPEG/L3"
        private const val CODEC_ID_AC3 = "A_AC3"
        private const val CODEC_ID_E_AC3 = "A_EAC3"
        private const val CODEC_ID_TRUEHD = "A_TRUEHD"
        private const val CODEC_ID_DTS = "A_DTS"
        private const val CODEC_ID_DTS_EXPRESS = "A_DTS/EXPRESS"
        private const val CODEC_ID_DTS_LOSSLESS = "A_DTS/LOSSLESS"
        private const val CODEC_ID_FLAC = "A_FLAC"
        private const val CODEC_ID_ACM = "A_MS/ACM"
        private const val CODEC_ID_PCM_INT_LIT = "A_PCM/INT/LIT"
        private const val CODEC_ID_PCM_INT_BIG = "A_PCM/INT/BIG"
        private const val CODEC_ID_PCM_FLOAT = "A_PCM/FLOAT/IEEE"
        private const val CODEC_ID_SUBRIP = "S_TEXT/UTF8"
        private const val CODEC_ID_ASS = "S_TEXT/ASS"
        private const val CODEC_ID_SSA = "S_TEXT/SSA"
        private const val CODEC_ID_VTT = "S_TEXT/WEBVTT"
        private const val CODEC_ID_VOBSUB = "S_VOBSUB"
        private const val CODEC_ID_PGS = "S_HDMV/PGS"
        private const val CODEC_ID_DVBSUB = "S_DVBSUB"

        private const val VORBIS_MAX_INPUT_SIZE = 8192
        private const val OPUS_MAX_INPUT_SIZE = 5760

        private const val ID_EBML = 0x1A45DFA3
        private const val ID_EBML_READ_VERSION = 0x42F7
        private const val ID_DOC_TYPE = 0x4282
        private const val ID_DOC_TYPE_READ_VERSION = 0x4285
        private const val ID_SEGMENT = 0x18538067
        private const val ID_SEGMENT_INFO = 0x1549A966 // Also Media3's ID_INFO.
        private const val ID_SEEK_HEAD = 0x114D9B74
        private const val ID_SEEK = 0x4DBB
        private const val ID_SEEK_ID = 0x53AB
        private const val ID_SEEK_POSITION = 0x53AC
        private const val ID_TIMECODE_SCALE = 0x2AD7B1
        private const val ID_DURATION = 0x4489
        private const val ID_CLUSTER = 0x1F43B675
        private const val ID_TIME_CODE = 0xE7
        private const val ID_SIMPLE_BLOCK = 0xA3
        private const val ID_BLOCK_GROUP = 0xA0
        private const val ID_BLOCK = 0xA1
        private const val ID_BLOCK_DURATION = 0x9B
        private const val ID_BLOCK_ADDITIONS = 0x75A1
        private const val ID_BLOCK_MORE = 0xA6
        private const val ID_BLOCK_ADD_ID = 0xEE
        private const val ID_BLOCK_ADDITIONAL = 0xA5
        private const val ID_REFERENCE_BLOCK = 0xFB
        private const val ID_TRACKS = 0x1654AE6B
        private const val ID_TRACK_ENTRY = 0xAE
        private const val ID_TRACK_NUMBER = 0xD7
        private const val ID_TRACK_TYPE = 0x83
        private const val ID_FLAG_DEFAULT = 0x88
        private const val ID_FLAG_FORCED = 0x55AA
        private const val ID_DEFAULT_DURATION = 0x23E383
        private const val ID_MAX_BLOCK_ADDITION_ID = 0x55EE
        private const val ID_NAME = 0x536E
        private const val ID_CODEC_ID = 0x86
        private const val ID_CODEC_PRIVATE = 0x63A2
        private const val ID_CODEC_DELAY = 0x56AA
        private const val ID_SEEK_PRE_ROLL = 0x56BB
        private const val ID_DISCARD_PADDING = 0x75A2
        private const val ID_VIDEO = 0xE0
        private const val ID_PIXEL_WIDTH = 0xB0
        private const val ID_PIXEL_HEIGHT = 0xBA
        private const val ID_DISPLAY_WIDTH = 0x54B0
        private const val ID_DISPLAY_HEIGHT = 0x54BA
        private const val ID_DISPLAY_UNIT = 0x54B2
        private const val ID_AUDIO = 0xE1
        private const val ID_CHANNELS = 0x9F
        private const val ID_AUDIO_BIT_DEPTH = 0x6264
        private const val ID_SAMPLING_FREQUENCY = 0xB5
        private const val ID_CONTENT_ENCODINGS = 0x6D80
        private const val ID_CONTENT_ENCODING = 0x6240
        private const val ID_CONTENT_ENCODING_ORDER = 0x5031
        private const val ID_CONTENT_ENCODING_SCOPE = 0x5032
        private const val ID_CONTENT_COMPRESSION = 0x5034
        private const val ID_CONTENT_COMPRESSION_ALGORITHM = 0x4254
        private const val ID_CONTENT_COMPRESSION_SETTINGS = 0x4255
        private const val ID_CONTENT_ENCRYPTION = 0x5035
        private const val ID_CUES = 0x1C53BB6B
        private const val ID_CHAPTERS = 0x1043A770
        private const val ID_EDITION_ENTRY = 0x45B9
        private const val ID_EDITION_FLAG_DEFAULT = 0x45DB
        private const val ID_CHAPTER_ATOM = 0xB6
        private const val ID_CHAPTER_TIME_START = 0x91
        private const val ID_CHAPTER_TIME_END = 0x92
        private const val ID_CHAPTER_FLAG_HIDDEN = 0x98
        private const val ID_CHAPTER_FLAG_ENABLED = 0x4598
        private const val ID_CHAPTER_DISPLAY = 0x80
        private const val ID_CHAP_STRING = 0x85
        private const val ID_CUE_POINT = 0xBB
        private const val ID_CUE_TIME = 0xB3
        private const val ID_CUE_TRACK = 0xF7
        private const val ID_CUE_TRACK_POSITIONS = 0xB7
        private const val ID_CUE_CLUSTER_POSITION = 0xF1
        private const val ID_CUE_RELATIVE_POSITION = 0xF0
        private const val ID_LANGUAGE = 0x22B59C
        private const val ID_PROJECTION = 0x7670
        private const val ID_PROJECTION_TYPE = 0x7671
        private const val ID_PROJECTION_POSE_YAW = 0x7673
        private const val ID_PROJECTION_POSE_PITCH = 0x7674
        private const val ID_PROJECTION_POSE_ROLL = 0x7675
        private const val ID_STEREO_MODE = 0x53B8

        /** BlockAddID value for ITU T.35 metadata in a VP9 track. */
        private const val BLOCK_ADDITIONAL_ID_VP9_ITU_T_35 = 4

        private const val LACING_NONE = 0
        private const val LACING_XIPH = 1
        private const val LACING_FIXED_SIZE = 2
        private const val LACING_EBML = 3

        private const val FOURCC_COMPRESSION_DIVX = 0x58564944L
        private const val FOURCC_COMPRESSION_WMV3 = 0x33564D57L
        private const val BITMAPINFOHEADER_SIZE = 40

        /** DIVX, divx, DX50, XVID, xvid, FMP4, MP4V, mp4v. */
        private val FOURCC_MPEG4_PART2 =
            setOf(
                FOURCC_COMPRESSION_DIVX,
                0x78766964L,
                0x30355844L,
                0x44495658L,
                0x64697678L,
                0x34504D46L,
                0x5634504DL,
                0x7634706DL,
            )
        private const val FOURCC_COMPRESSION_H263 = 0x33363248L
        private const val FOURCC_COMPRESSION_VC1 = 0x31435657L

        // Media3's C.PROJECTION_* values.
        private const val PROJECTION_RECTANGULAR = 0
        private const val PROJECTION_EQUIRECTANGULAR = 1
        private const val PROJECTION_CUBEMAP = 2
        private const val PROJECTION_MESH = 3

        /**
         * The prefix that must be added to each SubRip sample, equivalent to the UTF-8 string
         * "1\n00:00:00,000 --> 00:00:00,000\n".
         *
         * The display time of each subtitle is passed as `timeUs` to
         * [TrackOutput.sampleMetadata]. The start and end timecodes in this template are relative to
         * `timeUs`. Hence the start timecode is always zero. The 12 byte end timecode starting at
         * [SUBRIP_PREFIX_END_TIMECODE_OFFSET] is a placeholder replaced with the subtitle's duration.
         */
        private val SUBRIP_PREFIX = "1\n00:00:00,000 --> 00:00:00,000\n".encodeToByteArray()

        /** The byte offset of the end timecode in [SUBRIP_PREFIX]. */
        private const val SUBRIP_PREFIX_END_TIMECODE_OFFSET = 19

        /** Divides a time in microseconds into the last value of a SubRip timecode (milliseconds). */
        private const val SUBRIP_TIMECODE_LAST_VALUE_SCALING_FACTOR = 1000L

        /** Matroska specific format line for SSA subtitles. */
        private val SSA_DIALOGUE_FORMAT =
            "Format: Start, End, ReadOrder, Layer, Style, Name, MarginL, MarginR, MarginV, Effect, Text"
                .encodeToByteArray()

        /**
         * The prefix that must be added to each SSA sample, equivalent to the UTF-8 string
         * "Dialogue: 0:00:00:00,0:00:00:00,". See [SUBRIP_PREFIX] for the timecodes.
         */
        private val SSA_PREFIX = "Dialogue: 0:00:00:00,0:00:00:00,".encodeToByteArray()

        /** The byte offset of the end timecode in [SSA_PREFIX]. */
        private const val SSA_PREFIX_END_TIMECODE_OFFSET = 21

        /** Divides a time in microseconds into the last value of an SSA timecode (1/100ths of a second). */
        private const val SSA_TIMECODE_LAST_VALUE_SCALING_FACTOR = 10_000L

        /**
         * The prefix that must be added to each VTT sample, equivalent to the UTF-8 string
         * "WEBVTT\n\n00:00:00.000 --> 00:00:00.000\n". See [SUBRIP_PREFIX] for the timecodes.
         */
        private val VTT_PREFIX = "WEBVTT\n\n00:00:00.000 --> 00:00:00.000\n".encodeToByteArray()

        /** The byte offset of the end timecode in [VTT_PREFIX]. */
        private const val VTT_PREFIX_END_TIMECODE_OFFSET = 25

        /** Divides a time in microseconds into the last value of a VTT timecode (milliseconds). */
        private const val VTT_TIMECODE_LAST_VALUE_SCALING_FACTOR = 1000L

        /** The length in bytes of a WAVEFORMATEX structure. */
        private const val WAVE_FORMAT_SIZE = 18

        /** Format tag indicating a WAVEFORMATEXTENSIBLE structure. */
        private const val WAVE_FORMAT_EXTENSIBLE = 0xFFFE

        /** Format tag for PCM. */
        private const val WAVE_FORMAT_PCM = 1

        /** Sub format for PCM (the UUID 00000001-0000-1000-8000-00aa00389b71). */
        private const val WAVE_SUBFORMAT_PCM_MOST_SIGNIFICANT_BITS = 0x0100000000001000L
        private val WAVE_SUBFORMAT_PCM_LEAST_SIGNIFICANT_BITS = 0x800000AA00389B71UL.toLong()

        /** Some HTC devices signal rotation in track names. */
        private val TRACK_NAME_TO_ROTATION_DEGREES =
            mapOf(
                "htc_video_rotA-000" to 0,
                "htc_video_rotA-090" to 90,
                "htc_video_rotA-180" to 180,
                "htc_video_rotA-270" to 270,
            )

        private val SUPPORTED_CODEC_IDS =
            setOf(
                CODEC_ID_VP8,
                CODEC_ID_VP9,
                CODEC_ID_AV1,
                CODEC_ID_MPEG2,
                CODEC_ID_MPEG4_SP,
                CODEC_ID_MPEG4_ASP,
                CODEC_ID_MPEG4_AP,
                CODEC_ID_H264,
                CODEC_ID_H265,
                CODEC_ID_FOURCC,
                CODEC_ID_THEORA,
                CODEC_ID_OPUS,
                CODEC_ID_VORBIS,
                CODEC_ID_AAC,
                CODEC_ID_MP2,
                CODEC_ID_MP3,
                CODEC_ID_AC3,
                CODEC_ID_E_AC3,
                CODEC_ID_TRUEHD,
                CODEC_ID_DTS,
                CODEC_ID_DTS_EXPRESS,
                CODEC_ID_DTS_LOSSLESS,
                CODEC_ID_FLAC,
                CODEC_ID_ACM,
                CODEC_ID_PCM_INT_LIT,
                CODEC_ID_PCM_INT_BIG,
                CODEC_ID_PCM_FLOAT,
                CODEC_ID_SUBRIP,
                CODEC_ID_ASS,
                CODEC_ID_SSA,
                CODEC_ID_VTT,
                CODEC_ID_VOBSUB,
                CODEC_ID_PGS,
                CODEC_ID_DVBSUB,
            )

        private fun isCodecSupported(codecId: String): Boolean = codecId in SUPPORTED_CODEC_IDS

        /** Media3's `MimeTypes.isAudio`. */
        private fun isAudioMimeType(mimeType: String): Boolean = mimeType.substringBefore('/') == "audio"

        /** Media3's `MimeTypes.isVideo`. */
        private fun isVideoMimeType(mimeType: String): Boolean = mimeType.substringBefore('/') == "video"

        /**
         * An array that can store (at least) [length] elements: [array] itself if large enough,
         * else a new one.
         */
        private fun ensureArrayCapacity(
            array: IntArray,
            length: Int,
        ): IntArray =
            if (array.size >= length) {
                array
            } else {
                // Double the size to avoid allocating constantly if the required length increases gradually.
                IntArray(maxOf(array.size * 2, length))
            }

        /** [value] as 8 little endian bytes (Media3's `ByteBuffer.order(LITTLE_ENDIAN).putLong`). */
        private fun longToLittleEndian(value: Long): ByteArray = ByteArray(8) { (value ushr (8 * it)).toByte() }

        /** Overwrites the end timecode in [subtitleData] with the formatted [durationUs]. */
        private fun setSubtitleEndTime(
            codecId: String,
            durationUs: Long,
            subtitleData: ByteArray,
        ) {
            val endTimecode: ByteArray
            val endTimecodeOffset: Int
            when (codecId) {
                CODEC_ID_SUBRIP -> {
                    endTimecode =
                        formatSubtitleTimecode(durationUs, ',', 2, 3, SUBRIP_TIMECODE_LAST_VALUE_SCALING_FACTOR)
                    endTimecodeOffset = SUBRIP_PREFIX_END_TIMECODE_OFFSET
                }
                CODEC_ID_ASS, CODEC_ID_SSA -> {
                    endTimecode = formatSubtitleTimecode(durationUs, ':', 1, 2, SSA_TIMECODE_LAST_VALUE_SCALING_FACTOR)
                    endTimecodeOffset = SSA_PREFIX_END_TIMECODE_OFFSET
                }
                CODEC_ID_VTT -> {
                    endTimecode = formatSubtitleTimecode(durationUs, '.', 2, 3, VTT_TIMECODE_LAST_VALUE_SCALING_FACTOR)
                    endTimecodeOffset = VTT_PREFIX_END_TIMECODE_OFFSET
                }
                else -> throw IllegalArgumentException("Not a text codec: $codecId")
            }
            endTimecode.copyInto(subtitleData, endTimecodeOffset)
        }

        /**
         * Formats [timeUs] as `hours:minutes:seconds<lastSeparator>last`, hours padded to
         * [hoursWidth] digits and the last value to [lastWidth] digits: Media3's `String.format`
         * patterns `%02d:%02d:%02d,%03d` (SubRip), `%01d:%02d:%02d:%02d` (SSA), `%02d:%02d:%02d.%03d`
         * (VTT).
         */
        private fun formatSubtitleTimecode(
            timeUs: Long,
            lastSeparator: Char,
            hoursWidth: Int,
            lastWidth: Int,
            lastTimecodeValueScalingFactor: Long,
        ): ByteArray {
            require(timeUs != C.TIME_UNSET)
            var remainingUs = timeUs
            val hours = (remainingUs / (3600 * C.MICROS_PER_SECOND)).toInt()
            remainingUs -= hours * 3600L * C.MICROS_PER_SECOND
            val minutes = (remainingUs / (60 * C.MICROS_PER_SECOND)).toInt()
            remainingUs -= minutes * 60L * C.MICROS_PER_SECOND
            val seconds = (remainingUs / C.MICROS_PER_SECOND).toInt()
            remainingUs -= seconds * C.MICROS_PER_SECOND
            val lastValue = (remainingUs / lastTimecodeValueScalingFactor).toInt()
            return (
                pad(hours, hoursWidth) + ":" + pad(minutes, 2) + ":" + pad(seconds, 2) + lastSeparator +
                    pad(lastValue, lastWidth)
            ).encodeToByteArray()
        }

        /** `String.format("%0<width>d", value)`. */
        private fun pad(
            value: Int,
            width: Int,
        ): String =
            if (value <
                0
            ) {
                "-" + (-value).toString().padStart(width - 1, '0')
            } else {
                value.toString().padStart(width, '0')
            }

        /**
         * Media3's MatroskaSeekMap reduced to its chunk index: the primary seek track's cues as a
         * [ChunkIndex], or an unseekable map when that track has none.
         */
        private fun buildSeekMap(
            perTrackCues: Map<Int, List<CuePointData>>,
            durationUs: Long,
            primarySeekTrackNumber: Int,
            segmentContentPosition: Long,
            segmentContentSize: Long,
        ): SeekMap {
            val primaryTrackCuePoints = perTrackCues[primarySeekTrackNumber]
            if (primaryTrackCuePoints.isNullOrEmpty()) {
                return SeekMap.Unseekable(durationUs)
            }

            val cuePointsSize = primaryTrackCuePoints.size
            var sizes = IntArray(cuePointsSize)
            var offsets = LongArray(cuePointsSize)
            var durationsUs = LongArray(cuePointsSize)
            var timesUs = LongArray(cuePointsSize)

            for (i in 0 until cuePointsSize) {
                val cue = primaryTrackCuePoints[i]
                timesUs[i] = cue.timeUs
                offsets[i] = cue.clusterPosition
            }

            for (i in 0 until cuePointsSize - 1) {
                sizes[i] = (offsets[i + 1] - offsets[i]).toInt()
                durationsUs[i] = timesUs[i + 1] - timesUs[i]
            }

            // Start from the last cue point and move backward until a valid duration is found.
            var lastValidIndex = cuePointsSize - 1
            while (lastValidIndex > 0 && timesUs[lastValidIndex] >= durationUs) {
                lastValidIndex--
            }

            // Calculate sizes and durations for the last valid index.
            sizes[lastValidIndex] = (segmentContentPosition + segmentContentSize - offsets[lastValidIndex]).toInt()
            durationsUs[lastValidIndex] = durationUs - timesUs[lastValidIndex]

            // If trailing cue points were found, truncate the arrays to the last valid index.
            if (lastValidIndex < cuePointsSize - 1) {
                logger.w { "Discarding trailing cue points with timestamps greater than total duration." }
                sizes = sizes.copyOf(lastValidIndex + 1)
                offsets = offsets.copyOf(lastValidIndex + 1)
                durationsUs = durationsUs.copyOf(lastValidIndex + 1)
                timesUs = timesUs.copyOf(lastValidIndex + 1)
            }

            return ChunkIndex(sizes, offsets, durationsUs, timesUs)
        }
    }
}
