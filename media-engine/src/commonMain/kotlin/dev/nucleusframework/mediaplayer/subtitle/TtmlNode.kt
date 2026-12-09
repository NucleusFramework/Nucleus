// A port of Media3's format state machine: kept close to the original.
@file:Suppress("MagicNumber", "ComplexCondition", "LoopWithTooManyJumpStatements", "NestedBlockDepth")

package dev.nucleusframework.mediaplayer.subtitle

import kotlin.math.abs

/** A time the TTML document does not set. */
internal const val TTML_TIME_UNSET: Long = Long.MIN_VALUE

/**
 * An element or a run of text of the TTML body, Media3's `TtmlNode`. Times are absolute, in
 * microseconds, or [TTML_TIME_UNSET].
 */
internal class TtmlNode private constructor(
    internal val tag: String?,
    internal val text: String?,
    internal val startUs: Long,
    internal val endUs: Long,
    internal val style: TtmlStyle?,
    internal val styleIds: List<String>?,
    internal val regionId: String,
    internal val parent: TtmlNode?,
) {
    internal val children: MutableList<TtmlNode> = ArrayList()

    /** Whether the node shows at [timeUs]: begin inclusive, end exclusive, unset bounds open. */
    internal fun isActive(timeUs: Long): Boolean =
        (startUs == TTML_TIME_UNSET || startUs <= timeUs) && (endUs == TTML_TIME_UNSET || timeUs < endUs)

    /** Adds the begin and end times of every `<p>` and of what it contains to [out]. */
    internal fun collectEventTimes(
        out: MutableSet<Long>,
        descendsParagraph: Boolean,
    ) {
        val isParagraph = tag == TAG_P
        if (descendsParagraph || isParagraph) {
            if (startUs != TTML_TIME_UNSET) out += startUs
            if (endUs != TTML_TIME_UNSET) out += endUs
        }
        for (child in children) child.collectEventTimes(out, descendsParagraph || isParagraph)
    }

    internal companion object {
        const val TAG_TT: String = "tt"
        const val TAG_HEAD: String = "head"
        const val TAG_BODY: String = "body"
        const val TAG_DIV: String = "div"
        const val TAG_P: String = "p"
        const val TAG_SPAN: String = "span"
        const val TAG_BR: String = "br"
        const val TAG_STYLE: String = "style"
        const val TAG_STYLING: String = "styling"
        const val TAG_LAYOUT: String = "layout"
        const val TAG_REGION: String = "region"
        const val TAG_METADATA: String = "metadata"
        const val TAG_IMAGE: String = "image"
        const val TAG_DATA: String = "data"
        const val TAG_INFORMATION: String = "information"

        /** A text node, with Media3's space policy applied to [text]. */
        fun textNode(
            text: String,
            parent: TtmlNode,
        ): TtmlNode =
            TtmlNode(
                tag = null,
                text = applyTextElementSpacePolicy(text),
                startUs = TTML_TIME_UNSET,
                endUs = TTML_TIME_UNSET,
                style = null,
                styleIds = null,
                regionId = TTML_ANONYMOUS_REGION_ID,
                parent = parent,
            )

        /** An element node. */
        fun element(
            tag: String,
            startUs: Long,
            endUs: Long,
            style: TtmlStyle?,
            styleIds: List<String>?,
            regionId: String,
            parent: TtmlNode?,
        ): TtmlNode = TtmlNode(tag, null, startUs, endUs, style, styleIds, regionId, parent)

        private val SPACES_AROUND_LINE_FEED = Regex(" *\n *")
        private val WHITESPACE_RUN = Regex("[ \t\u000B\u000C\r]+")

        /**
         * Media3's `TtmlRenderUtil.applyTextElementSpacePolicy`: line feeds become spaces, runs of
         * whitespace collapse to one space.
         */
        fun applyTextElementSpacePolicy(text: String): String =
            text
                .replace("\r\n", "\n")
                .replace(SPACES_AROUND_LINE_FEED, "\n")
                .replace('\n', ' ')
                .replace(WHITESPACE_RUN, " ")
    }
}

/**
 * Turns a parsed TTML tree into cues, the way Media3's `TtmlNode.getCues` and
 * `LegacySubtitleUtil` do: the timeline is cut at every event time, and each interval gets one
 * cue per region with something to show.
 *
 * Styles are flattened: Media3 nests Android spans, here every character takes the styles of its
 * ancestors folded from the root, the innermost winning, and runs of equal style become one
 * [SubtitleSpan].
 */
internal class TtmlRenderer(
    private val root: TtmlNode,
    private val globalStyles: Map<String, TtmlStyle>,
    private val regions: Map<String, TtmlRegion>,
    private val cellRows: Int,
    private val rootExtentHeight: Float?,
) {
    private val resolvedStyles = HashMap<TtmlNode, TtmlStyle?>()
    private val deletedOwners = HashMap<TtmlNode, Boolean>()

    /** All the cues of the document, in time order. */
    internal fun render(): List<SubtitleCue> {
        val eventTimes = HashSet<Long>().also { root.collectEventTimes(it, descendsParagraph = false) }.sorted()
        if (eventTimes.isEmpty()) return emptyList()
        val cues = ArrayList<SubtitleCue>()
        val lastCueByRegion = HashMap<String, Int>()

        fun emit(
            startUs: Long,
            endUs: Long?,
        ) {
            val startMs = startUs / 1000
            val endMs = endUs?.let { it / 1000 } ?: Long.MAX_VALUE
            if (endMs <= startMs) return
            for ((regionId, content) in cuesAt(startUs)) {
                val previousIndex = lastCueByRegion[regionId]
                val previous = if (previousIndex != null) cues[previousIndex] else null
                if (previousIndex != null &&
                    previous != null &&
                    previous.endTime == startMs &&
                    previous.text == content.text &&
                    previous.spans == content.spans &&
                    previous.layout == content.layout
                ) {
                    // The same content goes on: extend the cue instead of cutting it.
                    cues[previousIndex] = previous.copy(endTime = endMs)
                } else {
                    lastCueByRegion[regionId] = cues.size
                    cues += SubtitleCue(startMs, endMs, content.text, content.spans, content.layout)
                }
            }
        }

        // Content without a begin is active before the first event time.
        if (eventTimes.first() > 0) emit(0, eventTimes.first())
        for (i in eventTimes.indices) emit(eventTimes[i], eventTimes.getOrNull(i + 1))
        return cues
    }

    /** One content per region active at [timeUs], sorted by region id as Media3's `TreeMap`. */
    private fun cuesAt(timeUs: Long): List<Pair<String, RegionContent>> {
        val outputs = HashMap<String, RegionOutput>()
        traverseForText(root, timeUs, descendsParagraph = false, inheritedRegion = root.regionId, outputs = outputs)
        return outputs.keys.sorted().mapNotNull { regionId ->
            buildContent(regionId, outputs.getValue(regionId))?.let { regionId to it }
        }
    }

    private fun traverseForText(
        node: TtmlNode,
        timeUs: Long,
        descendsParagraph: Boolean,
        inheritedRegion: String,
        outputs: MutableMap<String, RegionOutput>,
    ) {
        if (node.tag == TtmlNode.TAG_METADATA) return
        val region = if (node.regionId == TTML_ANONYMOUS_REGION_ID) inheritedRegion else node.regionId
        val text = node.text
        when {
            text != null && descendsParagraph -> {
                val owner = node.parent ?: return
                val output = outputs.getOrPut(region) { RegionOutput() }
                for (c in text) output.append(c, owner)
            }

            node.tag == TtmlNode.TAG_BR && descendsParagraph -> {
                outputs.getOrPut(region) { RegionOutput() }.append('\n', node)
            }

            node.isActive(timeUs) -> {
                val isParagraph = node.tag == TtmlNode.TAG_P
                val startLengths = if (isParagraph) outputs.mapValues { it.value.length } else emptyMap()
                for (child in node.children) {
                    traverseForText(child, timeUs, descendsParagraph || isParagraph, region, outputs)
                }
                if (isParagraph) {
                    outputs.getOrPut(region) { RegionOutput() }.endParagraph(node)
                    // Media3 sets the alignment of every region the paragraph wrote into.
                    val alignment = paragraphAlignment(node)
                    if (alignment != null) {
                        for ((id, output) in outputs) {
                            if (output.length != (startLengths[id] ?: 0)) output.alignment = alignment
                        }
                    }
                }
            }
        }
    }

    /** The paragraph's `tts:textAlign`, else the nearest ancestor's (TTML inherits it). */
    private fun paragraphAlignment(paragraph: TtmlNode): SubtitleLayout.TextAlignment? {
        var node: TtmlNode? = paragraph
        while (node != null) {
            resolveStyle(node)?.textAlign?.let { return it }
            node = node.parent
        }
        return null
    }

    private fun buildContent(
        regionId: String,
        output: RegionOutput,
    ): RegionContent? {
        val chars = cleanUpText(output.chars.filterNot { isDeleted(it.owner) })
        if (chars.isEmpty()) return null
        val region = regions[regionId] ?: regions.getValue(TTML_ANONYMOUS_REGION_ID)
        val baseSize =
            if (region.isAnonymous ||
                region.textSize == SubtitleLayout.UNSET
            ) {
                DEFAULT_TEXT_SIZE
            } else {
                region.textSize
            }
        val styles = HashMap<TtmlNode, SpanStyle>()
        val spans = ArrayList<SubtitleSpan>()
        var start = 0
        while (start < chars.size) {
            val style =
                styles.getOrPut(
                    chars[start].owner,
                ) { spanStyle(chars[start].owner, baseSize, !region.isAnonymous) }
            var end = start + 1
            while (end < chars.size &&
                styles.getOrPut(chars[end].owner) { spanStyle(chars[end].owner, baseSize, !region.isAnonymous) } ==
                style
            ) {
                end++
            }
            style.toSpan(start, end)?.let(spans::add)
            start = end
        }
        val text = chars.joinToString(separator = "") { it.char.toString() }
        val alignment = output.alignment ?: SubtitleLayout.TextAlignment.CENTER
        val layout =
            if (region.isAnonymous) {
                SubtitleLayout(textAlignment = alignment)
            } else {
                SubtitleLayout(
                    line = region.line,
                    lineType = SubtitleLayout.LineType.FRACTION,
                    lineAnchor = region.lineAnchor,
                    position = region.position,
                    // Media3 leaves the position anchor unset, which its painter reads as the start.
                    positionAnchor = SubtitleLayout.Anchor.START,
                    size = region.width,
                    textAlignment = alignment,
                )
            }
        return RegionContent(text, spans, layout)
    }

    /** Style ids and inline style of [node] merged, Media3's `TtmlRenderUtil.resolveStyle`. */
    private fun resolveStyle(node: TtmlNode): TtmlStyle? =
        resolvedStyles.getOrPut(node) {
            val inline = node.style
            val ids = node.styleIds
            if (inline == null && ids == null) {
                null
            } else {
                val resolved = inline?.copy() ?: TtmlStyle()
                ids?.forEach { resolved.chain(globalStyles[it]) }
                resolved
            }
        }

    /** Whether text owned by [owner] is ruby text or a ruby delimiter, which Media3 deletes. */
    private fun isDeleted(owner: TtmlNode): Boolean =
        deletedOwners.getOrPut(owner) {
            var node: TtmlNode? = owner
            var deleted = false
            while (node != null && !deleted) {
                val rubyType = resolveStyle(node)?.rubyType
                deleted = rubyType == TtmlRubyType.TEXT || rubyType == TtmlRubyType.DELIMITER
                node = node.parent
            }
            deleted
        }

    /** The styles of [owner] and its ancestors folded from the root, the innermost winning. */
    private fun spanStyle(
        owner: TtmlNode,
        baseSize: Float,
        sizedByRegion: Boolean,
    ): SpanStyle {
        val chain = generateSequence(owner) { it.parent }.toList().asReversed()
        var bold = false
        var italic = false
        var underline = false
        var strikethrough = false
        var color: Int? = null
        var backgroundColor: Int? = null
        var fontFamily: String? = null
        var size = baseSize
        var sized = sizedByRegion
        for (node in chain) {
            val style = resolveStyle(node) ?: continue
            style.bold?.let { bold = it }
            style.italic?.let { italic = it }
            style.underline?.let { underline = it }
            style.linethrough?.let { strikethrough = it }
            style.fontColor?.let { color = it }
            style.backgroundColor?.let { backgroundColor = it }
            style.fontFamily?.let { fontFamily = it }
            val fontSize = style.fontSize ?: continue
            when (fontSize.unit) {
                TtmlFontSizeUnit.PIXEL ->
                    if (rootExtentHeight != null) {
                        size = fontSize.value / rootExtentHeight
                        sized = true
                    }

                TtmlFontSizeUnit.EM -> {
                    size *= fontSize.value
                    sized = true
                }

                TtmlFontSizeUnit.PERCENT -> {
                    size *= fontSize.value / 100f
                    sized = true
                }

                TtmlFontSizeUnit.CELL -> {
                    size = fontSize.value / cellRows
                    sized = true
                }

                TtmlFontSizeUnit.ROOT_HEIGHT -> {
                    size = fontSize.value / 100f
                    sized = true
                }
            }
        }
        val relativeSize = (size / DEFAULT_TEXT_SIZE).takeIf { sized && abs(it - 1f) > SIZE_EPSILON }
        return SpanStyle(bold, italic, underline, strikethrough, color, backgroundColor, relativeSize, fontFamily)
    }

    /** Media3's `TtmlNode.cleanUpText`: collapses spaces and trims every line. */
    private fun cleanUpText(input: List<OwnedChar>): List<OwnedChar> {
        val collapsed = input.filterIndexed { i, c -> !(c.char == ' ' && i > 0 && input[i - 1].char == ' ') }
        val noLeading =
            collapsed.filterIndexed {
                i,
                c,
                ->
                !(c.char == ' ' && (i == 0 || collapsed[i - 1].char == '\n'))
            }
        val noTrailing =
            noLeading.filterIndexed { i, c ->
                !(c.char == ' ' && (i == noLeading.lastIndex || noLeading[i + 1].char == '\n'))
            }
        return if (noTrailing.lastOrNull()?.char == '\n') noTrailing.dropLast(1) else noTrailing
    }

    private class OwnedChar(
        val char: Char,
        val owner: TtmlNode,
    )

    /** The text of one region being built, each character with the element that wrote it. */
    private class RegionOutput {
        val chars = ArrayList<OwnedChar>()
        var alignment: SubtitleLayout.TextAlignment? = null
        val length: Int get() = chars.size

        fun append(
            c: Char,
            owner: TtmlNode,
        ) {
            chars += OwnedChar(c, owner)
        }

        /** Media3's `endParagraph`: a line feed unless the paragraph wrote only spaces. */
        fun endParagraph(paragraph: TtmlNode) {
            val last = chars.lastOrNull { it.char != ' ' } ?: return
            if (last.char != '\n') append('\n', paragraph)
        }
    }

    private class RegionContent(
        val text: String,
        val spans: List<SubtitleSpan>,
        val layout: SubtitleLayout,
    )

    private data class SpanStyle(
        val bold: Boolean,
        val italic: Boolean,
        val underline: Boolean,
        val strikethrough: Boolean,
        val color: Int?,
        val backgroundColor: Int?,
        val relativeSize: Float?,
        val fontFamily: String?,
    ) {
        fun toSpan(
            start: Int,
            end: Int,
        ): SubtitleSpan? {
            val plain =
                !bold &&
                    !italic &&
                    !underline &&
                    !strikethrough &&
                    color == null &&
                    backgroundColor == null &&
                    relativeSize == null &&
                    fontFamily == null
            if (plain) return null
            return SubtitleSpan(
                start,
                end,
                bold,
                italic,
                underline,
                strikethrough,
                color,
                backgroundColor,
                relativeSize,
                fontFamily,
            )
        }
    }

    private companion object {
        /** Media3's default subtitle text size, as a fraction of the video height. */
        const val DEFAULT_TEXT_SIZE = 0.0533f
        const val SIZE_EPSILON = 1e-4f
    }
}
