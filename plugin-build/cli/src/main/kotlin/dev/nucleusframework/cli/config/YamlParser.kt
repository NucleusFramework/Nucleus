package dev.nucleusframework.cli.config

import dev.nucleusframework.cli.core.cliFail
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Lightweight, zero-dependency YAML subset parser tailored for declarative `nucleus.yaml`
 * configuration files, producing [JsonObject] trees for `kotlinx.serialization`.
 *
 * Supports nested mappings, block sequences (`- item`, `- key: val`), flow sequences (`[a, b]`),
 * flow mappings (`{ a: 1 }`), quoted/unquoted scalars, block literals (`|`), and `#` comments.
 */
internal object YamlParser {
    private data class YamlLine(
        val lineNo: Int,
        val indent: Int,
        val text: String,
    )

    /** Parses [content] into a [JsonObject]. */
    fun parse(content: String): JsonObject {
        val lines =
            content
                .lines()
                .mapIndexedNotNull { idx, raw ->
                    val stripped = YamlScalarParser.stripComment(raw)
                    if (stripped.isBlank() || stripped.trim() == "---" || stripped.trim() == "...") {
                        null
                    } else {
                        val indent = stripped.indexOfFirst { it != ' ' }.coerceAtLeast(0)
                        YamlLine(idx + 1, indent, stripped.substring(indent).trimEnd())
                    }
                }
        if (lines.isEmpty()) return JsonObject(emptyMap())
        val (element, _) = parseBlock(lines, 0, lines.first().indent)
        return element as? JsonObject
            ?: cliFail("Top-level nucleus.yaml must be a YAML mapping")
    }

    private fun parseBlock(
        lines: List<YamlLine>,
        startIndex: Int,
        expectedIndent: Int,
    ): Pair<JsonElement, Int> {
        val first = lines[startIndex]
        return if (YamlScalarParser.isSequencePrefix(first.text)) {
            parseSequence(lines, startIndex, expectedIndent)
        } else {
            parseMapping(lines, startIndex, expectedIndent)
        }
    }

    private fun parseMapping(
        lines: List<YamlLine>,
        startIndex: Int,
        indent: Int,
    ): Pair<JsonObject, Int> {
        val map = linkedMapOf<String, JsonElement>()
        var idx = startIndex
        while (idx < lines.size && isMappingLine(lines[idx], indent)) {
            val line = lines[idx]
            val colonIdx = YamlScalarParser.findMappingColon(line.text)
            if (colonIdx < 0) {
                cliFail("Expected 'key: value' at YAML line ${line.lineNo}: ${line.text}")
            }
            val key = YamlScalarParser.unquote(line.text.substring(0, colonIdx).trim())
            val rest = line.text.substring(colonIdx + 1).trim()
            val (value, nextIdx) = readMappingValue(lines, idx + 1, indent, rest, line.lineNo)
            map[key] = value
            idx = nextIdx
        }
        return JsonObject(map) to idx
    }

    private fun isMappingLine(
        line: YamlLine,
        indent: Int,
    ): Boolean {
        if (line.indent < indent) return false
        if (line.indent > indent) {
            cliFail("Unexpected YAML indentation at line ${line.lineNo}: ${line.text}")
        }
        return !YamlScalarParser.isSequencePrefix(line.text)
    }

    private fun readMappingValue(
        lines: List<YamlLine>,
        nextIndex: Int,
        indent: Int,
        rest: String,
        lineNo: Int,
    ): Pair<JsonElement, Int> =
        when {
            rest == "|" || rest == "|-" || rest == ">" || rest == ">-" -> {
                val (blockStr, after) = readBlockScalar(lines, nextIndex, indent, fold = rest.startsWith(">"))
                JsonPrimitive(blockStr) to after
            }
            rest.isEmpty() -> readEmptyMappingValue(lines, nextIndex, indent)
            else -> YamlScalarParser.parseInlineValue(rest, lineNo) to nextIndex
        }

    private fun readEmptyMappingValue(
        lines: List<YamlLine>,
        idx: Int,
        indent: Int,
    ): Pair<JsonElement, Int> =
        when {
            idx < lines.size && lines[idx].indent > indent -> parseBlock(lines, idx, lines[idx].indent)
            idx < lines.size && lines[idx].indent == indent && YamlScalarParser.isSequencePrefix(lines[idx].text) ->
                parseSequence(lines, idx, indent)
            else -> JsonNull to idx
        }

    private fun parseSequence(
        lines: List<YamlLine>,
        startIndex: Int,
        indent: Int,
    ): Pair<JsonArray, Int> {
        val items = mutableListOf<JsonElement>()
        var idx = startIndex
        while (idx < lines.size && isSequenceLine(lines[idx], indent)) {
            val line = lines[idx]
            val afterDash = line.text.removePrefix("-").trimStart()
            val (item, nextIdx) = readSequenceItem(lines, idx + 1, indent, afterDash, line.lineNo)
            items += item
            idx = nextIdx
        }
        return JsonArray(items) to idx
    }

    private fun isSequenceLine(
        line: YamlLine,
        indent: Int,
    ): Boolean {
        if (line.indent < indent) return false
        if (line.indent > indent) {
            cliFail("Unexpected YAML sequence indentation at line ${line.lineNo}")
        }
        return YamlScalarParser.isSequencePrefix(line.text)
    }

    private fun readSequenceItem(
        lines: List<YamlLine>,
        startIdx: Int,
        indent: Int,
        afterDash: String,
        lineNo: Int,
    ): Pair<JsonElement, Int> =
        when {
            afterDash.isEmpty() ->
                if (startIdx < lines.size && lines[startIdx].indent > indent) {
                    parseBlock(lines, startIdx, lines[startIdx].indent)
                } else {
                    JsonNull to startIdx
                }
            YamlScalarParser.findMappingColon(afterDash) >= 0 && !afterDash.startsWith("{") -> {
                val syntheticIndent = indent + 2
                val synthetic = mutableListOf(YamlLine(lineNo, syntheticIndent, afterDash))
                var idx = startIdx
                while (idx < lines.size && lines[idx].indent >= syntheticIndent) {
                    synthetic += lines[idx]
                    idx++
                }
                val (obj, _) = parseMapping(synthetic, 0, syntheticIndent)
                obj to idx
            }
            else -> YamlScalarParser.parseInlineValue(afterDash, lineNo) to startIdx
        }

    private fun readBlockScalar(
        lines: List<YamlLine>,
        startIndex: Int,
        parentIndent: Int,
        fold: Boolean,
    ): Pair<String, Int> {
        val collected = mutableListOf<String>()
        var idx = startIndex
        val baseIndent =
            if (idx < lines.size && lines[idx].indent > parentIndent) lines[idx].indent else parentIndent + 2
        while (idx < lines.size && lines[idx].indent >= baseIndent) {
            val extraSpaces = " ".repeat((lines[idx].indent - baseIndent).coerceAtLeast(0))
            collected += extraSpaces + lines[idx].text
            idx++
        }
        val sep = if (fold) " " else "\n"
        return collected.joinToString(sep) to idx
    }
}
