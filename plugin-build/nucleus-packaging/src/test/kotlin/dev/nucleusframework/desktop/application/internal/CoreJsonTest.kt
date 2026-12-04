package dev.nucleusframework.desktop.application.internal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CoreJsonTest {
    @Test
    fun `parses nested objects arrays escapes and primitives`() {
        val raw =
            """
            {
              "name": "Nucleus\n\"App\"",
              "version": 25,
              "ratio": 1.5,
              "enabled": true,
              "disabled": false,
              "missing": null,
              "unicode": "\u0041\u0042",
              "items": [1, "two", {"k": "v"}]
            }
            """.trimIndent()

        @Suppress("UNCHECKED_CAST")
        val parsed = CoreJson.parse(raw) as Map<String, Any?>
        assertEquals("Nucleus\n\"App\"", parsed["name"])
        assertEquals(25, parsed["version"])
        assertEquals(1.5, parsed["ratio"])
        assertEquals(true, parsed["enabled"])
        assertEquals(false, parsed["disabled"])
        assertNull(parsed["missing"])
        assertEquals("AB", parsed["unicode"])

        @Suppress("UNCHECKED_CAST")
        val items = parsed["items"] as List<Any?>
        assertEquals(3, items.size)
        assertEquals(1, items[0])
        assertEquals("two", items[1])
        assertEquals(mapOf("k" to "v"), items[2])
    }

    @Test
    fun `round-trips pretty JSON`() {
        val original =
            linkedMapOf<String, Any?>(
                "reflection" to
                    listOf(
                        linkedMapOf<String, Any?>(
                            "type" to "com.example.Main",
                            "allDeclaredMethods" to true,
                        ),
                    ),
                "emptyList" to emptyList<Any>(),
                "emptyMap" to emptyMap<String, Any>(),
            )
        val pretty = CoreJson.toPrettyJson(original)
        val reparsed = CoreJson.parse(pretty)
        assertEquals(original, reparsed)
    }
}
