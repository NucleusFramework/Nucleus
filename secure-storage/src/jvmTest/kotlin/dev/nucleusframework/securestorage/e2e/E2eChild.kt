package dev.nucleusframework.securestorage.e2e

import dev.nucleusframework.securestorage.FlatpakSecretBackend
import dev.nucleusframework.securestorage.NativeSecureStorageBridge
import dev.nucleusframework.securestorage.SafeStorage
import dev.nucleusframework.securestorage.SecretStore
import dev.nucleusframework.securestorage.SecretStoreOptions
import dev.nucleusframework.securestorage.SecureStorage
import dev.nucleusframework.securestorage.SecureStorageException
import dev.nucleusframework.securestorage.torture.SecureStorageTorture
import kotlinx.coroutines.runBlocking
import java.io.File
import java.io.FileOutputStream
import java.io.PrintStream
import java.util.Base64
import kotlin.system.exitProcess

/**
 * A process the E2E and torture tests start with their own classpath, to exercise what one JVM
 * cannot: several processes racing, another D-Bus session, a Flatpak sandbox, a `kill -9`.
 * Prints one result line `OK <payload>` or `ERR <SecureStorageError> <message>` and exits;
 * the torture commands print progress lines before it.
 *
 * Commands (names and values in base64 where marked `b64:`):
 * - `availability`
 * - `set <service> <account> <value>` / `get <service> <account>` / `delete <service> <account>`
 * - `get-twice <service> <account>`: two reads in a row, outcomes comma-separated
 * - `clear <service>`
 * - `encrypt <service> <keyName> <goAtEpochMillis> <plaintext>`: waits until the instant, then
 *   prints the base64 ciphertext (several children started together race on the key creation)
 * - `decrypt <service> <keyName> <base64>`
 * - `fuzz <seed> <steps> <b64:service>…`: [SecureStorageTorture.fuzz]; prints `FAIL <what>` per
 *   broken contract and `MODEL <b64 service> <b64 account> <b64 value>` per secret it ends with
 * - `storm <seed> <workers> <operations> <service>`: [SecureStorageTorture.storm]
 * - `writer <service> <account>`: sets `v1`, `v2`, … forever, printing `ATTEMPT n` before each
 *   write and `DONE n` after (the test kills it with SIGKILL)
 * - `loop-get <service> <account> <millis>`: reads for that long, prints the outcome counts
 * - `leaks <operations> <service>`: open descriptors and live threads before and after
 * - `flatpak-writer <root> <account>`: as `writer`, on a Flatpak file store with a fixed secret
 * - `flatpak-get <root> <account>`
 * - `identity`: the package family name of this process (Windows)
 *
 * System properties: `nucleus.e2e.packageStore=true` opts every call in to the Windows package
 * store; `nucleus.e2e.out=<file>` sends the output there (a process started through a package's
 * execution alias has no pipe back to the test).
 */
object E2eChild {
    @JvmStatic
    fun main(args: Array<String>) {
        System
            .getProperty(
                "nucleus.e2e.out",
            )?.let { System.setOut(PrintStream(FileOutputStream(it), true, Charsets.UTF_8)) }
        val line =
            try {
                runBlocking { "OK " + run(args.toList()) }
            } catch (e: SecureStorageException) {
                "ERR ${e.error} ${e.message?.replace('\n', ' ')}"
            }
        println(line)
        System.out.flush()
        exitProcess(0)
    }

    private val base64 = Base64.getEncoder()

    private val options =
        SecretStoreOptions(
            windowsPackageStore =
                System.getProperty("nucleus.e2e.packageStore") == "true",
        )

    private fun b64(text: String) = base64.encodeToString(text.toByteArray())

    private fun unb64(text: String) = String(Base64.getDecoder().decode(text))

    private suspend fun run(args: List<String>): String =
        when (args[0]) {
            "availability" -> SecureStorage.availability(options).let { "${it.backend} ${it.error} ${it.message}" }
            "identity" -> NativeSecureStorageBridge.packageFamilyName()
            "set" -> SecretStore(args[1], options).setString(args[2], args[3]).let { "stored" }
            "get" -> SecretStore(args[1], options).getString(args[2]) ?: "<null>"
            "delete" -> SecretStore(args[1], options).delete(args[2]).toString()
            "clear" -> SecretStore(args[1], options).clear().let { "cleared" }
            // Two reads in a row: their outcomes ("value" or the error kind), comma-separated.
            "get-twice" ->
                List(2) {
                    try {
                        SecretStore(args[1], options).getString(args[2]) ?: "<null>"
                    } catch (e: SecureStorageException) {
                        e.error.name
                    }
                }.joinToString(",")
            "encrypt" -> {
                val safe = SafeStorage(args[1], keyName = args[2], options = options)
                val goAt = args[3].toLong()
                while (System.currentTimeMillis() < goAt) Thread.onSpinWait()
                base64.encodeToString(safe.encryptString(args[4]))
            }
            "decrypt" ->
                SafeStorage(
                    args[1],
                    keyName = args[2],
                    options = options,
                ).decryptString(Base64.getDecoder().decode(args[3]))
            "fuzz" -> fuzz(args[1].toLong(), args[2].toInt(), args.drop(3).map(::unb64))
            "storm" -> {
                val failures =
                    SecureStorageTorture.storm(
                        args[1].toLong(),
                        args[2].toInt(),
                        args[3].toInt(),
                        args[4],
                        options = options,
                    )
                failures.forEach { println("FAIL $it") }
                "failures=${failures.size}"
            }
            "writer" -> writer { n -> SecretStore(args[1], options).setString(args[2], "v$n") }
            "flatpak-writer" -> writer { n -> flatpakStore(args[1]).setNow("svc", args[2], "v$n".toByteArray()) }
            "flatpak-get" -> flatpakStore(args[1]).getNow("svc", args[2])?.let(::String) ?: "<null>"
            "loop-get" -> loopGet(args[1], args[2], args[3].toLong())
            "leaks" -> leaks(args[1].toInt(), args[2])
            else -> error("unknown command ${args[0]}")
        }

    private suspend fun fuzz(
        seed: Long,
        steps: Int,
        services: List<String>,
    ): String {
        val outcome = SecureStorageTorture.fuzz(seed, steps, services, baseOptions = options)
        outcome.failures.forEach { println("FAIL $it") }
        outcome.model.forEach { (service, secrets) ->
            secrets.forEach { (account, value) ->
                println("MODEL ${b64(service)} ${b64(account)} ${base64.encodeToString(value)}")
            }
        }
        return "failures=${outcome.failures.size} operations=${outcome.operations}"
    }

    private suspend fun writer(write: suspend (Long) -> Unit): String {
        println("PID ${ProcessHandle.current().pid()}")
        var n = 0L
        while (true) {
            n++
            println("ATTEMPT $n")
            System.out.flush()
            write(n)
            println("DONE $n")
            System.out.flush()
        }
    }

    private suspend fun loopGet(
        service: String,
        account: String,
        millis: Long,
    ): String {
        val counts = sortedMapOf<String, Int>()
        val end = System.currentTimeMillis() + millis
        while (System.currentTimeMillis() < end) {
            val outcome =
                try {
                    SecretStore(service, options).getString(account)?.let { "value" } ?: "null"
                } catch (e: SecureStorageException) {
                    if (e.error !=
                        dev.nucleusframework.securestorage.SecureStorageError.Unavailable
                    ) {
                        println("ERROR ${e.error} ${e.message}")
                    }
                    e.error.name
                }
            counts.merge(outcome, 1, Int::plus)
            println("READ $outcome")
            System.out.flush()
            Thread.sleep(50)
        }
        return counts.entries.joinToString(" ") { "${it.key}=${it.value}" }
    }

    private suspend fun leaks(
        operations: Int,
        service: String,
    ): String {
        val store = SecretStore(service, options)
        val safe = SafeStorage(service, "leak-key", options = options)
        // Warm up (library load, first connection, key creation) before measuring.
        store.setString("warm", "x")
        safe.decrypt(safe.encrypt(byteArrayOf(1)))
        val fdsBefore = openDescriptors()
        val threadsBefore = Thread.activeCount()
        repeat(operations) { i ->
            val account = "leak-${i % 7}"
            when (i % 5) {
                0 -> store.setString(account, "value-$i")
                1 -> store.getString(account)
                2 -> store.delete(account)
                3 -> safe.decrypt(safe.encrypt(ByteArray(i % 300)))
                else -> SecureStorage.availability()
            }
        }
        store.clear()
        return "fds=$fdsBefore->${openDescriptors()} threads=$threadsBefore->${Thread.activeCount()}"
    }

    private fun openDescriptors(): Int = (File("/proc/self/fd").list() ?: File("/dev/fd").list())?.size ?: -1

    /** A Flatpak file store in [root] with a fixed portal secret. */
    private fun flatpakStore(root: String) =
        FlatpakSecretBackend(File(root).toPath()) { NativeSecureStorageBridge.PortalAnswer(ByteArray(64) { 7 }, null) }
}
