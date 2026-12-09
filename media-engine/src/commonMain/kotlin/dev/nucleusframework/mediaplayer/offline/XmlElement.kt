package dev.nucleusframework.mediaplayer.offline

/**
 * One element of a manifest read by [parseXml]: its local [name] (namespace prefix dropped), its
 * attributes decoded, and where each attribute value and its text sit in the source, so a reader
 * can rewrite them in place.
 */
internal class XmlElement(
    val name: String,
    val attributes: Map<String, String>,
    /** The raw value of each attribute in the source, quotes excluded. */
    val attributeSpans: Map<String, IntRange>,
) {
    val children: MutableList<XmlElement> = mutableListOf()

    /** The element's own text, decoded (CDATA included), children's text excluded. */
    var text: String = ""
        internal set

    /** The raw range of its first text node, trimmed; null when it has none or it is CDATA. */
    var textSpan: IntRange? = null
        internal set

    operator fun get(attribute: String): String? = attributes[attribute]

    fun child(name: String): XmlElement? = children.firstOrNull { it.name == name }

    fun children(name: String): List<XmlElement> = children.filter { it.name == name }
}

/**
 * The root element of [source]: a small reader for the manifests a download crawls (DASH MPD,
 * Smooth Streaming), not a validating parser. Comments, processing instructions, a DOCTYPE without
 * internal subset and CDATA are understood; entities are the five predefined and numeric ones.
 */
internal fun parseXml(source: String): XmlElement {
    val stack = ArrayDeque<XmlElement>()
    var root: XmlElement? = null
    var i = 0
    while (i < source.length) {
        val lt = source.indexOf('<', i)
        val textEnd = if (lt < 0) source.length else lt
        stack.lastOrNull()?.let { if (textEnd > i) addText(it, source, i, textEnd) }
        if (lt < 0) break
        i =
            when {
                source.startsWith("<!--", lt) -> endOf(source, "-->", lt)
                source.startsWith("<![CDATA[", lt) -> {
                    val end = endOf(source, "]]>", lt)
                    stack.lastOrNull()?.let { it.text += source.substring(lt + CDATA_OPEN, end - CDATA_CLOSE) }
                    end
                }
                source.startsWith("<?", lt) -> endOf(source, "?>", lt)
                source.startsWith("<!", lt) -> endOf(source, ">", lt)
                source.startsWith("</", lt) -> {
                    val end = endOf(source, ">", lt)
                    val name = localName(source.substring(lt + 2, end - 1).trim())
                    val open = stack.removeLastOrNull()
                    require(open?.name == name) { "malformed XML: </$name> closes <${open?.name}>" }
                    end
                }
                else -> {
                    val (element, end, selfClosing) = startTag(source, lt)
                    val parent = stack.lastOrNull()
                    if (parent != null) {
                        parent.children += element
                    } else {
                        require(root == null) { "malformed XML: more than one root element" }
                        root = element
                    }
                    if (!selfClosing) stack.addLast(element)
                    end
                }
            }
    }
    require(stack.isEmpty()) { "malformed XML: <${stack.last().name}> is not closed" }
    return requireNotNull(root) { "not an XML document" }
}

/** Decodes the predefined and numeric character references of [raw]. */
internal fun decodeXml(raw: String): String {
    if ('&' !in raw) return raw
    val out = StringBuilder(raw.length)
    var i = 0
    while (i < raw.length) {
        val c = raw[i]
        val semi = if (c == '&') raw.indexOf(';', i) else -1
        if (semi < 0) {
            out.append(c)
            i++
            continue
        }
        val entity = raw.substring(i + 1, semi)
        val decoded =
            when {
                entity == "amp" -> "&"
                entity == "lt" -> "<"
                entity == "gt" -> ">"
                entity == "quot" -> "\""
                entity == "apos" -> "'"
                entity.startsWith("#x") || entity.startsWith("#X") ->
                    entity.drop(2).toIntOrNull(HEX)?.let(::codePointString)
                entity.startsWith("#") -> entity.drop(1).toIntOrNull()?.let(::codePointString)
                else -> null
            }
        if (decoded == null) {
            out.append(c)
            i++
        } else {
            out.append(decoded)
            i = semi + 1
        }
    }
    return out.toString()
}

/** [text] escaped for an attribute value or text node. */
internal fun encodeXml(text: String): String =
    text
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")

private fun codePointString(code: Int): String =
    if (code < SUPPLEMENTARY) {
        code.toChar().toString()
    } else {
        val v = code - SUPPLEMENTARY
        charArrayOf(
            (HIGH_SURROGATE + (v shr SURROGATE_BITS)).toChar(),
            (LOW_SURROGATE + (v and SURROGATE_MASK)).toChar(),
        ).concatToString()
    }

private fun addText(
    element: XmlElement,
    source: String,
    from: Int,
    to: Int,
) {
    val raw = source.substring(from, to)
    if (raw.isBlank()) return
    element.text += decodeXml(raw)
    if (element.textSpan == null) {
        val start = from + (raw.length - raw.trimStart().length)
        val end = to - (raw.length - raw.trimEnd().length)
        element.textSpan = start until end
    }
}

private fun endOf(
    source: String,
    terminator: String,
    from: Int,
): Int {
    val at = source.indexOf(terminator, from + 1)
    require(at >= 0) { "malformed XML: unterminated markup at $from" }
    return at + terminator.length
}

private fun localName(qualified: String): String = qualified.substringAfter(':')

private data class StartTag(
    val element: XmlElement,
    val end: Int,
    val selfClosing: Boolean,
)

private fun startTag(
    source: String,
    lt: Int,
): StartTag {
    var i = lt + 1
    while (i < source.length && !source[i].isWhitespace() && source[i] != '>' && source[i] != '/') i++
    val name = localName(source.substring(lt + 1, i))
    require(name.isNotEmpty()) { "malformed XML: empty tag at $lt" }
    val attributes = mutableMapOf<String, String>()
    val spans = mutableMapOf<String, IntRange>()
    while (true) {
        while (i < source.length && source[i].isWhitespace()) i++
        require(i < source.length) { "malformed XML: <$name> is not closed" }
        when (source[i]) {
            '>' -> return StartTag(XmlElement(name, attributes, spans), i + 1, selfClosing = false)
            '/' -> {
                require(source.getOrNull(i + 1) == '>') { "malformed XML: stray '/' in <$name>" }
                return StartTag(XmlElement(name, attributes, spans), i + 2, selfClosing = true)
            }
        }
        val nameStart = i
        while (i < source.length && source[i] != '=' && !source[i].isWhitespace() && source[i] != '>') i++
        val attribute = localName(source.substring(nameStart, i))
        while (i < source.length && source[i].isWhitespace()) i++
        require(source.getOrNull(i) == '=') { "malformed XML: attribute $attribute of <$name> has no value" }
        i++
        while (i < source.length && source[i].isWhitespace()) i++
        val quote = source.getOrNull(i)
        require(quote == '"' || quote == '\'') { "malformed XML: unquoted attribute $attribute of <$name>" }
        val close = source.indexOf(quote, i + 1)
        require(close >= 0) { "malformed XML: unterminated attribute $attribute of <$name>" }
        // A prefixed attribute (xlink:href) keeps its local name; the first of a name wins.
        if (attribute !in attributes) {
            attributes[attribute] = decodeXml(source.substring(i + 1, close))
            spans[attribute] = (i + 1) until close
        }
        i = close + 1
    }
}

private const val CDATA_OPEN = 9 // "<![CDATA["
private const val CDATA_CLOSE = 3 // "]]>"
private const val HEX = 16
private const val SUPPLEMENTARY = 0x10000
private const val HIGH_SURROGATE = 0xD800
private const val LOW_SURROGATE = 0xDC00
private const val SURROGATE_BITS = 10
private const val SURROGATE_MASK = 0x3FF
