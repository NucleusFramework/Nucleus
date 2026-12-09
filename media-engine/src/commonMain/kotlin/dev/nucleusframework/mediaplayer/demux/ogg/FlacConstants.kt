// Ported from AndroidX Media3 1.10.1 (androidx.media3.extractor.flac.FlacConstants), Apache License 2.0.
// Nothing left out.
package dev.nucleusframework.mediaplayer.demux.ogg

/** Constants of the FLAC format. */
internal object FlacConstants {
    /** Size of the FLAC stream marker in bytes. */
    const val STREAM_MARKER_SIZE = 4

    /** Size of the header of a FLAC metadata block in bytes. */
    const val METADATA_BLOCK_HEADER_SIZE = 4

    /** Size of the FLAC stream info block (header included) in bytes. */
    const val STREAM_INFO_BLOCK_SIZE = 38

    /** Minimum size of a FLAC frame header in bytes. */
    const val MIN_FRAME_HEADER_SIZE = 6

    /** Maximum size of a FLAC frame header in bytes. */
    const val MAX_FRAME_HEADER_SIZE = 16

    /** Stream info metadata block type. */
    const val METADATA_TYPE_STREAM_INFO = 0

    /** Seek table metadata block type. */
    const val METADATA_TYPE_SEEK_TABLE = 3

    /** Vorbis comment metadata block type. */
    const val METADATA_TYPE_VORBIS_COMMENT = 4

    /** Picture metadata block type. */
    const val METADATA_TYPE_PICTURE = 6
}
