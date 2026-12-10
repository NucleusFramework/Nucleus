package dev.nucleusframework.mediaplayer.subtitle

import dev.nucleusframework.mediaplayer.InternalMediaPlayerApi

/**
 * The subtitle file parsers `media-engine` holds (they also decode the subtitle tracks of the
 * demuxed engine), for `media-player`'s file loader.
 */
@InternalMediaPlayerApi
public object SubtitleDecoders {
    /** An ASS / SSA script. */
    public fun ssa(content: String): SubtitleCueList = SsaParser.parse(content)

    /** A TTML / DFXP document. */
    public fun ttml(content: String): SubtitleCueList = TtmlParser.parse(content)

    /** A `.sup` file of PGS display sets. */
    public fun pgs(bytes: ByteArray): SubtitleCueList = PgsParser.parse(bytes)

    /** CEA-608 captions in Scenarist SCC. */
    public fun scc(content: String): SubtitleCueList = SccParser.parse(content)
}
