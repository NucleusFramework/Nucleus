package dev.nucleusframework.cli.config

import dev.nucleusframework.cli.core.cliFail
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Inline scalar, flow collection, and lexical scanning helpers for [YamlParser]. */
internal object YamlScalarParser {
    fun parseInlineValue(
        raw: String,
        lineNo: Int,
    ): JsonElement {
        val trimmed = raw.trim()
        return when {
            trimmed.startsWith("[") && trimmed.endsWith("]") -> parseFlowArray(trimmed, lineNo)
            trimmed.startsWith("{") && trimmed.endsWith("}") -> parseFlowMap(trimmed, lineNo)
            trimmed == "null" || trimmed == "~" -> JsonNull
            trimmed == "true" -> JsonPrimitive(true)
            trimmed == "false" -> JsonPrimitive(false)
            isQuotedScalar(trimmed) -> JsonPrimitive(unquote(trimmed))
            else ->
                trimmed.toLongOrNull()?.let(::JsonPrimitive)
                    ?: trimmed.toDoubleOrNull()?.let(::JsonPrimitive)
                    ?: JsonPrimitive(trimmed)
        }
    }

    fun isSequencePrefix(text: String): Boolean = text == "-" || text.startsWith("- ")

    fun findMappingColon(line: String): Int {
        var inDouble = false
        var inSingle = false
        for (i in line.indices) {
            val c = line[i]
            when {
                c == '"' && !inSingle -> inDouble = !inDouble
                c == '\'' && !inDouble -> inSingle = !inSingle
                c == ':' && !inDouble && !inSingle -> {
                    if (i == line.lastIndex || line[i + 1] == ' ') return i
                }
            }
        }
        return -1
    }

    fun stripComment(raw: String): String {
        var inDouble = false
        var inSingle = false
        for (i in raw.indices) {
            val c = raw[i]
            when {
                c == '"' && !inSingle -> inDouble = !inDouble
                c == '\'' && !inDouble -> inSingle = !inSingle
                c == '#' && !inDouble && !inSingle && (i == 0 || raw[i - 1].isWhitespace()) -> {
                    return raw.substring(0, i)
                }
            }
        }
        return raw
    }

    fun unquote(raw: String): String =
        when {
            raw.startsWith("\"") && raw.endsWith("\"") && raw.length >= 2 ->
                raw
                    .substring(1, raw.length - 1)
                    .replace("\\n", "\n")
                    .replace("\\t", "\t")
                    .replace("\\\"", "\"")
                    .replace("\\\\", "\\")
            raw.startsWith("'") && raw.endsWith("'") && raw.length >= 2 ->
                raw.substring(1, raw.length - 1).replace("''", "'")
            else -> raw
        }

    private fun isQuotedScalar(s: String): Boolean =
        s.length >= 2 && ((s.startsWith("\"") && s.endsWith("\"")) || (s.startsWith("'") && s.endsWith("'")))

    private fun parseFlowArray(
        trimmed: String,
        lineNo: Int,
    ): JsonArray {
        val inner = trimmed.substring(1, trimmed.length - 1).trim()
        return if (inner.isEmpty()) {
            JsonArray(emptyList())
        } else {
            JsonArray(splitFlow(inner).map { parseInlineValue(it, lineNo) })
        }
    }

    private fun parseFlowMap(
        trimmed: String,
        lineNo: Int,
    ): JsonObject {
        val inner = trimmed.substring(1, trimmed.length - 1).trim()
        if (inner.isEmpty()) return JsonObject(emptyMap())
        val entries =
            splitFlow(inner).associate { pair ->
                val colon = findMappingColon(pair)
                if (colon < 0) cliFail("Invalid YAML flow map at line $lineNo: $pair")
                unquote(pair.substring(0, colon).trim()) to
                    parseInlineValue(pair.substring(colon + 1).trim(), lineNo)
            }
        return JsonObject(entries)
    }

    private fun splitFlow(text: String): List<String> {
        val parts = mutableListOf<String>()
        val cur = StringBuilder()
        var depth = 0
        var inDouble = false
        var inSingle = false
        for (c in text) {
            when {
                c == '"' && !inSingle -> {
                    inDouble = !inDouble
                    cur.append(c)
                }
                c == '\'' && !inDouble -> {
                    inSingle = !inSingle
                    cur.append(c)
                }
                !inDouble && !inSingle && (c == '[' || c == '{') -> {
                    depth++
                    cur.append(c)
                }
                !inDouble && !inSingle && (c == ']' || c == '}') -> {
                    depth--
                    cur.append(c)
                }
                !inDouble && !inSingle && depth == 0 && c == ',' -> {
                    parts += cur.toString().trim()
                    cur.clear()
                }
                else -> cur.append(c)
            }
        }
        val last = cur.toString().trim()
        if (last.isNotEmpty()) parts += last
        return parts
    }
}
