package dev.nucleusframework.desktop.application.internal

import dev.nucleusframework.desktop.application.internal.NsisIncludeBuilder.appendAppDataRemoval
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NsisAppDataRemovalTest {
    @Test
    fun `plain file names are kept verbatim`() {
        assertEquals("ZstdDemo", NsisIncludeBuilder.appDataDirNameOrNull("ZstdDemo"))
        assertEquals("My App", NsisIncludeBuilder.appDataDirNameOrNull("My App"))
        assertEquals("com.example.app", NsisIncludeBuilder.appDataDirNameOrNull("com.example.app"))
    }

    @Test
    fun `names that would escape the app data directory are refused`() {
        for (unsafe in listOf("", ".", "..", "a\\b", "a/b", "..\\Local", "C:", "name.", "name ")) {
            assertNull("'$unsafe' must be refused", NsisIncludeBuilder.appDataDirNameOrNull(unsafe))
        }
    }

    @Test
    fun `removal mirrors electron-builder's delete-app-data condition`() {
        val script = buildString { appendAppDataRemoval("My App") }

        assertTrue(script.contains("RMDir /r \"\$APPDATA\\My App\""))
        assertTrue(script.contains("\${GetOptions} \$R0 \"--delete-app-data\" \$R1"))
        assertTrue(script.contains("\${ifNot} \${isUpdated}"))
        assertTrue(script.contains("SetShellVarContext current"))
    }

    @Test
    fun `dollar signs are escaped for NSIS`() {
        val script = buildString { appendAppDataRemoval("A\$B") }

        assertTrue(script.contains("RMDir /r \"\$APPDATA\\A\$\$B\""))
    }
}
