@file:OptIn(ExperimentalForeignApi::class)

package dev.nucleusframework.securestorage

import dev.nucleusframework.securestorage.torture.SecureStorageTorture
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toKString
import kotlinx.cinterop.value
import kotlinx.coroutines.runBlocking
import platform.CoreFoundation.CFDictionaryAddValue
import platform.CoreFoundation.CFDictionaryCreateMutable
import platform.CoreFoundation.CFRelease
import platform.CoreFoundation.CFTypeRefVar
import platform.CoreFoundation.kCFBooleanTrue
import platform.CoreFoundation.kCFTypeDictionaryKeyCallBacks
import platform.CoreFoundation.kCFTypeDictionaryValueCallBacks
import platform.Foundation.CFBridgingRelease
import platform.Foundation.CFBridgingRetain
import platform.Security.SecItemCopyMatching
import platform.Security.kSecAttrService
import platform.Security.kSecClass
import platform.Security.kSecClassGenericPassword
import platform.Security.kSecMatchLimit
import platform.Security.kSecMatchLimitAll
import platform.Security.kSecReturnAttributes
import platform.posix.getenv
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * E2E and torture of the iOS Keychain backend. The oracle is a raw `SecItemCopyMatching` listing
 * (`kSecMatchLimitAll`, attributes) that shares no code with the backend.
 *
 * Opt-in with `NUCLEUS_SECURE_STORAGE_E2E=1`, and only meaningful from
 * `scripts/secure-storage-ios-e2e.sh`: a bare test binary has no keychain access group, so every
 * call fails (`-25291` outside an app, `-34018` in an app without the entitlement). Seeds are
 * printed (`[torture] … seed=`); replay with `NUCLEUS_SECURE_STORAGE_SEED`, scale the fuzz with
 * `NUCLEUS_SECURE_STORAGE_ITERATIONS`.
 */
class IosKeychainE2eTortureTest {
    private val enabled = getenv("NUCLEUS_SECURE_STORAGE_E2E")?.toKString() == "1"
    private val prefix = "dev.nucleusframework.securestorage.iostorture.${Random.nextInt(1_000_000)}"
    private val seed = getenv("NUCLEUS_SECURE_STORAGE_SEED")?.toKString()?.toLongOrNull() ?: Random.nextLong()
    private val fuzzSteps = getenv("NUCLEUS_SECURE_STORAGE_ITERATIONS")?.toKString()?.toIntOrNull() ?: FUZZ_STEPS

    private fun e2e(block: suspend () -> Unit) =
        runBlocking {
            if (enabled) block()
        }

    @Test
    fun availability() =
        e2e {
            val availability = SecureStorage.availability()
            println("[ios] availability=$availability")
            assertTrue(availability.isAvailable, "$availability")
            assertEquals(SecureStorageBackend.DataProtectionKeychain, availability.backend)
        }

    @Test
    fun secretRoundTripAllAccessibilities() =
        e2e {
            for (accessibility in SecretAccessibility.entries) {
                val service = "$prefix.rt"
                val store = SecretStore(service, SecretStoreOptions(accessibility))
                assertNull(store.get("token"))
                store.setString("token", "première valeur")
                assertEquals("première valeur", store.getString("token"))
                assertEquals(
                    expectedAccessible(accessibility),
                    listItems(service).single().accessible,
                    "$accessibility",
                )
                store.set("token", byteArrayOf(0, 1, 2, -1))
                assertContentEquals(byteArrayOf(0, 1, 2, -1), store.get("token"))
                store.set("empty", ByteArray(0))
                assertContentEquals(ByteArray(0), store.get("empty"))
                assertTrue(store.contains("empty"))
                assertTrue(store.contains("token"))
                assertTrue(store.delete("token"))
                assertFalse(store.delete("token"))
                assertNull(store.get("token"))
                store.clear()
                assertEquals(emptyList(), listItems(service))
            }
        }

    /** An item rewritten with another accessibility must take the new level, not keep the old one. */
    @Test
    fun accessibilityChangesOnUpdate() =
        e2e {
            val service = "$prefix.acc"
            SecretStore(service, SecretStoreOptions(SecretAccessibility.AfterFirstUnlock)).setString("a", "1")
            SecretStore(service, SecretStoreOptions(SecretAccessibility.WhenUnlockedThisDeviceOnly)).setString("a", "2")
            val items = listItems(service)
            assertEquals(1, items.size, "$items")
            assertEquals("aku", items.single().accessible, "after update: $items")
            assertEquals("2", SecretStore(service).getString("a"))
            SecretStore(service).clear()
        }

    @Test
    fun safeStorageRoundTripAndShredding() =
        e2e {
            val safe = SafeStorage("$prefix.safe")
            try {
                assertTrue(safe.isEncryptionAvailable())
                val large = ByteArray(1_000_000) { it.toByte() }
                assertContentEquals(large, safe.decrypt(safe.encrypt(large)))
                val sealed = safe.encryptString("héllo")
                assertEquals("héllo", safe.decryptString(sealed))
                val bound = safe.encryptString("user 1", "profile:1".encodeToByteArray())
                assertEquals("user 1", safe.decryptString(bound, "profile:1".encodeToByteArray()))
                assertEquals(
                    SecureStorageError.Corrupted,
                    assertFailsWith<SecureStorageException> {
                        safe.decrypt(
                            bound,
                            "profile:2".encodeToByteArray(),
                        )
                    }.error,
                )
                assertTrue(safe.deleteKey())
                assertEquals(
                    SecureStorageError.KeyChanged,
                    assertFailsWith<SecureStorageException> { safe.decrypt(sealed) }.error,
                )
                safe.encrypt(ByteArray(1))
                assertEquals(
                    SecureStorageError.KeyChanged,
                    assertFailsWith<SecureStorageException> { safe.decrypt(sealed) }.error,
                )
            } finally {
                safe.deleteKey()
            }
        }

    @Test
    fun seededFuzzAgreesWithRawKeychain() =
        e2e {
            for (round in 0 until 3) {
                val s = seed + round
                println("[torture] ios fuzz seed=$s")
                val services = listOf("$prefix.fuzz.a", "$prefix fuzz/b@é", "🔑.$prefix.c")
                val outcome =
                    SecureStorageTorture.fuzz(
                        s,
                        fuzzSteps,
                        services,
                        allowLarge = true,
                        accessibilities = SecretAccessibility.entries,
                    )
                assertEquals(emptyList(), outcome.failures.map { it.toString() }, "seed $s")
                for (service in services) {
                    val expected = outcome.model.getValue(service)
                    val actual = listItems(service).filterNot { it.account.startsWith("torture-key-") }
                    assertEquals(expected.keys, actual.map { it.account }.toSet(), "seed $s: accounts of $service")
                    assertEquals(actual.size, actual.map { it.account }.toSet().size, "seed $s: duplicates in $service")
                    for ((account, value) in expected) {
                        assertContentEquals(value, SecretStore(service).get(account), "seed $s: $service/$account")
                    }
                    SecretStore(service).clear()
                    assertEquals(emptyList(), listItems(service), "seed $s: clear left items in $service")
                }
            }
        }

    @Test
    fun storm() =
        e2e {
            println("[torture] ios storm seed=$seed")
            val failures = SecureStorageTorture.storm(seed, workers = 16, operations = 120, service = "$prefix.storm")
            assertEquals(emptyList(), failures, "seed $seed")
            assertEquals(emptyList(), listItems("$prefix.storm"))
        }

    private data class Item(
        val account: String,
        val accessible: String,
    )

    private fun expectedAccessible(accessibility: SecretAccessibility) =
        when (accessibility) {
            SecretAccessibility.AfterFirstUnlock -> "ck"
            SecretAccessibility.AfterFirstUnlockThisDeviceOnly -> "cku"
            SecretAccessibility.WhenUnlocked -> "ak"
            SecretAccessibility.WhenUnlockedThisDeviceOnly -> "aku"
        }

    /** Raw listing of every generic password of [service]. */
    private fun listItems(service: String): List<Item> {
        val serviceRef = CFBridgingRetain(service)
        val query =
            CFDictionaryCreateMutable(
                null,
                4.convert(),
                kCFTypeDictionaryKeyCallBacks.ptr,
                kCFTypeDictionaryValueCallBacks.ptr,
            )
        CFDictionaryAddValue(query, kSecClass, kSecClassGenericPassword)
        CFDictionaryAddValue(query, kSecAttrService, serviceRef)
        CFDictionaryAddValue(query, kSecMatchLimit, kSecMatchLimitAll)
        CFDictionaryAddValue(query, kSecReturnAttributes, kCFBooleanTrue)
        try {
            return memScoped {
                val result = alloc<CFTypeRefVar>()
                val status = SecItemCopyMatching(query, result.ptr)
                if (status == -25300) return@memScoped emptyList()
                check(status == 0) { "SecItemCopyMatching $status" }
                (CFBridgingRelease(result.value) as List<*>).map {
                    val map = it as Map<*, *>
                    Item(map["acct"] as String, map["pdmn"] as String)
                }
            }
        } finally {
            CFRelease(query)
            CFRelease(serviceRef)
        }
    }

    private companion object {
        const val FUZZ_STEPS = 400
    }
}
