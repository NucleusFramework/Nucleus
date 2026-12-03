package dev.nucleusframework.cli.config

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.SerialKind
import kotlinx.serialization.descriptors.StructureKind
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Generates a JSON Schema Draft 2020-12 document directly from [NucleusConfig.serializer] so
 * IntelliJ IDEA, Android Studio, VS Code, and Zed get zero-maintenance autocompletion and
 * validation for `nucleus.toml`, `nucleus.yaml`, and `nucleus.json`.
 */
@OptIn(ExperimentalSerializationApi::class)
object JsonSchemaGenerator {
    private val prettyJson = Json { prettyPrint = true }

    /** Renders the complete JSON Schema string for [NucleusConfig]. */
    fun generate(): String {
        val defs = linkedMapOf<String, JsonObject>()
        val rootRef = descriptorToSchema(NucleusConfig.serializer().descriptor, defs)
        val root =
            buildJsonObject {
                put("\$schema", "https://json-schema.org/draft/2020-12/schema")
                put("\$id", "https://nucleusframework.dev/schema/v1/nucleus.schema.json")
                put("title", "Nucleus Packaging Configuration")
                put(
                    "description",
                    "Declarative configuration for Nucleus CLI desktop packaging (JVM & GraalVM).",
                )
                for ((k, v) in rootRef) {
                    put(k, v)
                }
                put("\$defs", JsonObject(defs))
            }
        return prettyJson.encodeToString(JsonObject.serializer(), root) + "\n"
    }

    private fun descriptorToSchema(
        descriptor: SerialDescriptor,
        defs: MutableMap<String, JsonObject>,
    ): JsonObject =
        when (descriptor.kind) {
            PrimitiveKind.STRING, PrimitiveKind.CHAR -> buildJsonObject { put("type", "string") }
            PrimitiveKind.BOOLEAN -> buildJsonObject { put("type", "boolean") }
            PrimitiveKind.INT, PrimitiveKind.LONG, PrimitiveKind.SHORT, PrimitiveKind.BYTE ->
                buildJsonObject { put("type", "integer") }
            PrimitiveKind.FLOAT, PrimitiveKind.DOUBLE -> buildJsonObject { put("type", "number") }
            SerialKind.ENUM -> {
                val values = (0 until descriptor.elementsCount).map { JsonPrimitive(descriptor.getElementName(it)) }
                buildJsonObject {
                    put("type", "string")
                    put("enum", JsonArray(values))
                }
            }
            StructureKind.LIST -> {
                val itemSchema = descriptorToSchema(descriptor.getElementDescriptor(0), defs)
                buildJsonObject {
                    put("type", "array")
                    put("items", itemSchema)
                }
            }
            StructureKind.MAP -> {
                val valueSchema = descriptorToSchema(descriptor.getElementDescriptor(1), defs)
                buildJsonObject {
                    put("type", "object")
                    put("additionalProperties", valueSchema)
                }
            }
            StructureKind.CLASS, StructureKind.OBJECT -> {
                val defName = descriptor.serialName.substringAfterLast('.').removeSuffix("?")
                if (defName == "NucleusConfig") {
                    buildObjectSchema(descriptor, defs)
                } else {
                    if (defName !in defs) {
                        defs[defName] = buildJsonObject { put("type", "object") }
                        defs[defName] = buildObjectSchema(descriptor, defs)
                    }
                    buildJsonObject { put("\$ref", "#/\$defs/$defName") }
                }
            }
            else -> buildJsonObject { put("type", "object") }
        }

    private fun buildObjectSchema(
        descriptor: SerialDescriptor,
        defs: MutableMap<String, JsonObject>,
    ): JsonObject {
        val props = linkedMapOf<String, JsonObject>()
        val required = mutableListOf<JsonPrimitive>()
        for (i in 0 until descriptor.elementsCount) {
            val name = descriptor.getElementName(i)
            val childDesc = descriptor.getElementDescriptor(i)
            val childSchema = descriptorToSchema(childDesc, defs)
            props[name] = childSchema
            if (!descriptor.isElementOptional(i) && !childDesc.isNullable) {
                required += JsonPrimitive(name)
            }
        }
        return buildJsonObject {
            put("type", "object")
            put("additionalProperties", false)
            put("properties", JsonObject(props))
            if (required.isNotEmpty()) {
                put("required", JsonArray(required))
            }
        }
    }
}
