package dev.nucleusframework.desktop.application.internal

import dev.nucleusframework.packaging.NoopNucleusLogger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CoreNotarizationTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `extracts submission id formats failure and refreshes update yml checksums`() {
        val stdout = "  id: 12345678-abcd-1234-abcd-1234567890ab\n  status: Invalid\n"
        assertEquals("12345678-abcd-1234-abcd-1234567890ab", CoreNotarization.extractSubmissionId(stdout))
        assertTrue(CoreNotarization.isSubmissionInvalid(0, stdout))
        assertFalse(CoreNotarization.isSubmissionInvalid(0, "status: Accepted"))

        val msg = CoreNotarization.failureMessage("Demo.dmg", "uuid-1", 1, appleLog = "{\"status\":\"Invalid\"}")
        assertTrue(msg.contains("Demo.dmg"))
        assertTrue(msg.contains("Submission ID: uuid-1"))
        assertTrue(msg.contains("Apple notarization log:"))

        val dir = tempFolder.newFolder("notary")
        val dmg = dir.resolve("Demo-1.0.0.dmg").apply { writeBytes("signed-dmg-bytes".toByteArray()) }
        val yml = dir.resolve("latest-mac.yml").apply {
            writeText(
                """
                version: 1.0.0
                files:
                  - url: Demo-1.0.0.dmg
                    sha512: OLD_HASH
                    size: 1
                path: Demo-1.0.0.dmg
                sha512: OLD_HASH
                """.trimIndent(),
            )
        }
        CoreNotarization.refreshUpdateMetadata(dmg, NoopNucleusLogger)
        val refreshed = yml.readText()
        assertFalse(refreshed.contains("OLD_HASH"))
        assertTrue(refreshed.contains("size: ${dmg.length()}"))
    }
}
