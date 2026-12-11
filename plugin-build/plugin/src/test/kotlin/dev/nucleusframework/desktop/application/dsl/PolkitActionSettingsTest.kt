package dev.nucleusframework.desktop.application.dsl

import org.junit.Assert.assertThrows
import org.junit.Test

class PolkitActionSettingsTest {
    @Test
    fun `the DSL rejects unusable actions when they are declared`() {
        val settings = PolkitActionSettings()
        assertThrows(IllegalArgumentException::class.java) { settings.action("../evil") { it.message = "x" } }
        assertThrows(IllegalArgumentException::class.java) { settings.action("a b") { it.message = "x" } }
        assertThrows(IllegalArgumentException::class.java) { settings.action("com.example.none") { } }
        assertThrows(IllegalArgumentException::class.java) { settings.action("com.example.n") { it.message = "a\nb" } }
        assertThrows(IllegalArgumentException::class.java) { settings.action("com.example.c") { it.message = "a]]>b" } }
        settings.action("com.example.once") { it.message = "x" }
        assertThrows(IllegalArgumentException::class.java) { settings.action("com.example.once") { it.message = "y" } }
    }
}
