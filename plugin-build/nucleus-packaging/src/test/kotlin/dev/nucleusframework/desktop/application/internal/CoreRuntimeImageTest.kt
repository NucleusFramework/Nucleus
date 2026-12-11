package dev.nucleusframework.desktop.application.internal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CoreRuntimeImageTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `parses suggested modules resolves jlink modules and computes deterministic cert alias`() {
        val sampleOutput = "Warning: split package\njava.sql,java.base,java.logging,java.instrument\njava.sql\n"
        val parsed = CoreRuntimeImage.parseSuggestedModules(sampleOutput, excludeDefaultModules = true)
        assertEquals(listOf("java.instrument", "java.sql"), parsed)

        val parsedAll = CoreRuntimeImage.parseSuggestedModules(sampleOutput, excludeDefaultModules = false)
        assertEquals(listOf("java.base", "java.instrument", "java.logging", "java.sql"), parsedAll)

        val resolvedAll =
            CoreRuntimeImage.resolveJlinkModules(
                includeAllModules = true,
                availableModules = listOf("java.base", "jdk.jlink", "java.desktop"),
                configuredModules = emptyList(),
            )
        assertFalse(resolvedAll.contains("jdk.jlink"))
        assertEquals(listOf("java.base", "java.desktop"), resolvedAll)

        assertEquals("zip-6", CoreRuntimeImage.defaultJlinkCompressionArg(25))
        assertEquals("2", CoreRuntimeImage.defaultJlinkCompressionArg(17))

        val cert = tempFolder.newFile("Corp Root CA.crt").apply { writeText("CERTDATA") }
        val alias = CoreRuntimeImage.certAlias(cert)
        assertTrue(alias.startsWith("corp-root-ca-"))
        assertEquals(alias, CoreRuntimeImage.certAlias(cert))
    }
}
