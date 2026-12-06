package dev.nucleusframework.securestorage.torture

import dev.nucleusframework.securestorage.SafeStorage
import dev.nucleusframework.securestorage.SecretAccessibility
import dev.nucleusframework.securestorage.SecretStore
import dev.nucleusframework.securestorage.SecretStoreOptions
import dev.nucleusframework.securestorage.SecureStorageError
import dev.nucleusframework.securestorage.SecureStorageException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.random.Random

/**
 * The secure-storage torture engine, shared by the JVM suites (`jvmTest`), the iOS suite
 * (`iosTest`) and the Android driver (`examples/secure-storage-android-demo`): seeded,
 * model-checked sequences of every public operation, with hostile names and values. Everything it
 * reports is a broken contract; the seed reproduces it.
 *
 * The model is the oracle inside one run; the suites add an outside one (another process,
 * libsecret reading the Secret Service, `security dump-keychain`, a raw `SecItemCopyMatching`)
 * on the state the model ends with.
 */
object SecureStorageTorture {
    /** Account and service names a store must keep apart and give back exactly. */
    val hostileNames: List<String> =
        listOf(
            "plain",
            "a",
            "with space",
            "  leading and trailing  ",
            "tab\there",
            "new\nline",
            "user@example.com",
            "a.b",
            "a.b.c",
            "a/b/../c",
            "../../etc/passwd",
            "C:\\Windows\\win.ini",
            "%s%n%x",
            "\${jndi:ldap://x}",
            "'; DROP TABLE secrets; --",
            "\"quoted\"",
            "é-ü-ß-ñ",
            "日本語のアカウント",
            "مرحبا بالعالم",
            "שלום עולם",
            "\u202Eevil\u202C",
            "zero\u200Bwidth",
            "🔑🗝️🔐",
            "👩‍👩‍👧‍👦",
            "x".repeat(255),
            "y".repeat(2_000),
            "*",
            "?",
            "[a-z]+",
            // Unpaired surrogates: not valid Unicode, they have no UTF-8 form of their own.
            "lone\uD800",
            "lone\uDFFF",
            "\uDBFF",
        )

    /** A random name: a hostile one, or a random mix of ASCII, BMP and astral characters. */
    fun name(random: Random): String =
        if (random.nextInt(3) > 0) {
            hostileNames[random.nextInt(hostileNames.size)]
        } else {
            buildString {
                repeat(1 + random.nextInt(40)) {
                    when (random.nextInt(4)) {
                        0 -> append('a' + random.nextInt(26))
                        1 -> append(Char(0x20 + random.nextInt(0x5F)))
                        2 -> append(Char(0x00A1 + random.nextInt(0xD7FF - 0x00A1))) // BMP, no surrogates
                        else -> appendCodePoint(0x1F300 + random.nextInt(0x200)) // emoji (a surrogate pair)
                    }
                }
            }
        }

    /** Sizes around every boundary a store or a cipher might have. */
    private val sizes = intArrayOf(0, 1, 2, 15, 16, 17, 31, 32, 33, 255, 256, 1_000, 2_559, 2_560, 4_096, 65_536)

    /** Random bytes of a boundary size; rarely 1 MB (only when [large] is allowed). */
    fun value(
        random: Random,
        large: Boolean,
    ): ByteArray {
        val size = if (large && random.nextInt(60) == 0) 1_000_000 else sizes[random.nextInt(sizes.size)]
        return ByteArray(size).also(random::nextBytes)
    }

    /** One broken contract. */
    class Failure(
        val step: Int,
        val what: String,
    ) {
        override fun toString(): String = "step $step: $what"
    }

    /** What a run ended with: its failures, and the secrets the model says each service holds. */
    class Outcome(
        val failures: List<Failure>,
        val model: Map<String, Map<String, ByteArray>>,
        val operations: Int,
    )

    /**
     * Seeded random operations on [services] (set, setString, get, getString, contains, delete,
     * clear, SafeStorage round trips with and without associated data, tampering, deleteKey),
     * each result checked against the model. [allowLarge] lets values reach 1 MB (stores without
     * a size limit). [accessibilities] are the levels the run picks from; [baseOptions] selects
     * the store (the macOS Data Protection keychain, the Windows package store).
     */
    suspend fun fuzz(
        seed: Long,
        steps: Int,
        services: List<String>,
        allowLarge: Boolean = true,
        accessibilities: List<SecretAccessibility> = listOf(SecretStoreOptions().accessibility),
        baseOptions: SecretStoreOptions = SecretStoreOptions(),
    ): Outcome {
        val random = Random(seed)
        val failures = mutableListOf<Failure>()
        val model = services.associateWith { mutableMapOf<String, ByteArray>() }
        // The ciphertexts sealed so far, with the key generation they were sealed under.
        val sealedLog = mutableListOf<Sealed>()
        val keyGeneration = mutableMapOf<Pair<String, String>, Int>()

        fun check(
            step: Int,
            ok: Boolean,
            what: () -> String,
        ) {
            if (!ok) failures += Failure(step, what())
        }

        for (step in 0 until steps) {
            val service = services[random.nextInt(services.size)]
            val options =
                SecretStoreOptions(
                    accessibilities[random.nextInt(accessibilities.size)],
                    macOsDataProtectionKeychain = baseOptions.macOsDataProtectionKeychain,
                    windowsPackageStore = baseOptions.windowsPackageStore,
                )
            val store = SecretStore(service, options)
            val secrets = model.getValue(service)
            // Half the time an account the model knows, so reads and deletes hit real items.
            val account =
                if (secrets.isNotEmpty() && random.nextBoolean()) {
                    secrets.keys.elementAt(random.nextInt(secrets.size))
                } else {
                    name(random)
                }
            // Names with an unpaired surrogate have no UTF-8 form: the API must refuse them, or two
            // of them would address the same secret.
            val invalidName = !isValidUnicode(account)
            val operation = random.nextInt(100)
            val usesAccount = operation < 78
            try {
                when (operation) {
                    in 0..24 -> {
                        val value = value(random, allowLarge)
                        store.set(account, value)
                        secrets[account] = value.copyOf()
                    }
                    in 25..34 -> {
                        val text = name(random) + name(random)
                        store.setString(account, text)
                        secrets[account] = text.encodeToByteArray()
                    }
                    in 35..54 -> {
                        val read = store.get(account)
                        val expected = secrets[account]
                        check(step, (read == null && expected == null) || read.contentEquals(expected)) {
                            "get(${show(
                                service,
                            )}, ${show(account)}) = ${describe(read)}, expected ${describe(expected)}"
                        }
                    }
                    in 55..59 -> {
                        val expected = secrets[account]?.decodeToString()
                        val read = store.getString(account)
                        check(
                            step,
                            read == expected,
                        ) { "getString(${show(account)}) = ${read?.length} chars, expected ${expected?.length}" }
                    }
                    in 60..64 -> {
                        val contains = store.contains(account)
                        check(step, contains == (account in secrets)) { "contains(${show(account)}) = $contains" }
                    }
                    in 65..77 -> {
                        val deleted = store.delete(account)
                        val expected = secrets.remove(account) != null
                        check(step, deleted == expected) { "delete(${show(account)}) = $deleted, expected $expected" }
                    }
                    in 78..80 -> {
                        store.clear()
                        secrets.clear()
                        keyGeneration.keys.filter { it.first == service }.forEach {
                            keyGeneration[it] =
                                keyGeneration.getValue(it) + 1
                        }
                    }
                    in 81..90 -> {
                        // SafeStorage: seal now, keep it to open later (possibly after a clear).
                        val keyName = "torture-key-${random.nextInt(3)}"
                        val safe = SafeStorage(service, keyName, options)
                        val plaintext = value(random, allowLarge)
                        val associatedData = if (random.nextBoolean()) name(random).encodeToByteArray() else null
                        val sealed = safe.encrypt(plaintext, associatedData)
                        val generation = keyGeneration.getOrPut(service to keyName) { 0 }
                        sealedLog += Sealed(service, keyName, options, plaintext, associatedData, sealed, generation)
                    }
                    in 91..95 -> {
                        if (sealedLog.isEmpty()) continue
                        val entry = sealedLog[random.nextInt(sealedLog.size)]
                        val safe = SafeStorage(entry.service, entry.keyName, entry.options)
                        val current = keyGeneration[entry.service to entry.keyName] ?: 0
                        val tamper = random.nextInt(4)
                        val (input, associatedData) =
                            when (tamper) {
                                0 -> entry.sealed to entry.associatedData
                                1 -> flip(entry.sealed, random) to entry.associatedData
                                2 -> entry.sealed.copyOf(random.nextInt(entry.sealed.size)) to entry.associatedData
                                else -> entry.sealed to (entry.associatedData?.plus(1) ?: byteArrayOf(1))
                            }
                        val result = runCatching { safe.decrypt(input, associatedData) }
                        val error = (result.exceptionOrNull() as? SecureStorageException)?.error
                        when {
                            tamper == 0 && entry.generation == current ->
                                check(step, result.getOrNull().contentEquals(entry.plaintext)) {
                                    "decrypt of an intact ciphertext: ${result.exceptionOrNull() ?: "wrong plaintext"}"
                                }
                            tamper == 0 ->
                                check(step, error == SecureStorageError.KeyChanged) {
                                    "decrypt after the key was cleared: $error, expected KeyChanged"
                                }
                            else ->
                                // Never a plaintext from altered input; the kind may be either.
                                check(
                                    step,
                                    error == SecureStorageError.Corrupted || error == SecureStorageError.KeyChanged,
                                ) {
                                    "decrypt of altered input (tamper $tamper): ${result.exceptionOrNull() ?: "decrypted!"}"
                                }
                        }
                    }
                    else -> {
                        val keyName = "torture-key-${random.nextInt(3)}"
                        SafeStorage(service, keyName, options).deleteKey()
                        keyGeneration[service to keyName] = (keyGeneration[service to keyName] ?: 0) + 1
                    }
                }
                if (usesAccount && invalidName) failures += Failure(step, "accepted the invalid name ${show(account)}")
            } catch (e: SecureStorageException) {
                failures +=
                    Failure(
                        step,
                        "unexpected ${e.error}: ${e.message} (service ${show(service)}, account ${show(account)})",
                    )
            } catch (e: IllegalArgumentException) {
                if (!(usesAccount && invalidName)) {
                    failures +=
                        Failure(
                            step,
                            "rejected a name: ${e.message} (service ${show(service)}, account ${show(account)})",
                        )
                }
            }
        }
        // SafeStorage keys are accounts of the service on desktop and iOS: not part of the model.
        return Outcome(failures, model.mapValues { it.value.toMap() }, steps)
    }

    /**
     * [workers] coroutines on [Dispatchers.Default], each with its own accounts (checked against
     * its own model) plus [sharedAccounts] every worker writes: those must end holding one of the
     * values written to them, whole. Also one SafeStorage key all workers encrypt and decrypt with.
     */
    suspend fun storm(
        seed: Long,
        workers: Int,
        operations: Int,
        service: String,
        sharedAccounts: Int = 3,
        options: SecretStoreOptions = SecretStoreOptions(),
    ): List<String> =
        coroutineScope {
            val store = SecretStore(service, options)
            val safe = SafeStorage(service, "storm-key", options)
            // Common Kotlin only (the iOS suite runs this engine too): a mutex, not a concurrent set.
            val written = List(sharedAccounts) { mutableSetOf<String>() }
            val writtenLock = Mutex()
            val failures =
                (0 until workers)
                    .map { worker ->
                        async(Dispatchers.Default) {
                            val random = Random(seed + worker)
                            val own = mutableMapOf<String, ByteArray>()
                            val errors = mutableListOf<String>()
                            repeat(operations) { i ->
                                try {
                                    when (random.nextInt(6)) {
                                        0, 1 -> {
                                            val account = "w$worker-${random.nextInt(5)}"
                                            val value = value(random, large = false)
                                            store.set(account, value)
                                            own[account] = value
                                        }
                                        2 -> {
                                            val account = "w$worker-${random.nextInt(5)}"
                                            val read = store.get(account)
                                            if (!(read == null && account !in own) &&
                                                !read.contentEquals(own[account])
                                            ) {
                                                errors += "worker $worker op $i: get($account) diverged"
                                            }
                                        }
                                        3 -> {
                                            val shared = random.nextInt(sharedAccounts)
                                            val value = "w$worker-$i-${random.nextLong()}"
                                            writtenLock.withLock { written[shared] += value }
                                            store.setString("shared-$shared", value)
                                        }
                                        4 -> {
                                            val plaintext = value(random, large = false)
                                            val sealed = safe.encrypt(plaintext)
                                            if (!safe.decrypt(sealed).contentEquals(plaintext)) {
                                                errors += "worker $worker op $i: SafeStorage round trip diverged"
                                            }
                                        }
                                        else -> {
                                            val account = "w$worker-${random.nextInt(5)}"
                                            val deleted = store.delete(account)
                                            if (deleted !=
                                                (own.remove(account) != null)
                                            ) {
                                                errors +=
                                                    "worker $worker op $i: delete($account) = $deleted"
                                            }
                                        }
                                    }
                                } catch (e: SecureStorageException) {
                                    errors += "worker $worker op $i: ${e.error} ${e.message}"
                                }
                            }
                            // Every worker's own accounts, read back at the end.
                            own.forEach { (account, value) ->
                                if (!store.get(account).contentEquals(value)) {
                                    errors +=
                                        "worker $worker: $account lost its last value"
                                }
                            }
                            errors
                        }
                    }.awaitAll()
                    .flatten()
                    .toMutableList()
            for (shared in 0 until sharedAccounts) {
                val value = store.getString("shared-$shared")
                if (written[shared].isNotEmpty() && value !in written[shared]) {
                    failures += "shared-$shared holds ${value?.take(40)}, which no worker wrote"
                }
            }
            store.clear()
            failures
        }

    private class Sealed(
        val service: String,
        val keyName: String,
        val options: SecretStoreOptions,
        val plaintext: ByteArray,
        val associatedData: ByteArray?,
        val sealed: ByteArray,
        val generation: Int,
    )

    private fun flip(
        bytes: ByteArray,
        random: Random,
    ): ByteArray {
        val copy = bytes.copyOf()
        val index = random.nextInt(copy.size)
        copy[index] = (copy[index].toInt() xor (1 shl random.nextInt(8))).toByte()
        return copy
    }

    /**
     * A name for a report: bounded, and printable ASCII only (everything else as `\uXXXX`), so a
     * report survives logcat and grep whatever the name holds (bidi controls, lone surrogates).
     */
    fun show(name: String): String =
        "\"" +
            name
                .take(40)
                .map {
                    if (it.code in
                        0x20..0x7E
                    ) {
                        it.toString()
                    } else {
                        "\\u" + it.code.toString(16).padStart(4, '0')
                    }
                }.joinToString("") +
            (if (name.length > 40) "…(${name.length})" else "") + "\""

    private fun describe(bytes: ByteArray?): String = bytes?.let { "${it.size} bytes" } ?: "null"

    /** Whether every surrogate of [text] is paired (the library's own check is internal). */
    fun isValidUnicode(text: String): Boolean {
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c.isHighSurrogate()) {
                if (i + 1 >= text.length || !text[i + 1].isLowSurrogate()) return false
                i++
            } else if (c.isLowSurrogate()) {
                return false
            }
            i++
        }
        return true
    }

    private fun StringBuilder.appendCodePoint(codePoint: Int): StringBuilder {
        val offset = codePoint - 0x10000
        append(Char(0xD800 + (offset shr 10)))
        append(Char(0xDC00 + (offset and 0x3FF)))
        return this
    }
}
