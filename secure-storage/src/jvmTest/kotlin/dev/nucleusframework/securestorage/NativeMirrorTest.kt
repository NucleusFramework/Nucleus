package dev.nucleusframework.securestorage

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

/** The bridge passes enums by ordinal: the Rust mirrors must list them in the same order. */
class NativeMirrorTest {
    private val native = File("src/main/native/src")

    @Test
    fun errorCodesFollowSecureStorageError() {
        assertEquals(SecureStorageError.entries.map { it.name }, variants(File(native, "error.rs"), "Error"))
    }

    @Test
    fun accessPoliciesFollowSecretAccessibility() {
        val policies =
            File(native, "store.rs")
                .readText()
                .substringAfter("const ACCESS_POLICIES")
                .substringAfter("[")
                .substringAfter("[")
                .substringBefore("];")
                .split(',')
                .map { it.trim().trim('"') }
                .filter { it.isNotEmpty() }
        val expected =
            SecretAccessibility.entries.map { accessibility ->
                accessibility.name.replace(Regex("([a-z])([A-Z])"), "$1-$2").lowercase()
            }
        assertEquals(expected, policies)
    }

    @Test
    fun flagsPackDataProtectionAndAccessibility() {
        // The default, WhenUnlockedThisDeviceOnly: ordinal 3, sent as 4.
        assertEquals(4 shl 8, NativeSecureStorageBridge.flags(SecretStoreOptions()))
        assertEquals(
            1 or (1 shl 8),
            NativeSecureStorageBridge.flags(
                SecretStoreOptions(SecretAccessibility.AfterFirstUnlock, macOsDataProtectionKeychain = true),
            ),
        )
    }

    /** The variant names of `enum <name> { … }` in [file], in declaration order. */
    private fun variants(
        file: File,
        name: String,
    ): List<String> =
        file
            .readText()
            .substringAfter("enum $name {")
            .substringBefore("\n}")
            .lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("//") }
            .map { it.substringBefore(",").trim() }
}
