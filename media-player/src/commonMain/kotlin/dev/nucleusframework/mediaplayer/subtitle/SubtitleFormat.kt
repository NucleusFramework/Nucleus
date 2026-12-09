package dev.nucleusframework.mediaplayer.subtitle

/** The subtitle file formats the player reads. */
internal enum class SubtitleFormat {
    SRT,
    WEBVTT,
    SSA,
    TTML,
    PGS,
    SCC,
}

/**
 * Picks the format of a subtitle file from its content first (the magic of PGS, the header of
 * ASS / SSA, WebVTT and SCC, the root of TTML), then from the extension of [src], then SRT.
 */
internal fun detectSubtitleFormat(
    src: String,
    bytes: ByteArray,
): SubtitleFormat {
    if (bytes.size >= 2 && bytes[0] == 'P'.code.toByte() && bytes[1] == 'G'.code.toByte()) return SubtitleFormat.PGS
    val head = decodeSubtitleText(bytes.copyOf(minOf(bytes.size, SNIFF_BYTES))).trimStart()
    when {
        head.startsWith("WEBVTT") -> return SubtitleFormat.WEBVTT
        head.startsWith("[Script Info]", ignoreCase = true) -> return SubtitleFormat.SSA
        head.startsWith("Scenarist_SCC") -> return SubtitleFormat.SCC
        head.startsWith("<?xml") || head.startsWith("<tt") -> if ("<tt" in head) return SubtitleFormat.TTML
    }
    return when (src.substringBefore('?').substringAfterLast('.', "").lowercase()) {
        "vtt" -> SubtitleFormat.WEBVTT
        "ass", "ssa" -> SubtitleFormat.SSA
        "ttml", "dfxp", "xml" -> SubtitleFormat.TTML
        "sup" -> SubtitleFormat.PGS
        "scc" -> SubtitleFormat.SCC
        else -> SubtitleFormat.SRT
    }
}

/** Parses a subtitle file of any supported format into cues. */
internal fun parseSubtitles(
    src: String,
    bytes: ByteArray,
): SubtitleCueList =
    when (detectSubtitleFormat(src, bytes)) {
        SubtitleFormat.PGS -> PgsParser.parse(bytes)
        SubtitleFormat.SRT -> SrtParser.parse(decodeSubtitleText(bytes))
        SubtitleFormat.WEBVTT -> WebVttParser.parse(decodeSubtitleText(bytes))
        SubtitleFormat.SSA -> SsaParser.parse(decodeSubtitleText(bytes))
        SubtitleFormat.TTML -> TtmlParser.parse(decodeSubtitleText(bytes))
        SubtitleFormat.SCC -> SccParser.parse(decodeSubtitleText(bytes))
    }

private const val SNIFF_BYTES = 512
