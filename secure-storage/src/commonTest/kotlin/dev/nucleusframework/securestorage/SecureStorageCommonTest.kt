package dev.nucleusframework.securestorage

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class SecureStorageCommonTest {
    @Test
    fun namesAreValidated() {
        assertFailsWith<IllegalArgumentException> { SecretStore("") }
        assertFailsWith<IllegalArgumentException> { SecretStore("a\u0000b") }
        assertFailsWith<IllegalArgumentException> { SafeStorage("app", keyName = "") }
    }

    @Test
    fun optionsAreValues() {
        assertEquals(SecretStoreOptions(), SecretStoreOptions())
        assertFalse(SecretStoreOptions() == SecretStoreOptions(macOsDataProtectionKeychain = true))
    }
}
