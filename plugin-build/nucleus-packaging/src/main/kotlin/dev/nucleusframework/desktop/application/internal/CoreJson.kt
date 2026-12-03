package dev.nucleusframework.desktop.application.internal

/**
 * Dependency-free RFC 8259 JSON parser and serializer for internal packaging helpers.
 *
 * Produces standard Kotlin/JVM collections (`MutableMap<String, Any?>`, `MutableList<Any?>`,
 * `String`, `Long`/`Double`, `Boolean`, `null`) as a drop-in, Groovy-free replacement for
 * `groovy.json.JsonSlurper` and `groovy.json.JsonOutput`.
 */
public object CoreJson {
    /** Parses a JSON document string into Kotlin maps, lists, strings, numbers, booleans, or null. */
    public fun parse(text: String): Any? {
        val reader = JsonReader(text)
        val value = reader.readValue()
        reader.skipWhitespace()
        require(reader.isAtEnd()) { "Unexpected trailing JSON content at index ${reader.pos}" }
        return value
    }

    /** Serializes [value] into a compact JSON string. */
    public fun toJson(value: Any?): String = buildString { writeValue(this, value, pretty = false, indent = 0) }

    /** Serializes [value] into a 4-space indented JSON string matching Groovy `JsonOutput.prettyPrint`. */
    public fun toPrettyJson(value: Any?): String = buildString { writeValue(this, value, pretty = true, indent = 0) }

    private fun writeValue(
        sb: StringBuilder,
        value: Any?,
        pretty: Boolean,
        indent: Int,
    ) {
        when (value) {
            null -> sb.append("null")
            is Boolean -> sb.append(value)
            is Number -> sb.append(value)
            is String -> writeString(sb, value)
            is Map<*, *> -> writeObject(sb, value, pretty, indent)
            is Iterable<*> -> writeArray(sb, value.toList(), pretty, indent)
            is Array<*> -> writeArray(sb, value.toList(), pretty, indent)
            else -> writeString(sb, value.toString())
        }
    }

    private fun writeObject(
        sb: StringBuilder,
        map: Map<*, *>,
        pretty: Boolean,
        indent: Int,
    ) {
        if (map.isEmpty()) {
            sb.append("{}")
            return
        }
        sb.append('{')
        var first = true
        val childIndent = indent + INDENT_STEP
        for ((k, v) in map) {
            if (!first) sb.append(',')
            first = false
            if (pretty) {
                sb.append('\n')
                appendSpaces(sb, childIndent)
            }
            writeString(sb, k.toString())
            sb.append(if (pretty) ": " else ":")
            writeValue(sb, v, pretty, childIndent)
        }
        if (pretty) {
            sb.append('\n')
            appendSpaces(sb, indent)
        }
        sb.append('}')
    }

    private fun writeArray(
        sb: StringBuilder,
        list: List<*>,
        pretty: Boolean,
        indent: Int,
    ) {
        if (list.isEmpty()) {
            sb.append("[]")
            return
        }
        sb.append('[')
        val childIndent = indent + INDENT_STEP
        for ((index, item) in list.withIndex()) {
            if (index > 0) sb.append(',')
            if (pretty) {
                sb.append('\n')
                appendSpaces(sb, childIndent)
            }
            writeValue(sb, item, pretty, childIndent)
        }
        if (pretty) {
            sb.append('\n')
            appendSpaces(sb, indent)
        }
        sb.append(']')
    }

    private fun writeString(
        sb: StringBuilder,
        s: String,
    ) {
        sb.append('"')
        for (ch in s) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> {
                    if (ch.code < FIRST_PRINTABLE_ASCII) {
                        sb.append("\\u")
                        sb.append(ch.code.toString(HEX_RADIX).padStart(UNICODE_HEX_LEN, '0'))
                    } else {
                        sb.append(ch)
                    }
                }
            }
        }
        sb.append('"')
    }

    private fun appendSpaces(
        sb: StringBuilder,
        count: Int,
    ) {
        repeat(count) { sb.append(' ') }
    }

    private const val INDENT_STEP = 4
    private const val FIRST_PRINTABLE_ASCII = 0x20
    private const val HEX_RADIX = 16
    private const val UNICODE_HEX_LEN = 4
}

@Suppress("TooManyFunctions")
private class JsonReader(
    private val src: String,
) {
    var pos: Int = 0
        private set

    fun isAtEnd(): Boolean = pos >= src.length

    fun skipWhitespace() {
        while (pos < src.length && src[pos].isJsonWhitespace()) pos++
    }

    fun readValue(): Any? {
        skipWhitespace()
        require(pos < src.length) { "Unexpected end of JSON input" }
        return when (src[pos]) {
            '{' -> readObject()
            '[' -> readArray()
            '"' -> readString()
            't' -> readLiteral("true", true)
            'f' -> readLiteral("false", false)
            'n' -> readLiteral("null", null)
            '-', in '0'..'9' -> readNumber()
            else -> throw IllegalArgumentException("Unexpected JSON character '${src[pos]}' at index $pos")
        }
    }

    private fun readObject(): MutableMap<String, Any?> {
        pos++ // '{'
        val result = LinkedHashMap<String, Any?>()
        skipWhitespace()
        if (peek() == '}') {
            pos++
            return result
        }
        while (true) {
            skipWhitespace()
            require(peek() == '"') { "Expected string key at index $pos" }
            val key = readString()
            skipWhitespace()
            require(peek() == ':') { "Expected ':' after key '$key' at index $pos" }
            pos++
            result[key] = readValue()
            skipWhitespace()
            when (peek()) {
                ',' -> pos++
                '}' -> {
                    pos++
                    return result
                }
                else -> throw IllegalArgumentException("Expected ',' or '}' at index $pos")
            }
        }
    }

    private fun readArray(): MutableList<Any?> {
        pos++ // '['
        val result = ArrayList<Any?>()
        skipWhitespace()
        if (peek() == ']') {
            pos++
            return result
        }
        while (true) {
            result.add(readValue())
            skipWhitespace()
            when (peek()) {
                ',' -> pos++
                ']' -> {
                    pos++
                    return result
                }
                else -> throw IllegalArgumentException("Expected ',' or ']' at index $pos")
            }
        }
    }

    private fun readString(): String {
        pos++ // opening '"'
        val sb = StringBuilder()
        while (pos < src.length) {
            val ch = src[pos++]
            when (ch) {
                '"' -> return sb.toString()
                '\\' -> sb.append(readEscape())
                else -> sb.append(ch)
            }
        }
        throw IllegalArgumentException("Unterminated JSON string")
    }

    private fun readEscape(): Char {
        require(pos < src.length) { "Unterminated escape sequence" }
        return when (val esc = src[pos++]) {
            '"' -> '"'
            '\\' -> '\\'
            '/' -> '/'
            'b' -> '\b'
            'f' -> '\u000C'
            'n' -> '\n'
            'r' -> '\r'
            't' -> '\t'
            'u' -> {
                require(pos + UNICODE_HEX_LEN <= src.length) { "Invalid unicode escape at index $pos" }
                val hex = src.substring(pos, pos + UNICODE_HEX_LEN)
                pos += UNICODE_HEX_LEN
                hex.toInt(HEX_RADIX).toChar()
            }
            else -> throw IllegalArgumentException("Invalid JSON escape '\\$esc' at index ${pos - 1}")
        }
    }

    private fun readNumber(): Number {
        val start = pos
        if (peek() == '-') pos++
        while (pos < src.length && src[pos] in '0'..'9') pos++
        var isFloat = false
        if (peek() == '.') {
            isFloat = true
            pos++
            while (pos < src.length && src[pos] in '0'..'9') pos++
        }
        if (peek() == 'e' || peek() == 'E') {
            isFloat = true
            pos++
            if (peek() == '+' || peek() == '-') pos++
            while (pos < src.length && src[pos] in '0'..'9') pos++
        }
        val raw = src.substring(start, pos)
        return if (isFloat) {
            raw.toDouble()
        } else {
            val l = raw.toLong()
            if (l in Int.MIN_VALUE..Int.MAX_VALUE) l.toInt() else l
        }
    }

    private fun <T> readLiteral(
        literal: String,
        value: T,
    ): T {
        require(src.startsWith(literal, pos)) { "Expected '$literal' at index $pos" }
        pos += literal.length
        return value
    }

    private fun peek(): Char? = if (pos < src.length) src[pos] else null

    private fun Char.isJsonWhitespace(): Boolean = this == ' ' || this == '\t' || this == '\n' || this == '\r'

    private companion object {
        const val HEX_RADIX = 16
        const val UNICODE_HEX_LEN = 4
    }
}
