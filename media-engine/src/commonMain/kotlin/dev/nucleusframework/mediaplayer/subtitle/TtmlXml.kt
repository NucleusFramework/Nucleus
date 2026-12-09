// A character-level XML reader: byte values and a hand-written scanning loop.
@file:Suppress("MagicNumber", "LoopWithTooManyJumpStatements")

package dev.nucleusframework.mediaplayer.subtitle

/**
 * An attribute of a start tag.
 *
 * @property prefix Namespace prefix of the name (`tts` in `tts:color`), or null
 * @property localName Name without its prefix
 * @property namespace Namespace URI bound to [prefix], or null (an unprefixed attribute has none)
 * @property value Value with entities and character references decoded
 */
internal class TtmlXmlAttribute(
    internal val prefix: String?,
    internal val localName: String,
    internal val namespace: String?,
    internal val value: String,
)

/**
 * A small XML pull tokenizer, enough for TTML: it behaves like a namespace-aware
 * `XmlPullParser.next()`.
 *
 * - Element names are reported without their prefix ([name]); attributes keep both
 *   ([TtmlXmlAttribute]), `xmlns` declarations are consumed, not reported.
 * - A self-closing tag yields a [Event.START_TAG] then an [Event.END_TAG].
 * - Text is coalesced across comments, CDATA sections and processing instructions, so one run of
 *   character data is one [Event.TEXT]; text outside the root element is dropped.
 * - Comments, processing instructions, the XML declaration and DOCTYPE are skipped.
 * - The five predefined entities and numeric character references are decoded; an unknown entity
 *   is kept as written.
 *
 * The tokenizer is lenient: it never throws, a truncated document simply ends.
 */
internal class TtmlXmlReader(
    private val input: String,
) {
    /** The kind of token [next] stopped on. */
    internal enum class Event {
        START_TAG,
        END_TAG,
        TEXT,
        END_DOCUMENT,
    }

    /** The current token. */
    internal var event: Event = Event.END_DOCUMENT
        private set

    /** Local name of the current start or end tag. */
    internal var name: String = ""
        private set

    /** Character data of the current [Event.TEXT]. */
    internal var text: String = ""
        private set

    /** Attributes of the current start tag. */
    internal var attributes: List<TtmlXmlAttribute> = emptyList()
        private set

    /** Number of open elements. */
    internal var depth: Int = 0
        private set

    private var pos = 0
    private var pendingEndTag = false
    private val namespaceScopes = ArrayList<Map<String, String>>()

    /** Value of the attribute named [localName] in any namespace, as `XmlPullParserUtil` does. */
    internal fun attribute(localName: String): String? = attributes.firstOrNull { it.localName == localName }?.value

    /** Whether the current token is the start tag [tagName]. */
    internal fun isStartTag(tagName: String): Boolean = event == Event.START_TAG && name == tagName

    /** Whether the current token is the end tag [tagName]. */
    internal fun isEndTag(tagName: String): Boolean = event == Event.END_TAG && name == tagName

    /** Moves to the next token and returns it. */
    internal fun next(): Event {
        if (pendingEndTag) {
            pendingEndTag = false
            attributes = emptyList()
            closeElement()
            return emit(Event.END_TAG)
        }
        val buffer = StringBuilder()
        while (pos < input.length) {
            if (input[pos] != '<' || !isMarkupStart(pos)) {
                // A '<' that opens no markup is kept as text, as a lenient reader would.
                val nextLt = input.indexOf('<', pos + 1)
                val end = if (nextLt < 0) input.length else nextLt
                if (depth > 0) buffer.append(decodeTtmlXmlEntities(input.substring(pos, end)))
                pos = end
                continue
            }
            when {
                input.startsWith("<!--", pos) -> pos = skipPast("-->", pos + 4)
                input.startsWith("<![CDATA[", pos) -> {
                    val close = input.indexOf("]]>", pos + 9)
                    val end = if (close < 0) input.length else close
                    if (depth > 0) buffer.appendRange(input, pos + 9, end)
                    pos = if (close < 0) input.length else close + 3
                }
                input.startsWith("<?", pos) -> pos = skipPast("?>", pos + 2)
                input.startsWith("<!", pos) -> pos = skipDeclaration(pos + 2)
                else -> {
                    if (buffer.isNotEmpty()) {
                        text = buffer.toString()
                        return emit(Event.TEXT)
                    }
                    return readTag()
                }
            }
        }
        if (buffer.isNotEmpty()) {
            text = buffer.toString()
            return emit(Event.TEXT)
        }
        return emit(Event.END_DOCUMENT)
    }

    private fun emit(next: Event): Event {
        event = next
        return next
    }

    private fun isMarkupStart(at: Int): Boolean {
        if (at + 1 >= input.length) return false
        val c = input[at + 1]
        return c == '/' || c == '!' || c == '?' || isNameStart(c)
    }

    private fun skipPast(
        terminator: String,
        from: Int,
    ): Int {
        val index = input.indexOf(terminator, from)
        return if (index < 0) input.length else index + terminator.length
    }

    /** Skips `<!DOCTYPE …>` and other declarations, including a bracketed internal subset. */
    private fun skipDeclaration(from: Int): Int {
        var i = from
        var bracketDepth = 0
        var quote = '\u0000'
        while (i < input.length) {
            val c = input[i]
            when {
                quote != '\u0000' -> if (c == quote) quote = '\u0000'
                c == '"' || c == '\'' -> quote = c
                c == '[' -> bracketDepth++
                c == ']' -> bracketDepth--
                c == '>' && bracketDepth <= 0 -> return i + 1
            }
            i++
        }
        return input.length
    }

    private fun readTag(): Event {
        if (input[pos + 1] == '/') {
            val close = input.indexOf('>', pos)
            val end = if (close < 0) input.length else close
            name = localNameOf(input.substring(pos + 2, end).trim())
            pos = if (close < 0) input.length else close + 1
            attributes = emptyList()
            closeElement()
            return emit(Event.END_TAG)
        }
        pos++
        val qualifiedName = readName()
        val rawAttributes = ArrayList<Pair<String, String>>()
        var selfClosing = false
        while (pos < input.length) {
            skipWhitespace()
            if (pos >= input.length) break
            val c = input[pos]
            if (c == '>') {
                pos++
                break
            }
            if (c == '/') {
                selfClosing = true
                pos++
                continue
            }
            selfClosing = false
            val attributeName = readName()
            if (attributeName.isEmpty()) {
                // Garbage inside the tag: skip one character so the loop always advances.
                pos++
                continue
            }
            skipWhitespace()
            var value = ""
            if (pos < input.length && input[pos] == '=') {
                pos++
                skipWhitespace()
                value = readAttributeValue()
            }
            rawAttributes += attributeName to value
        }
        openElement(qualifiedName, rawAttributes)
        if (selfClosing) pendingEndTag = true
        return emit(Event.START_TAG)
    }

    private fun openElement(
        qualifiedName: String,
        rawAttributes: List<Pair<String, String>>,
    ) {
        val declarations = HashMap<String, String>()
        for ((attributeName, value) in rawAttributes) {
            if (attributeName.startsWith("xmlns:")) declarations[attributeName.substring(6)] = value
        }
        namespaceScopes += declarations
        depth++
        name = localNameOf(qualifiedName)
        attributes =
            rawAttributes
                .filter { (attributeName, _) -> attributeName != "xmlns" && !attributeName.startsWith("xmlns:") }
                .map { (attributeName, value) ->
                    val colon = attributeName.indexOf(':')
                    val prefix = if (colon > 0) attributeName.substring(0, colon) else null
                    TtmlXmlAttribute(
                        prefix = prefix,
                        localName = if (colon > 0) attributeName.substring(colon + 1) else attributeName,
                        namespace = prefix?.let(::resolvePrefix),
                        value = value,
                    )
                }
    }

    private fun closeElement() {
        if (depth == 0) return
        depth--
        namespaceScopes.removeAt(namespaceScopes.lastIndex)
    }

    private fun resolvePrefix(prefix: String): String? {
        if (prefix == "xml") return XML_NAMESPACE
        for (i in namespaceScopes.indices.reversed()) {
            namespaceScopes[i][prefix]?.let { return it }
        }
        return null
    }

    private fun readName(): String {
        val start = pos
        while (pos < input.length) {
            val c = input[pos]
            if (c.isWhitespace() || c == '=' || c == '/' || c == '>') break
            pos++
        }
        return input.substring(start, pos)
    }

    private fun readAttributeValue(): String {
        if (pos >= input.length) return ""
        val quote = input[pos]
        val raw =
            if (quote == '"' || quote == '\'') {
                val close = input.indexOf(quote, pos + 1)
                val end = if (close < 0) input.length else close
                val value = input.substring(pos + 1, end)
                pos = if (close < 0) input.length else close + 1
                value
            } else {
                // Unquoted value: not XML, but tolerated.
                val start = pos
                while (pos < input.length && !input[pos].isWhitespace() && input[pos] != '>') pos++
                input.substring(start, pos)
            }
        // Attribute-value normalisation: literal whitespace characters become spaces.
        val normalised = raw.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ')
        return decodeTtmlXmlEntities(normalised)
    }

    private fun skipWhitespace() {
        while (pos < input.length && input[pos].isWhitespace()) pos++
    }

    private companion object {
        const val XML_NAMESPACE = "http://www.w3.org/XML/1998/namespace"

        fun isNameStart(c: Char): Boolean = c.isLetter() || c == '_' || c == ':'

        fun localNameOf(qualifiedName: String): String = qualifiedName.substringAfter(':')
    }
}

/** Decodes the five predefined XML entities and numeric character references in [value]. */
internal fun decodeTtmlXmlEntities(value: String): String {
    if ('&' !in value) return value
    val out = StringBuilder(value.length)
    var i = 0
    while (i < value.length) {
        val c = value[i]
        if (c == '&') {
            val semicolon = value.indexOf(';', i + 1)
            if (semicolon > i + 1 && semicolon - i <= MAX_ENTITY_LENGTH) {
                val decoded = decodeEntity(value.substring(i + 1, semicolon))
                if (decoded != null) {
                    out.append(decoded)
                    i = semicolon + 1
                    continue
                }
            }
        }
        out.append(c)
        i++
    }
    return out.toString()
}

private fun decodeEntity(entity: String): String? =
    when (entity) {
        "lt" -> "<"
        "gt" -> ">"
        "amp" -> "&"
        "quot" -> "\""
        "apos" -> "'"
        else -> {
            if (entity.startsWith('#')) {
                val codePoint =
                    if (entity.startsWith("#x") || entity.startsWith("#X")) {
                        entity.substring(2).toIntOrNull(16)
                    } else {
                        entity.substring(1).toIntOrNull()
                    }
                codePoint?.let(::codePointToString)
            } else {
                null
            }
        }
    }

private fun codePointToString(codePoint: Int): String? =
    when {
        codePoint < 0 || codePoint > 0x10FFFF -> null
        codePoint < 0x10000 -> codePoint.toChar().toString()
        else -> {
            val offset = codePoint - 0x10000
            charArrayOf(((offset shr 10) + 0xD800).toChar(), ((offset and 0x3FF) + 0xDC00).toChar()).concatToString()
        }
    }

private const val MAX_ENTITY_LENGTH = 12
