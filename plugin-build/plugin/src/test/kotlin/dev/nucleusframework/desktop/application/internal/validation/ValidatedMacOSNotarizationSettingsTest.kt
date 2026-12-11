package dev.nucleusframework.desktop.application.internal.validation

import dev.nucleusframework.desktop.application.dsl.MacOSNotarizationSettings
import org.gradle.testfixtures.ProjectBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ValidatedMacOSNotarizationSettingsTest {
    private fun newSettings(): MacOSNotarizationSettings {
        val project = ProjectBuilder.builder().build()
        return project.objects.newInstance(MacOSNotarizationSettings::class.java)
    }

    private fun assertFailsWith(message: String, block: () -> Unit) {
        try {
            block()
            fail("Expected IllegalStateException containing: $message")
        } catch (e: IllegalStateException) {
            assertTrue(
                "Expected message to contain '$message', got: ${e.message}",
                e.message?.contains(message) == true,
            )
        }
    }

    @Test
    fun `null settings reject with not-provided error`() {
        val settings: MacOSNotarizationSettings? = null
        assertFailsWith("notarization settings are not provided") {
            settings.validate()
        }
    }

    @Test
    fun `no mode configured fails with explicit guidance`() {
        val settings = newSettings()
        assertFailsWith("no authentication mode configured") {
            settings.validate()
        }
    }

    @Test
    fun `complete apple-id mode validates as AppleId auth`() {
        val settings = newSettings()
        settings.appleID.set("dev@example.com")
        settings.password.set("@keychain:AC_PASSWORD")
        settings.teamID.set("TEAMID")

        val validated = settings.validate()
        assertEquals("dev@example.com", validated.config.appleID)
        assertEquals("@keychain:AC_PASSWORD", validated.config.password)
        assertEquals("TEAMID", validated.config.teamID)
    }

    @Test
    fun `apple-id missing password fails`() {
        val settings = newSettings()
        settings.appleID.set("dev@example.com")
        settings.teamID.set("TEAMID")

        assertFailsWith("password is null or empty") {
            settings.validate()
        }
    }

    @Test
    fun `apple-id missing teamID fails`() {
        val settings = newSettings()
        settings.appleID.set("dev@example.com")
        settings.password.set("pwd")

        assertFailsWith("teamID is null or empty") {
            settings.validate()
        }
    }

    @Test
    fun `apple-id missing appleID fails`() {
        val settings = newSettings()
        settings.password.set("pwd")
        settings.teamID.set("TEAMID")

        assertFailsWith("appleID is null or empty") {
            settings.validate()
        }
    }

    @Test
    fun `keychainProfile alone validates with null path`() {
        val settings = newSettings()
        settings.keychainProfile.set("AC_PASSWORD")

        val validated = settings.validate()
        assertEquals("AC_PASSWORD", validated.config.keychainProfile)
        assertNull(validated.config.keychainPath)
    }

    @Test
    fun `keychainProfile with explicit keychainPath validates`() {
        val settings = newSettings()
        settings.keychainProfile.set("AC_PASSWORD")
        settings.keychainPath.set("/Users/me/Library/Keychains/login.keychain-db")

        val validated = settings.validate()
        assertEquals("AC_PASSWORD", validated.config.keychainProfile)
        assertEquals("/Users/me/Library/Keychains/login.keychain-db", validated.config.keychainPath)
    }

    @Test
    fun `apple-id and keychainProfile together fail with mutual-exclusivity error`() {
        val settings = newSettings()
        settings.appleID.set("dev@example.com")
        settings.password.set("pwd")
        settings.teamID.set("TEAMID")
        settings.keychainProfile.set("AC_PASSWORD")

        assertFailsWith("mutually exclusive") {
            settings.validate()
        }
    }

    @Test
    fun `empty strings are treated as not-set`() {
        val settings = newSettings()
        settings.appleID.set("")
        settings.password.set("")
        settings.teamID.set("")
        settings.keychainProfile.set("")
        settings.apiKey.set("")
        settings.apiKeyId.set("")
        settings.apiIssuer.set("")

        assertFailsWith("no authentication mode configured") {
            settings.validate()
        }
    }

    @Test
    fun `complete api-key mode validates as ApiKey auth`() {
        val settings = newSettings()
        settings.apiKey.set("/path/to/AuthKey_ABC123.p8")
        settings.apiKeyId.set("ABC123")
        settings.apiIssuer.set("12345678-90ab-cdef-1234-567890abcdef")

        val validated = settings.validate()
        assertEquals("/path/to/AuthKey_ABC123.p8", validated.config.apiKeyFile)
        assertEquals("ABC123", validated.config.apiKeyId)
        assertEquals("12345678-90ab-cdef-1234-567890abcdef", validated.config.apiIssuer)
    }

    @Test
    fun `api-key missing apiKey fails`() {
        val settings = newSettings()
        settings.apiKeyId.set("ABC123")
        settings.apiIssuer.set("issuer-uuid")

        assertFailsWith("apiKey is null or empty") {
            settings.validate()
        }
    }

    @Test
    fun `api-key missing apiKeyId fails`() {
        val settings = newSettings()
        settings.apiKey.set("/path/to/AuthKey.p8")
        settings.apiIssuer.set("issuer-uuid")

        assertFailsWith("apiKeyId is null or empty") {
            settings.validate()
        }
    }

    @Test
    fun `api-key missing apiIssuer fails`() {
        val settings = newSettings()
        settings.apiKey.set("/path/to/AuthKey.p8")
        settings.apiKeyId.set("ABC123")

        assertFailsWith("apiIssuer is null or empty") {
            settings.validate()
        }
    }

    @Test
    fun `api-key combined with apple-id fails with mutual-exclusivity error`() {
        val settings = newSettings()
        settings.appleID.set("dev@example.com")
        settings.password.set("pwd")
        settings.teamID.set("TEAMID")
        settings.apiKey.set("/path/to/AuthKey.p8")
        settings.apiKeyId.set("ABC123")
        settings.apiIssuer.set("issuer-uuid")

        assertFailsWith("mutually exclusive") {
            settings.validate()
        }
    }

    @Test
    fun `api-key combined with keychainProfile fails with mutual-exclusivity error`() {
        val settings = newSettings()
        settings.keychainProfile.set("AC_PASSWORD")
        settings.apiKey.set("/path/to/AuthKey.p8")
        settings.apiKeyId.set("ABC123")
        settings.apiIssuer.set("issuer-uuid")

        assertFailsWith("mutually exclusive") {
            settings.validate()
        }
    }
}
