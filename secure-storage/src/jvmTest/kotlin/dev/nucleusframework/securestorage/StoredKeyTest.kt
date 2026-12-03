package dev.nucleusframework.securestorage

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** [StoredKey] backs SafeStorage on desktop and iOS. */
class StoredKeyTest {
    @Test
    fun storedKeyIsCreatedOnceAndDeleted() =
        runTest {
            val key = StoredKey(InMemoryKeyStore(), "k", 32)
            assertNull(key.get(create = false))
            val created = assertNotNull(key.get(create = true))
            assertEquals(32, created.size)
            assertContentEquals(created, key.get(create = true))
            assertTrue(key.delete())
            assertNull(key.get(create = false))
        }

    /** KWallet 5 mangles bytes above 0x7F: the key is stored as base64 text. */
    @Test
    fun theKeyIsStoredAsAsciiBase64() =
        runTest {
            val store = InMemoryKeyStore()
            val key = assertNotNull(StoredKey(store, "k", 32).get(create = true))
            val stored = assertNotNull(store.values["k"])
            assertTrue(stored.all { it in 0x20..0x7e }, stored.decodeToString())
            assertContentEquals(
                key,
                kotlin.io.encoding.Base64
                    .decode(stored),
            )
        }

    @Test
    fun storedKeyOfTheWrongSizeIsCorrupted() =
        runTest {
            val store = InMemoryKeyStore()
            store.values["k"] = ByteArray(5)
            val error = assertFailsWith<SecureStorageException> { StoredKey(store, "k", 32).get(create = true) }
            assertEquals(SecureStorageError.Corrupted, error.error)
        }

    /**
     * Several instances (several SafeStorage objects, or the processes the E2E covers) that all
     * find no key: they must all end up with the same one, not each with its own.
     */
    @Test
    fun concurrentCreatorsShareOneKey() =
        runBlocking {
            val store = InMemoryKeyStore(slowWrites = true)
            val keys =
                List(8) { StoredKey(store, "shared", 32) }
                    .map { key -> async(Dispatchers.Default) { key.get(create = true)!! } }
                    .awaitAll()
            keys.forEach { assertContentEquals(keys.first(), it) }
            assertEquals(1, store.writes)
        }
}

/** A map standing in for the platform store behind [StoredKey]. */
private class InMemoryKeyStore(
    private val slowWrites: Boolean = false,
) : StoredKeyStore {
    val values = java.util.concurrent.ConcurrentHashMap<String, ByteArray>()

    @Volatile
    var writes = 0

    override val service: String = "test-${System.nanoTime()}"

    override suspend fun get(account: String): ByteArray? = values[account]?.copyOf()

    override suspend fun set(
        account: String,
        secret: ByteArray,
    ) {
        // Widens the window between "no key" and "key written", where the race used to strike.
        if (slowWrites) delay(50)
        writes++
        values[account] = secret.copyOf()
    }

    override suspend fun delete(account: String): Boolean = values.remove(account) != null
}
