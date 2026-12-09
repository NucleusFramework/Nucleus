// A port of Media3's format state machine: kept close to the original.
@file:Suppress(
    "MagicNumber",
    "ComplexCondition",
    "CyclomaticComplexMethod",
    "LoopWithTooManyJumpStatements",
    "NestedBlockDepth",
    "TooManyFunctions",
)

package dev.nucleusframework.mediaplayer.subtitle

/**
 * Parser for TTML (DFXP, IMSC, EBU-TT-D, SMPTE-TT text profiles), a port of Media3 1.10.1's
 * `TtmlParser` (Apache-2.0) to common Kotlin.
 *
 * Kept: frame, sub-frame and tick rates, clock and offset time expressions, begin / end / dur
 * inherited through the tree, referential and inline styles (colours, bold, italic, underline,
 * line-through, font size and family, text alignment), regions placed by `tts:origin`,
 * `tts:extent` and `tts:displayAlign`, `<br/>` and Media3's whitespace handling. One cue is
 * produced per time interval and region, as Media3 does.
 *
 * Dropped: image cues (`smpte:image`), ruby annotations (ruby text is removed, the base kept),
 * text emphasis, text combine, vertical writing modes and shear.
 */
internal object TtmlParser {
    private const val TTP_NAMESPACE = "http://www.w3.org/ns/ttml#parameter"

    private const val DEFAULT_FRAME_RATE = 30
    private const val DEFAULT_CELL_ROWS = 15

    private val CLOCK_TIME =
        Regex("^([0-9][0-9]+):([0-9][0-9]):([0-9][0-9])(?:(\\.[0-9]+)|:([0-9][0-9])(?:\\.([0-9]+))?)?$")
    private val OFFSET_TIME = Regex("^([0-9]+(?:\\.[0-9]+)?)(h|m|s|ms|f|t)$")
    private val FONT_SIZE = Regex("^(([0-9]*\\.)?[0-9]+)(px|em|%|c|rh)$")
    private val PERCENTAGE_COORDINATES = Regex("^([-+]?\\d+\\.?\\d*)%\\s+([-+]?\\d+\\.?\\d*)%$")
    private val PIXEL_COORDINATES = Regex("^([-+]?\\d+\\.?\\d*)px\\s+([-+]?\\d+\\.?\\d*)px$")
    private val CELL_RESOLUTION = Regex("^(\\d+)\\s+(\\d+)$")
    private val WHITESPACE = Regex("\\s+")

    private val SUPPORTED_TAGS =
        setOf(
            TtmlNode.TAG_TT,
            TtmlNode.TAG_HEAD,
            TtmlNode.TAG_BODY,
            TtmlNode.TAG_DIV,
            TtmlNode.TAG_P,
            TtmlNode.TAG_SPAN,
            TtmlNode.TAG_BR,
            TtmlNode.TAG_STYLE,
            TtmlNode.TAG_STYLING,
            TtmlNode.TAG_LAYOUT,
            TtmlNode.TAG_REGION,
            TtmlNode.TAG_METADATA,
            TtmlNode.TAG_IMAGE,
            TtmlNode.TAG_DATA,
            TtmlNode.TAG_INFORMATION,
        )

    /**
     * Parses a TTML document into cues; content it cannot read is skipped, a document it cannot
     * read at all gives an empty list.
     */
    internal fun parse(content: String): SubtitleCueList {
        val reader = TtmlXmlReader(content)
        val globalStyles = HashMap<String, TtmlStyle>()
        val regions = HashMap<String, TtmlRegion>()
        regions[TTML_ANONYMOUS_REGION_ID] = TtmlRegion(TTML_ANONYMOUS_REGION_ID)
        val stack = ArrayList<TtmlNode>()
        var root: TtmlNode? = null
        var unsupportedDepth = 0
        var rates = FrameAndTickRate.DEFAULT
        var cellRows = DEFAULT_CELL_ROWS
        var rootExtent: Extent? = null

        while (true) {
            val event = reader.next()
            if (event == TtmlXmlReader.Event.END_DOCUMENT) break
            if (unsupportedDepth > 0) {
                when (event) {
                    TtmlXmlReader.Event.START_TAG -> unsupportedDepth++
                    TtmlXmlReader.Event.END_TAG -> unsupportedDepth--
                    else -> Unit
                }
                continue
            }
            val parent = stack.lastOrNull()
            when (event) {
                TtmlXmlReader.Event.START_TAG -> {
                    val name = reader.name
                    if (name == TtmlNode.TAG_TT) {
                        rates = parseFrameAndTickRate(reader)
                        cellRows = parseCellRows(reader)
                        rootExtent = reader.attribute("extent")?.let(::parsePixelExtent)
                    }
                    when (name) {
                        !in SUPPORTED_TAGS -> unsupportedDepth++
                        TtmlNode.TAG_HEAD -> parseHeader(reader, globalStyles, cellRows, rootExtent, regions)
                        else -> {
                            val node = parseNode(reader, parent, regions, rates)
                            if (node == null) {
                                // A malformed time: skip the element and everything in it.
                                unsupportedDepth++
                            } else {
                                parent?.children?.add(node)
                                if (root == null) root = node
                                stack += node
                            }
                        }
                    }
                }

                TtmlXmlReader.Event.TEXT ->
                    if (parent !=
                        null
                    ) {
                        parent.children += TtmlNode.textNode(reader.text, parent)
                    }
                TtmlXmlReader.Event.END_TAG -> if (stack.isNotEmpty()) stack.removeAt(stack.lastIndex)
                TtmlXmlReader.Event.END_DOCUMENT -> Unit
            }
        }

        val documentRoot = root ?: return SubtitleCueList()
        val cues = TtmlRenderer(documentRoot, globalStyles, regions, cellRows, rootExtent?.height).render()
        return SubtitleCueList(cues)
    }

    private fun parameter(
        reader: TtmlXmlReader,
        localName: String,
    ): String? =
        reader.attributes
            .firstOrNull { it.localName == localName && (it.namespace == TTP_NAMESPACE || it.prefix == "ttp") }
            ?.value
            ?.trim()

    private fun parseFrameAndTickRate(reader: TtmlXmlReader): FrameAndTickRate {
        val frameRate = parameter(reader, "frameRate")?.toIntOrNull()?.takeIf { it > 0 } ?: DEFAULT_FRAME_RATE
        val multiplier =
            parameter(reader, "frameRateMultiplier")?.let { value ->
                val parts = value.split(WHITESPACE)
                val numerator = parts.getOrNull(0)?.toIntOrNull()
                val denominator = parts.getOrNull(1)?.toIntOrNull()
                if (parts.size == 2 && numerator != null && denominator != null && numerator > 0 && denominator > 0) {
                    numerator.toDouble() / denominator
                } else {
                    null
                }
            } ?: 1.0
        val subFrameRate = parameter(reader, "subFrameRate")?.toIntOrNull()?.takeIf { it > 0 } ?: 1
        val tickRate = parameter(reader, "tickRate")?.toIntOrNull()?.takeIf { it > 0 } ?: 1
        return FrameAndTickRate(frameRate * multiplier, subFrameRate, tickRate)
    }

    private fun parseCellRows(reader: TtmlXmlReader): Int {
        val match = parameter(reader, "cellResolution")?.let(CELL_RESOLUTION::matchEntire) ?: return DEFAULT_CELL_ROWS
        val columns = match.groupValues[1].toIntOrNull() ?: return DEFAULT_CELL_ROWS
        val rows = match.groupValues[2].toIntOrNull() ?: return DEFAULT_CELL_ROWS
        return if (columns != 0 && rows != 0) rows else DEFAULT_CELL_ROWS
    }

    private fun parsePixelExtent(value: String): Extent? {
        val match = PIXEL_COORDINATES.matchEntire(value.trim()) ?: return null
        val width = match.groupValues[1].toFloatOrNull() ?: return null
        val height = match.groupValues[2].toFloatOrNull() ?: return null
        return if (width > 0f && height > 0f) Extent(width, height) else null
    }

    /** Reads `<head>` up to its end tag: global styles and regions; metadata and images are skipped. */
    private fun parseHeader(
        reader: TtmlXmlReader,
        globalStyles: MutableMap<String, TtmlStyle>,
        cellRows: Int,
        rootExtent: Extent?,
        regions: MutableMap<String, TtmlRegion>,
    ) {
        while (true) {
            val event = reader.next()
            if (event == TtmlXmlReader.Event.END_DOCUMENT || reader.isEndTag(TtmlNode.TAG_HEAD)) return
            when {
                reader.isStartTag(TtmlNode.TAG_STYLE) -> {
                    val parentStyleIds = reader.attribute("style")
                    val style = parseStyleAttributes(reader, TtmlStyle(), isStyleElement = true) ?: continue
                    parentStyleIds?.let { ids -> parseStyleIds(ids).forEach { style.chain(globalStyles[it]) } }
                    style.id?.let { globalStyles[it] = style }
                }

                reader.isStartTag(TtmlNode.TAG_REGION) ->
                    parseRegion(reader, cellRows, rootExtent, globalStyles)?.let { regions[it.id] = it }
            }
        }
    }

    private fun parseRegion(
        reader: TtmlXmlReader,
        cellRows: Int,
        rootExtent: Extent?,
        globalStyles: Map<String, TtmlStyle>,
    ): TtmlRegion? {
        val id = reader.attribute("id") ?: return null
        val referencedStyles =
            reader
                .attribute("style")
                ?.let(::parseStyleIds)
                .orEmpty()
                .mapNotNull { globalStyles[it] }

        val origin = reader.attribute("origin") ?: referencedStyles.firstNotNullOfOrNull { it.origin }
        var position = 0f
        var line = 0f
        if (origin != null) {
            // An origin that cannot be read discards the region, as in Media3.
            val (x, y) = parseCoordinates(origin, rootExtent) ?: return null
            position = x
            line = y
        }

        val extent = reader.attribute("extent") ?: referencedStyles.firstNotNullOfOrNull { it.extent }
        var width = 1f
        var height = 1f
        if (extent != null) {
            val (w, h) = parseCoordinates(extent, rootExtent) ?: return null
            width = w
            height = h
        }

        var lineAnchor = SubtitleLayout.Anchor.START
        when (reader.attribute("displayAlign")?.trim()?.lowercase()) {
            "center" -> {
                lineAnchor = SubtitleLayout.Anchor.MIDDLE
                line += height / 2
            }

            "after" -> {
                lineAnchor = SubtitleLayout.Anchor.END
                line += height
            }
        }

        return TtmlRegion(
            id = id,
            position = position,
            line = line,
            lineAnchor = lineAnchor,
            width = width,
            height = height,
            textSize = 1f / cellRows,
        )
    }

    /** `x% y%`, or `xpx ypx` over the root `tts:extent`, as fractions; null when unusable. */
    private fun parseCoordinates(
        value: String,
        rootExtent: Extent?,
    ): Pair<Float, Float>? {
        val trimmed = value.trim()
        PERCENTAGE_COORDINATES.matchEntire(trimmed)?.let { match ->
            val x = match.groupValues[1].toFloatOrNull() ?: return null
            val y = match.groupValues[2].toFloatOrNull() ?: return null
            return x / 100f to y / 100f
        }
        PIXEL_COORDINATES.matchEntire(trimmed)?.let { match ->
            if (rootExtent == null) return null
            val x = match.groupValues[1].toFloatOrNull() ?: return null
            val y = match.groupValues[2].toFloatOrNull() ?: return null
            return x / rootExtent.width to y / rootExtent.height
        }
        return null
    }

    private fun parseStyleIds(value: String): List<String> {
        val trimmed = value.trim()
        return if (trimmed.isEmpty()) emptyList() else trimmed.split(WHITESPACE)
    }

    /**
     * Reads the `tts:*` attributes of the current element into [initial] (created on the first
     * style attribute when null), Media3's `parseStyleAttributes`.
     */
    private fun parseStyleAttributes(
        reader: TtmlXmlReader,
        initial: TtmlStyle?,
        isStyleElement: Boolean,
    ): TtmlStyle? {
        var style = initial

        fun edit(): TtmlStyle = style ?: TtmlStyle().also { style = it }
        for (attribute in reader.attributes) {
            val value = attribute.value
            when (attribute.localName) {
                "id" -> if (isStyleElement) edit().id = value
                "backgroundColor" -> edit().backgroundColor = TtmlColors.parse(value) ?: edit().backgroundColor
                "color" -> edit().fontColor = TtmlColors.parse(value) ?: edit().fontColor
                "fontFamily" -> edit().fontFamily = value
                "fontSize" -> edit().fontSize = parseFontSize(value) ?: edit().fontSize
                "fontWeight" -> edit().bold = value.trim().equals("bold", ignoreCase = true)
                "fontStyle" -> edit().italic = value.trim().equals("italic", ignoreCase = true)
                "textAlign" -> edit().textAlign = parseAlignment(value)
                "textDecoration" ->
                    // Media3 reads one keyword; TTML allows several, so each is applied.
                    for (keyword in value.trim().lowercase().split(WHITESPACE)) {
                        when (keyword) {
                            "linethrough" -> edit().linethrough = true
                            "nolinethrough" -> edit().linethrough = false
                            "underline" -> edit().underline = true
                            "nounderline" -> edit().underline = false
                        }
                    }

                "ruby" ->
                    when (value.trim().lowercase()) {
                        "container" -> edit().rubyType = TtmlRubyType.CONTAINER
                        "base", "basecontainer" -> edit().rubyType = TtmlRubyType.BASE
                        "text", "textcontainer" -> edit().rubyType = TtmlRubyType.TEXT
                        "delimiter" -> edit().rubyType = TtmlRubyType.DELIMITER
                    }

                "origin" -> edit().origin = value
                "extent" -> edit().extent = value
            }
        }
        return style
    }

    private fun parseAlignment(value: String): SubtitleLayout.TextAlignment? =
        when (value.trim().lowercase()) {
            "left", "start" -> SubtitleLayout.TextAlignment.START
            "right", "end" -> SubtitleLayout.TextAlignment.END
            "center" -> SubtitleLayout.TextAlignment.CENTER
            else -> null
        }

    /** One value, or two of which the second (the vertical size) is taken, as in Media3. */
    private fun parseFontSize(value: String): TtmlFontSize? {
        val parts = value.trim().split(WHITESPACE)
        val expression =
            when (parts.size) {
                1 -> parts[0]
                2 -> parts[1]
                else -> return null
            }
        val match = FONT_SIZE.matchEntire(expression) ?: return null
        val size = match.groupValues[1].toFloatOrNull() ?: return null
        val unit =
            when (match.groupValues[3]) {
                "px" -> TtmlFontSizeUnit.PIXEL
                "em" -> TtmlFontSizeUnit.EM
                "%" -> TtmlFontSizeUnit.PERCENT
                "c" -> TtmlFontSizeUnit.CELL
                else -> TtmlFontSizeUnit.ROOT_HEIGHT
            }
        return TtmlFontSize(unit, size)
    }

    /** A body element, or null when one of its times is malformed. */
    private fun parseNode(
        reader: TtmlXmlReader,
        parent: TtmlNode?,
        regions: Map<String, TtmlRegion>,
        rates: FrameAndTickRate,
    ): TtmlNode? {
        var durationUs = TTML_TIME_UNSET
        var startUs = TTML_TIME_UNSET
        var endUs = TTML_TIME_UNSET
        var regionId = TTML_ANONYMOUS_REGION_ID
        var styleIds: List<String>? = null
        val style = parseStyleAttributes(reader, null, isStyleElement = reader.name == TtmlNode.TAG_STYLE)
        for (attribute in reader.attributes) {
            val value = attribute.value
            when (attribute.localName) {
                "begin" -> startUs = parseTimeExpression(value, rates) ?: return null
                "end" -> endUs = parseTimeExpression(value, rates) ?: return null
                "dur" -> durationUs = parseTimeExpression(value, rates) ?: return null
                "style" -> styleIds = parseStyleIds(value).takeIf { it.isNotEmpty() }
                // An undeclared region falls back on the anonymous one.
                "region" -> if (value in regions) regionId = value
            }
        }
        if (parent != null && parent.startUs != TTML_TIME_UNSET) {
            if (startUs != TTML_TIME_UNSET) startUs += parent.startUs
            if (endUs != TTML_TIME_UNSET) endUs += parent.startUs
        }
        if (endUs == TTML_TIME_UNSET) {
            if (durationUs != TTML_TIME_UNSET) {
                // Media3 adds the duration to an unset begin; the begin defaults to the parent's here.
                val beginUs =
                    if (startUs !=
                        TTML_TIME_UNSET
                    ) {
                        startUs
                    } else {
                        parent?.startUs?.takeIf { it != TTML_TIME_UNSET } ?: 0L
                    }
                endUs = beginUs + durationUs
            } else if (parent != null && parent.endUs != TTML_TIME_UNSET) {
                endUs = parent.endUs
            }
        }
        return TtmlNode.element(reader.name, startUs, endUs, style, styleIds, regionId, parent)
    }

    /** A clock time or an offset time in microseconds, or null when malformed. */
    internal fun parseTimeExpression(
        time: String,
        rates: FrameAndTickRate,
    ): Long? {
        val expression = time.trim()
        CLOCK_TIME.matchEntire(expression)?.let { match ->
            val groups = match.groups
            var seconds = match.groupValues[1].toDouble() * 3600.0
            seconds += match.groupValues[2].toDouble() * 60.0
            seconds += match.groupValues[3].toDouble()
            groups[4]?.let { seconds += it.value.toDouble() }
            groups[5]?.let { seconds += it.value.toDouble() / rates.effectiveFrameRate }
            groups[6]?.let { seconds += it.value.toDouble() / rates.subFrameRate / rates.effectiveFrameRate }
            return (seconds * MICROS_PER_SECOND).toLong()
        }
        OFFSET_TIME.matchEntire(expression)?.let { match ->
            var seconds = match.groupValues[1].toDouble()
            when (match.groupValues[2]) {
                "h" -> seconds *= 3600
                "m" -> seconds *= 60
                "ms" -> seconds /= 1000
                "f" -> seconds /= rates.effectiveFrameRate
                "t" -> seconds /= rates.tickRate
            }
            return (seconds * MICROS_PER_SECOND).toLong()
        }
        return null
    }

    private const val MICROS_PER_SECOND = 1_000_000.0

    /** `ttp:frameRate` × `ttp:frameRateMultiplier`, `ttp:subFrameRate` and `ttp:tickRate`. */
    internal class FrameAndTickRate(
        internal val effectiveFrameRate: Double,
        internal val subFrameRate: Int,
        internal val tickRate: Int,
    ) {
        internal companion object {
            val DEFAULT: FrameAndTickRate = FrameAndTickRate(DEFAULT_FRAME_RATE.toDouble(), 1, 1)
        }
    }

    private class Extent(
        val width: Float,
        val height: Float,
    )
}
