package dev.nucleusframework.desktop.application.internal

import dev.nucleusframework.desktop.application.dsl.InfoPlistSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class MacInfoPlistLocalizationsTest {
    @Test
    fun `dsl merges repeated languages and rejects invalid ones`() {
        val settings = InfoPlistSettings()
        settings.localization("pt-BR", mapOf("A" to "1"))
        settings.localization("pt-BR", mapOf("B" to "2", "A" to "3"))

        assertEquals(mapOf("pt-BR" to mapOf("A" to "3", "B" to "2")), settings.localizedStrings)
        assertThrows(IllegalArgumentException::class.java) { settings.localization("../de", emptyMap()) }
    }
}
