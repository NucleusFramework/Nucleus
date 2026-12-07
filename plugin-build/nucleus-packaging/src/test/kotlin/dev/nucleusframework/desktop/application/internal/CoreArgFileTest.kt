package dev.nucleusframework.desktop.application.internal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CoreArgFileTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `quotes every token and escapes quotes and backslashes`() {
        assertEquals("\"\"", CoreArgFile.escapeToken(""))
        assertEquals("\"-Xmx512m\"", CoreArgFile.escapeToken("-Xmx512m"))
        assertEquals("\"-Dvendor=O'Neil\"", CoreArgFile.escapeToken("-Dvendor=O'Neil"))
        assertEquals("\"#tag\"", CoreArgFile.escapeToken("#tag"))
        assertEquals("\"hello world\"", CoreArgFile.escapeToken("hello world"))
        assertEquals("\"C:\\\\Program Files\\\\App\"", CoreArgFile.escapeToken("C:\\Program Files\\App"))
        assertEquals("\"--opt=\\\"quoted\\\"\"", CoreArgFile.escapeToken("--opt=\"quoted\""))
    }

    @Test
    fun `rejects tokens containing newlines`() {
        assertThrows(IllegalArgumentException::class.java) {
            CoreArgFile.escapeToken("line1\nline2")
        }
    }

    @Test
    fun `writes escaped argfile tokens one per line`() {
        val file = tempFolder.newFolder("args").resolve("sub/test.args")
        CoreArgFile.writeArgFile(file, listOf("-jar", "/tmp/my app/demo.jar", "-Dfoo=bar"))
        assertEquals(
            listOf("\"-jar\"", "\"/tmp/my app/demo.jar\"", "\"-Dfoo=bar\""),
            file.readLines(Charsets.UTF_8),
        )
    }
}
