package dev.nucleusframework.mediaplayer.offline

import kotlin.math.ceil

/*
 * DASH and Smooth Streaming manifests, read for a download: every resource they reference, and
 * the manifest rewritten so the stored copy plays from the store. Segment addressing follows the
 * DASH spec (ISO/IEC 23009-1) as Media3 implements it (`SegmentBase`, `UrlTemplate`,
 * `SsManifestParser`, Apache-2.0, THIRD_PARTY_NOTICES §12).
 *
 * A stored stream mirrors the URLs it was fetched from ([storedNameOf]): `s/<host>/<path>`, so the
 * relative references of the manifest, left as they are, resolve to the stored names once the
 * manifest is served from its own stored name. Only absolute, scheme-relative and root-relative
 * references are rewritten, to the store's root ([OfflineStore.root]).
 */

/** Whether [uri] names a DASH manifest (by its extension). */
internal fun isDashManifest(uri: String): Boolean = pathOf(uri).endsWith(".mpd", ignoreCase = true)

/** Whether [uri] names a Smooth Streaming manifest: `.ism` or `.isml`, optionally `/Manifest` (Media3's test). */
internal fun isSmoothManifest(uri: String): Boolean = SMOOTH_MANIFEST.matches(pathOf(uri).lowercase())

private val SMOOTH_MANIFEST = Regex(""".*\.isml?(/manifest(\(.+\))?)?""")

/** The prefix of every stored name of a DASH or Smooth Streaming stream. */
internal const val STREAM_PREFIX: String = "s/"

/**
 * The stored name of the resource at the absolute [url]: `s/<host>[_<port>]<path>`, its query
 * folded into the last segment as `%3F<query>` (`/` and `?` in it encoded) so one name is one
 * file, and the characters a URL parser would encode in a path encoded already. A server or a
 * request hook maps a request to a name with [foldQuery].
 */
internal fun storedNameOf(url: String): String {
    val noFragment = url.substringBefore('#')
    val schemeEnd = noFragment.indexOf("://")
    val (host, pathAndQuery) =
        if (schemeEnd < 0) {
            // A page-relative URL (the web runner's `/fixtures/x.mpd`) has no host.
            "_" to noFragment
        } else {
            val rest = noFragment.substring(schemeEnd + SCHEME_SEPARATOR_LENGTH)
            val authorityEnd = rest.indexOfAny(charArrayOf('/', '?')).let { if (it < 0) rest.length else it }
            val authority = rest.substring(0, authorityEnd).substringAfterLast('@').lowercase()
            authority.replace(':', '_') to rest.substring(authorityEnd)
        }
    var path = pathAndQuery.substringBefore('?')
    if (!path.startsWith("/")) path = "/$path"
    if (path.endsWith("/")) path += "_"
    val query = pathAndQuery.substringAfter('?', "")
    return foldQuery(STREAM_PREFIX + encodeUnsafe(host) + encodeUnsafe(path), query)
}

/** [path] with [query] folded into its last segment, as [storedNameOf] stores it. */
internal fun foldQuery(
    path: String,
    query: String,
): String = if (query.isEmpty()) path else path + "%3F" + encodeUnsafe(query).replace("/", "%2F").replace("?", "%3F")

// What a URL parser percent-encodes in a path (controls, space, `"#<>?` and the backquote and braces,
// anything non-ASCII), encoded here so a stored name and the URL a player builds from it agree.
private fun encodeUnsafe(text: String): String {
    if (text.all { it.code in SAFE_FIRST..SAFE_LAST && it !in UNSAFE }) return text
    val out = StringBuilder()
    for (byte in text.encodeToByteArray()) {
        val code = byte.toInt() and BYTE_MASK
        if (code in SAFE_FIRST..SAFE_LAST && code.toChar() !in UNSAFE) {
            out.append(code.toChar())
        } else {
            out.append('%').append(HEX_DIGITS[code shr NIBBLE]).append(HEX_DIGITS[code and NIBBLE_MASK])
        }
    }
    return out.toString()
}

private const val UNSAFE = "\"#<>`{}?"
private const val HEX_DIGITS = "0123456789ABCDEF"
private const val SAFE_FIRST = 0x21
private const val SAFE_LAST = 0x7E
private const val BYTE_MASK = 0xFF
private const val NIBBLE = 4
private const val NIBBLE_MASK = 0xF
private const val SCHEME_SEPARATOR_LENGTH = 3

/** A manifest read for a download: what it references, in order, each once. */
internal class AdaptiveManifest(
    val resources: List<String>,
)

/** The attributes holding a URL (or a URL template) in a DASH or Smooth Streaming manifest. */
private val URL_ATTRIBUTES = setOf("media", "initialization", "index", "sourceURL", "Url")

/**
 * [text], the manifest fetched from [manifestUrl], with its absolute, scheme-relative and
 * root-relative references rewritten to `root + storedNameOf(resolved)`: the references a
 * mirrored relative path does not cover.
 */
internal fun rewriteManifest(
    text: String,
    manifestUrl: String,
    root: String,
): String {
    val replacements = mutableListOf<Pair<IntRange, String>>()

    fun replace(
        span: IntRange?,
        raw: String,
        base: String,
    ) {
        if (span == null || !needsRewrite(raw)) return
        replacements += span to encodeXml(root + storedNameOf(resolveUrl(base, raw)))
    }

    fun walk(
        element: XmlElement,
        parentBase: String,
    ) {
        val bases = element.children("BaseURL")
        for (b in bases) replace(b.textSpan, b.text.trim(), parentBase)
        val base =
            bases
                .firstOrNull()
                ?.text
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.let { resolveUrl(parentBase, it) }
                ?: parentBase
        for (name in URL_ATTRIBUTES) {
            element[name]?.let { replace(element.attributeSpans[name], it, base) }
        }
        for (child in element.children) if (child.name != "BaseURL") walk(child, base)
    }
    walk(parseXml(text), manifestUrl)
    if (replacements.isEmpty()) return text
    val out = StringBuilder()
    var at = 0
    for ((span, value) in replacements.sortedBy { it.first.first }) {
        out.append(text, at, span.first).append(value)
        at = span.last + 1
    }
    return out.append(text, at, text.length).toString()
}

// http(s) or another hierarchical scheme, `//host`, `/path`: everything but a relative path and `data:`.
private fun needsRewrite(raw: String): Boolean =
    raw.startsWith("/") || (Regex("^[a-zA-Z][a-zA-Z0-9+.-]*://").containsMatchIn(raw))

/** Reading a DASH MPD for a download. */
internal object DashManifests {
    /**
     * Every resource of the static MPD [text] fetched from [manifestUrl]: each period's every
     * representation (all variants, audio languages, subtitles) with its initialization, index and
     * media segments, for any addressing (`SegmentBase`, `SegmentList`, `SegmentTemplate` with or
     * without `SegmentTimeline`, a bare `BaseURL`). A dynamic (live) MPD is refused.
     */
    fun read(
        text: String,
        manifestUrl: String,
    ): AdaptiveManifest {
        val mpd = parseXml(text)
        require(mpd.name == "MPD") { "not a DASH manifest (root <${mpd.name}>)" }
        require(mpd["type"] != "dynamic") { "a live DASH stream (type=\"dynamic\") cannot be downloaded" }
        requireNoRemoteElements(mpd)
        val out = LinkedHashSet<String>()
        val mpdBase = baseOf(mpd, manifestUrl)
        val totalSeconds = mpd["mediaPresentationDuration"]?.let(::parseIsoDuration)
        val periods = mpd.children("Period")
        var nextStart = 0.0
        for ((index, period) in periods.withIndex()) {
            val start = period["start"]?.let(::parseIsoDuration) ?: nextStart
            val seconds =
                period["duration"]?.let(::parseIsoDuration)
                    ?: periods
                        .getOrNull(index + 1)
                        ?.get("start")
                        ?.let(::parseIsoDuration)
                        ?.minus(start)
                    ?: totalSeconds?.minus(start)
            nextStart = start + (seconds ?: 0.0)
            val periodBase = baseOf(period, mpdBase)
            for (set in period.children("AdaptationSet")) {
                val setBase = baseOf(set, periodBase)
                for (representation in set.children("Representation")) {
                    representationResources(
                        levels = listOf(period, set, representation),
                        base = baseOf(representation, setBase),
                        representation = representation,
                        periodSeconds = seconds,
                        out = out,
                    )
                }
            }
        }
        require(out.isNotEmpty()) { "the DASH manifest references no media" }
        return AdaptiveManifest(out.toList())
    }

    private fun requireNoRemoteElements(element: XmlElement) {
        require(element["href"] == null) { "remote (xlink) elements of a DASH manifest are not supported" }
        element.children.forEach(::requireNoRemoteElements)
    }

    private fun baseOf(
        element: XmlElement,
        parent: String,
    ): String =
        element
            .child("BaseURL")
            ?.text
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.let { resolveUrl(parent, it) } ?: parent

    @Suppress("LongParameterList") // one representation's whole context
    private fun representationResources(
        levels: List<XmlElement>,
        base: String,
        representation: XmlElement,
        periodSeconds: Double?,
        out: MutableSet<String>,
    ) {
        // The nearest level with segment information decides how segments are addressed; the
        // attributes of a template or list are inherited from the levels above (Media3's parsing).
        val nearest =
            levels.asReversed().firstNotNullOfOrNull { level ->
                level.children.firstOrNull { it.name in SEGMENT_KINDS }
            }
        val id = representation["id"].orEmpty()
        val bandwidth = representation["bandwidth"]?.toLongOrNull() ?: 0L
        when (nearest?.name) {
            null -> out += base
            "SegmentBase" -> {
                out += base
                levels.mapNotNull { it.child("SegmentBase") }.let { chain ->
                    chain.firstOf { it.child("Initialization")?.get("sourceURL") }?.let { out += resolveUrl(base, it) }
                    chain.firstOf { it.child("RepresentationIndex")?.get("sourceURL") }?.let {
                        out +=
                            resolveUrl(base, it)
                    }
                }
            }
            "SegmentList" -> {
                val chain = levels.mapNotNull { it.child("SegmentList") }
                chain.firstOf { it.child("Initialization")?.get("sourceURL") }?.let { out += resolveUrl(base, it) }
                chain.firstOf { it.child("RepresentationIndex")?.get("sourceURL") }?.let { out += resolveUrl(base, it) }
                val urls = chain.lastOrNull { it.child("SegmentURL") != null }?.children("SegmentURL").orEmpty()
                for (segment in urls) out += segment["media"]?.let { resolveUrl(base, it) } ?: base
            }
            else -> {
                val chain = levels.mapNotNull { it.child("SegmentTemplate") }
                val attributes = chain.fold(emptyMap<String, String>()) { acc, t -> acc + t.attributes }
                val timeline = chain.lastOrNull { it.child("SegmentTimeline") != null }?.child("SegmentTimeline")
                val initialization =
                    attributes["initialization"] ?: chain.firstOf { it.child("Initialization")?.get("sourceURL") }
                initialization?.let { out += resolveUrl(base, expandTemplate(it, id, 0, 0, bandwidth)) }
                attributes["index"]?.let { out += resolveUrl(base, expandTemplate(it, id, 0, 0, bandwidth)) }
                val media = attributes["media"] ?: return
                templateSegments(attributes, timeline, periodSeconds) { number, time ->
                    out += resolveUrl(base, expandTemplate(media, id, number, time, bandwidth))
                }
            }
        }
    }

    // The value [pick] finds on the nearest of [this] (ordered from the period down).
    private fun List<XmlElement>.firstOf(pick: (XmlElement) -> String?): String? =
        asReversed().firstNotNullOfOrNull(pick)

    /** Each segment of a template: its `$Number$` and `$Time$`. */
    private fun templateSegments(
        attributes: Map<String, String>,
        timeline: XmlElement?,
        periodSeconds: Double?,
        each: (number: Long, time: Long) -> Unit,
    ) {
        val timescale = attributes["timescale"]?.toLongOrNull()?.takeIf { it > 0 } ?: 1L
        val startNumber = attributes["startNumber"]?.toLongOrNull() ?: 1L
        val endNumber = attributes["endNumber"]?.toLongOrNull() ?: Long.MAX_VALUE
        val offset = attributes["presentationTimeOffset"]?.toLongOrNull() ?: 0L
        var number = startNumber
        if (timeline != null) {
            val entries = timeline.children("S")
            var time = 0L
            for ((k, s) in entries.withIndex()) {
                s["t"]?.toLongOrNull()?.let { time = it }
                val d =
                    requireNotNull(
                        s["d"]?.toLongOrNull()?.takeIf { it > 0 },
                    ) { "a SegmentTimeline entry has no duration" }
                var repeat = s["r"]?.toLongOrNull() ?: 0L
                if (repeat < 0) {
                    // Repeats up to the next entry, or to the end of the period.
                    val end =
                        entries.getOrNull(k + 1)?.get("t")?.toLongOrNull()
                            ?: requireNotNull(periodSeconds) { "the DASH manifest gives no period duration" }
                                .let { offset + ceil(it * timescale - EPSILON).toLong() }
                    repeat = ceilDiv(end - time, d) - 1
                }
                for (r in 0..repeat) {
                    if (number > endNumber) return
                    each(number++, time)
                    time += d
                }
            }
        } else {
            val duration =
                requireNotNull(attributes["duration"]?.toLongOrNull()?.takeIf { it > 0 }) {
                    "a SegmentTemplate has neither a duration nor a SegmentTimeline"
                }
            val seconds = requireNotNull(periodSeconds) { "the DASH manifest gives no period duration" }
            val count = ceil(seconds * timescale / duration - EPSILON).toLong()
            for (i in 0 until count) {
                if (number > endNumber) return
                each(number++, i * duration)
            }
        }
    }

    private fun ceilDiv(
        a: Long,
        b: Long,
    ): Long = if (a <= 0) 0 else (a + b - 1) / b

    private val SEGMENT_KINDS = setOf("SegmentBase", "SegmentList", "SegmentTemplate")
    private const val EPSILON = 1e-6
}

/**
 * [template] with its identifiers replaced (`$RepresentationID$`, `$Number$`, `$Time$`,
 * `$Bandwidth$`, `$$`), each optionally formatted `%0<width>d` (Media3's `UrlTemplate`).
 */
internal fun expandTemplate(
    template: String,
    representationId: String,
    number: Long,
    time: Long,
    bandwidth: Long,
): String {
    if ('$' !in template) return template
    val out = StringBuilder()
    var i = 0
    while (i < template.length) {
        val open = template.indexOf('$', i)
        if (open < 0) {
            out.append(template, i, template.length)
            break
        }
        out.append(template, i, open)
        val close = template.indexOf('$', open + 1)
        require(close >= 0) { "unterminated identifier in the URL template $template" }
        val token = template.substring(open + 1, close)
        if (token.isEmpty()) {
            out.append('$')
        } else {
            val value =
                when (val name = token.substringBefore('%')) {
                    "RepresentationID" -> representationId
                    "Number" -> number.toString()
                    "Time" -> time.toString()
                    "Bandwidth" -> bandwidth.toString()
                    else -> throw IllegalArgumentException("unsupported URL template identifier \$$name\$")
                }
            val format = token.substringAfter('%', "")
            if (format.isEmpty()) {
                out.append(value)
            } else {
                require(format.endsWith("d")) { "unsupported format %$format in the URL template $template" }
                val width =
                    format
                        .dropLast(1)
                        .trimStart('0')
                        .ifEmpty { "0" }
                        .toInt()
                out.append(value.padStart(width, '0'))
            }
        }
        i = close + 1
    }
    return out.toString()
}

/** Seconds of an ISO 8601 duration (`PT1H2M3.5S`, `P1DT2H`), or null when it is not one. */
internal fun parseIsoDuration(text: String): Double? {
    val match = ISO_DURATION.matchEntire(text.trim()) ?: return null
    val units = listOf(SECONDS_PER_YEAR, SECONDS_PER_MONTH, SECONDS_PER_DAY, SECONDS_PER_HOUR, SECONDS_PER_MINUTE, 1.0)
    return match.groupValues
        .drop(1)
        .zip(units)
        .sumOf { (value, unit) -> (value.toDoubleOrNull() ?: 0.0) * unit }
}

private val ISO_DURATION =
    Regex("""-?P(?:([\d.]+)Y)?(?:([\d.]+)M)?(?:([\d.]+)D)?(?:T(?:([\d.]+)H)?(?:([\d.]+)M)?(?:([\d.]+)S)?)?""")
private const val SECONDS_PER_MINUTE = 60.0
private const val SECONDS_PER_HOUR = 3_600.0
private const val SECONDS_PER_DAY = 86_400.0
private const val SECONDS_PER_MONTH = 2_629_739.0 // an average month, as Media3
private const val SECONDS_PER_YEAR = 31_556_908.0 // an average year, as Media3

/** Reading a Smooth Streaming manifest for a download. */
internal object SmoothManifests {
    /**
     * Every fragment of the on-demand manifest [text] fetched from [manifestUrl]: each stream's
     * every quality level, at each chunk's start time (`c` elements, `t` / `d` / `r` as Media3's
     * `SsManifestParser` reads them). A live manifest (`IsLive="TRUE"`) is refused.
     */
    fun read(
        text: String,
        manifestUrl: String,
    ): AdaptiveManifest {
        val root = parseXml(text)
        require(root.name == "SmoothStreamingMedia") { "not a Smooth Streaming manifest (root <${root.name}>)" }
        require(!root["IsLive"].equals("true", ignoreCase = true)) {
            "a live Smooth Streaming stream (IsLive) cannot be downloaded"
        }
        val out = LinkedHashSet<String>()
        for (stream in root.children("StreamIndex")) {
            val url = stream["Url"] ?: continue
            val starts = startTimes(stream)
            for (level in stream.children("QualityLevel")) {
                val bitrate = level["Bitrate"] ?: continue
                val custom =
                    level
                        .child("CustomAttributes")
                        ?.children("Attribute")
                        ?.joinToString(",") { "${it["Name"]}=${it["Value"]}" }
                        .orEmpty()
                for (start in starts) {
                    val chunk =
                        url
                            .replace("{bitrate}", bitrate)
                            .replace("{Bitrate}", bitrate)
                            .replace("{start time}", start.toString())
                            .replace("{start_time}", start.toString())
                            .replace("{CustomAttributes}", custom)
                    out += resolveUrl(manifestUrl, chunk)
                }
            }
        }
        require(out.isNotEmpty()) { "the Smooth Streaming manifest references no fragment" }
        return AdaptiveManifest(out.toList())
    }

    private fun startTimes(stream: XmlElement): List<Long> {
        val starts = mutableListOf<Long>()
        var lastDuration: Long? = null
        for (c in stream.children("c")) {
            val start =
                c["t"]?.toLongOrNull()
                    ?: when {
                        starts.isEmpty() -> 0L
                        else ->
                            starts.last() +
                                requireNotNull(lastDuration) { "a Smooth Streaming chunk has no start time" }
                    }
            starts += start
            lastDuration = c["d"]?.toLongOrNull()
            val repeat = c["r"]?.toLongOrNull() ?: 1L
            if (repeat > 1) {
                val d = requireNotNull(lastDuration) { "a repeated Smooth Streaming chunk has no duration" }
                for (i in 1 until repeat) starts += start + d * i
            }
        }
        return starts
    }
}
