package dev.nucleusframework.cli.config

import dev.nucleusframework.cli.core.cliFail
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

private const val TRIPLE_QUOTE_LEN = 3
private const val MIN_TRIPLE_QUOTED_LEN = 6
private const val UNICODE_ESCAPE_TAIL = 5
private const val UNICODE_ESCAPE_LEN = 6
private const val HEX_RADIX = 16

/**
 * Lightweight, zero-dependency TOML v1.0 parser converting TOML documents into [JsonObject]
 * trees so `kotlinx.serialization` can decode [NucleusConfig] directly.
 *
 * Supports tables (`[a.b]`), arrays of tables (`[[a.b]]`), dotted keys (`a.b = 1`), inline tables
 * (`{ a = 1 }`), multi-line arrays, basic/literal/multi-line strings, integers, floats, booleans,
 * and `#` comments.
 */
internal object TomlParser {
    private class TableCursor(
        var table: MutableMap<String, Any>,
    )

    /** Parses [content] into a [JsonObject]. */
    fun parse(content: String): JsonObject {
        val root = linkedMapOf<String, Any>()
        val cursor = TableCursor(root)
        val logicalLines = joinMultilineExpressions(content.lines())

        for ((lineNo, rawLine) in logicalLines) {
            val line = stripComment(rawLine).trim()
            if (line.isEmpty()) continue
            when {
                line.startsWith("[[") && line.endsWith("]]") -> {
                    val path = splitKeyPath(line.substring(2, line.length - 2).trim(), lineNo)
                    cursor.table = resolveArrayTable(root, path, lineNo)
                }
                line.startsWith("[") && line.endsWith("]") -> {
                    val path = splitKeyPath(line.substring(1, line.length - 1).trim(), lineNo)
                    cursor.table = resolveTable(root, path, lineNo)
                }
                else -> parseAssignment(line, lineNo, cursor.table)
            }
        }
        return toJsonObject(root)
    }

    private fun parseAssignment(
        line: String,
        lineNo: Int,
        currentTable: MutableMap<String, Any>,
    ) {
        val eqIdx = findAssignmentIndex(line)
        if (eqIdx < 0) cliFail("Invalid TOML syntax at line $lineNo: $line")
        val keyPath = splitKeyPath(line.substring(0, eqIdx).trim(), lineNo)
        val parsedValue = parseValue(line.substring(eqIdx + 1).trim(), lineNo)
        val target =
            if (keyPath.size == 1) {
                currentTable
            } else {
                resolveTable(currentTable, keyPath.dropLast(1), lineNo)
            }
        target[keyPath.last()] = parsedValue
    }

    @Suppress("UNCHECKED_CAST")
    private fun resolveTable(
        root: MutableMap<String, Any>,
        path: List<String>,
        lineNo: Int,
    ): MutableMap<String, Any> =
        path.fold(root) { cur, segment ->
            when (val next = cur[segment]) {
                null -> linkedMapOf<String, Any>().also { cur[segment] = it }
                is MutableMap<*, *> -> next as MutableMap<String, Any>
                is MutableList<*> ->
                    next.lastOrNull() as? MutableMap<String, Any>
                        ?: cliFail("Cannot nest table under array '$segment' at line $lineNo")
                else -> cliFail("TOML key conflict on '$segment' at line $lineNo")
            }
        }

    @Suppress("UNCHECKED_CAST")
    private fun resolveArrayTable(
        root: MutableMap<String, Any>,
        path: List<String>,
        lineNo: Int,
    ): MutableMap<String, Any> {
        val parent = if (path.size == 1) root else resolveTable(root, path.dropLast(1), lineNo)
        val key = path.last()
        val list =
            when (val existing = parent[key]) {
                null -> mutableListOf<Any>().also { parent[key] = it }
                is MutableList<*> -> existing as MutableList<Any>
                else -> cliFail("TOML array-table conflict on '$key' at line $lineNo")
            }
        return linkedMapOf<String, Any>().also { list += it }
    }

    private fun parseValue(
        raw: String,
        lineNo: Int,
    ): Any {
        val trimmed = raw.trim()
        return when {
            isTripleQuoted(trimmed, "\"\"\"") ->
                unescapeBasicString(
                    trimmed.substring(TRIPLE_QUOTE_LEN, trimmed.length - TRIPLE_QUOTE_LEN).removePrefix("\n"),
                )
            isTripleQuoted(trimmed, "'''") ->
                trimmed.substring(TRIPLE_QUOTE_LEN, trimmed.length - TRIPLE_QUOTE_LEN).removePrefix("\n")
            trimmed.startsWith("\"") && trimmed.endsWith("\"") && trimmed.length >= 2 ->
                unescapeBasicString(trimmed.substring(1, trimmed.length - 1))
            trimmed.startsWith("'") && trimmed.endsWith("'") && trimmed.length >= 2 ->
                trimmed.substring(1, trimmed.length - 1)
            trimmed.startsWith("[") && trimmed.endsWith("]") ->
                parseArray(trimmed.substring(1, trimmed.length - 1), lineNo)
            trimmed.startsWith("{") && trimmed.endsWith("}") ->
                parseInlineTable(trimmed.substring(1, trimmed.length - 1), lineNo)
            trimmed == "true" -> true
            trimmed == "false" -> false
            else -> parseNumberOrError(trimmed, lineNo)
        }
    }

    private fun parseNumberOrError(
        trimmed: String,
        lineNo: Int,
    ): Any {
        val clean = trimmed.replace("_", "")
        clean.toLongOrNull()?.let { return it }
        clean.toDoubleOrNull()?.let { return it }
        cliFail("Unsupported TOML value '$trimmed' at line $lineNo")
    }

    private fun parseArray(
        body: String,
        lineNo: Int,
    ): MutableList<Any> =
        splitTopLevel(body, ',')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .mapTo(mutableListOf()) { parseValue(it, lineNo) }

    private fun parseInlineTable(
        body: String,
        lineNo: Int,
    ): MutableMap<String, Any> {
        val map = linkedMapOf<String, Any>()
        for (entry in splitTopLevel(body, ',')) {
            val trimmed = entry.trim()
            if (trimmed.isNotEmpty()) {
                parseAssignment(trimmed, lineNo, map)
            }
        }
        return map
    }

    @Suppress("UNCHECKED_CAST")
    private fun toJsonElement(value: Any): JsonElement =
        when (value) {
            is Map<*, *> -> toJsonObject(value as Map<String, Any>)
            is List<*> -> JsonArray(value.filterNotNull().map(::toJsonElement))
            is String -> JsonPrimitive(value)
            is Boolean -> JsonPrimitive(value)
            is Long -> JsonPrimitive(value)
            is Double -> JsonPrimitive(value)
            else -> JsonPrimitive(value.toString())
        }

    private fun toJsonObject(map: Map<String, Any>): JsonObject =
        JsonObject(map.mapValues { (_, v) -> toJsonElement(v) })
}

private enum class QuoteMode { None, Single, Double, TripleSingle, TripleDouble }

private class LineScanState {
    var bracketDepth: Int = 0
    var braceDepth: Int = 0
    var quoteMode: QuoteMode = QuoteMode.None

    val isBalanced: Boolean
        get() = bracketDepth == 0 && braceDepth == 0 && quoteMode == QuoteMode.None
}

private fun isTripleQuoted(
    text: String,
    delim: String,
): Boolean = text.startsWith(delim) && text.endsWith(delim) && text.length >= MIN_TRIPLE_QUOTED_LEN

private fun joinMultilineExpressions(lines: List<String>): List<Pair<Int, String>> {
    val result = mutableListOf<Pair<Int, String>>()
    val buf = StringBuilder()
    var startLine = 1
    val state = LineScanState()

    for ((index, raw) in lines.withIndex()) {
        if (buf.isEmpty()) {
            startLine = index + 1
            buf.append(raw)
        } else {
            buf.append('\n').append(raw)
        }
        scanLineForDepth(raw, state)
        if (state.isBalanced) {
            result += startLine to buf.toString()
            buf.clear()
        }
    }
    if (buf.isNotEmpty()) {
        result += startLine to buf.toString()
    }
    return result
}

private fun scanLineForDepth(
    raw: String,
    state: LineScanState,
) {
    var i = 0
    while (i < raw.length) {
        val c = raw[i]
        val step = advanceQuoteOrDepth(raw, i, c, state)
        if (step < 0) return
        i += step
    }
    if (state.quoteMode == QuoteMode.Single || state.quoteMode == QuoteMode.Double) {
        state.quoteMode = QuoteMode.None
    }
}

private fun advanceQuoteOrDepth(
    raw: String,
    i: Int,
    c: Char,
    state: LineScanState,
): Int =
    when (state.quoteMode) {
        QuoteMode.TripleDouble ->
            when {
                raw.startsWith("\"\"\"", i) -> {
                    state.quoteMode = QuoteMode.None
                    TRIPLE_QUOTE_LEN
                }
                c == '\\' -> 2
                else -> 1
            }
        QuoteMode.TripleSingle ->
            if (raw.startsWith("'''", i)) {
                state.quoteMode = QuoteMode.None
                TRIPLE_QUOTE_LEN
            } else {
                1
            }
        QuoteMode.Double ->
            when (c) {
                '\\' -> 2
                '"' -> {
                    state.quoteMode = QuoteMode.None
                    1
                }
                else -> 1
            }
        QuoteMode.Single -> {
            if (c == '\'') state.quoteMode = QuoteMode.None
            1
        }
        QuoteMode.None -> advanceUnquotedDepth(raw, i, c, state)
    }

private fun advanceUnquotedDepth(
    raw: String,
    i: Int,
    c: Char,
    state: LineScanState,
): Int =
    when {
        raw.startsWith("\"\"\"", i) -> {
            state.quoteMode = QuoteMode.TripleDouble
            TRIPLE_QUOTE_LEN
        }
        raw.startsWith("'''", i) -> {
            state.quoteMode = QuoteMode.TripleSingle
            TRIPLE_QUOTE_LEN
        }
        c == '"' -> {
            state.quoteMode = QuoteMode.Double
            1
        }
        c == '\'' -> {
            state.quoteMode = QuoteMode.Single
            1
        }
        c == '#' -> -1
        c == '[' -> {
            state.bracketDepth++
            1
        }
        c == ']' -> {
            state.bracketDepth = (state.bracketDepth - 1).coerceAtLeast(0)
            1
        }
        c == '{' -> {
            state.braceDepth++
            1
        }
        c == '}' -> {
            state.braceDepth = (state.braceDepth - 1).coerceAtLeast(0)
            1
        }
        else -> 1
    }

private fun stripComment(text: String): String {
    val state = LineScanState()
    val out = StringBuilder(text.length)
    var i = 0
    while (i < text.length) {
        val c = text[i]
        if (state.quoteMode == QuoteMode.None && c == '#') {
            while (i < text.length && text[i] != '\n') i++
        } else {
            val step = advanceQuoteOrDepth(text, i, c, state).coerceAtLeast(1)
            val end = (i + step).coerceAtMost(text.length)
            out.append(text, i, end)
            i = end
        }
    }
    return out.toString()
}

private fun findAssignmentIndex(line: String): Int {
    var inDouble = false
    var inSingle = false
    for (i in line.indices) {
        val c = line[i]
        when {
            inDouble && c == '\\' -> continue
            c == '"' && !inSingle -> inDouble = !inDouble
            c == '\'' && !inDouble -> inSingle = !inSingle
            c == '=' && !inDouble && !inSingle -> return i
        }
    }
    return -1
}

private fun splitKeyPath(
    raw: String,
    lineNo: Int,
): List<String> {
    val parts = mutableListOf<String>()
    val cur = StringBuilder()
    var inDouble = false
    var inSingle = false
    for (c in raw) {
        when {
            c == '"' && !inSingle -> inDouble = !inDouble
            c == '\'' && !inDouble -> inSingle = !inSingle
            c == '.' && !inDouble && !inSingle -> {
                parts += cur.toString().trim()
                cur.clear()
            }
            else -> cur.append(c)
        }
    }
    parts += cur.toString().trim()
    if (parts.any { it.isEmpty() }) {
        cliFail("Invalid TOML key path '$raw' at line $lineNo")
    }
    return parts
}

private fun splitTopLevel(
    text: String,
    delimiter: Char,
): List<String> {
    val parts = mutableListOf<String>()
    val cur = StringBuilder()
    val state = LineScanState()
    var i = 0
    while (i < text.length) {
        val c = text[i]
        if (state.isBalanced && c == delimiter) {
            parts += cur.toString()
            cur.clear()
            i++
        } else {
            val step = advanceQuoteOrDepth(text, i, c, state).coerceAtLeast(1)
            val end = (i + step).coerceAtMost(text.length)
            cur.append(text, i, end)
            i = end
        }
    }
    parts += cur.toString()
    return parts
}

private fun unescapeBasicString(raw: String): String {
    val out = StringBuilder(raw.length)
    var i = 0
    while (i < raw.length) {
        val c = raw[i]
        if (c == '\\' && i + 1 < raw.length) {
            i += appendEscape(raw, i, out)
        } else {
            out.append(c)
            i++
        }
    }
    return out.toString()
}

private fun appendEscape(
    raw: String,
    index: Int,
    out: StringBuilder,
): Int {
    val next = raw[index + 1]
    if (next == 'u' && index + UNICODE_ESCAPE_TAIL < raw.length) {
        val code = raw.substring(index + 2, index + UNICODE_ESCAPE_LEN).toInt(HEX_RADIX)
        out.append(code.toChar())
        return UNICODE_ESCAPE_LEN
    }
    val mapped =
        when (next) {
            'n' -> '\n'
            'r' -> '\r'
            't' -> '\t'
            'b' -> '\b'
            '"' -> '"'
            '\\' -> '\\'
            else -> next
        }
    out.append(mapped)
    return 2
}
