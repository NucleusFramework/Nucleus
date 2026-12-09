package dev.nucleusframework.mediaplayer.demux

import dev.nucleusframework.mediaplayer.demux.flv.FlvExtractor
import dev.nucleusframework.mediaplayer.demux.mkv.MatroskaExtractor
import dev.nucleusframework.mediaplayer.demux.ogg.OggExtractor

/**
 * The containers [Demuxer] reads, in sniffing order. Instantiated directly: no reflection
 * (Media3's `DefaultExtractorsFactory` loads its extensions with `Class.forName`).
 */
internal object DemuxerFormats {
    val all: List<Pair<String, () -> Extractor>> =
        listOf(
            "Matroska" to { MatroskaExtractor() },
            "Ogg" to { OggExtractor() },
            "FLV" to { FlvExtractor() },
        )
}
