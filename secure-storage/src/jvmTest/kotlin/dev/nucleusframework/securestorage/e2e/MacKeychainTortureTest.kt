package dev.nucleusframework.securestorage.e2e

import dev.nucleusframework.securestorage.SecretStore
import dev.nucleusframework.securestorage.SecretStoreOptions
import dev.nucleusframework.securestorage.SecureStorage
import dev.nucleusframework.securestorage.SecureStorageError
import dev.nucleusframework.securestorage.SecureStorageException
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The torture scenarios of the Linux suite, on the macOS login keychain (legacy file keychain).
 * The independent oracle is `security dump-keychain` (attributes only: reading a secret with
 * `security` would prompt, since the items trust only the java binary that created them);
 * values are read back by a fresh process. Every service is under [PREFIX] and swept at the end.
 *
 * Opt-in with `NUCLEUS_SECURE_STORAGE_TORTURE=1` on macOS.
 */
class MacKeychainTortureTest {
    private val enabled =
        System.getProperty("os.name").startsWith("Mac") && System.getenv("NUCLEUS_SECURE_STORAGE_TORTURE") == "1"

    @BeforeTest
    fun requireOptIn() {
        assumeTrue("macOS with NUCLEUS_SECURE_STORAGE_TORTURE=1 only", enabled)
    }

    @AfterTest
    fun sweep() {
        // Runs even when the test was skipped: `security` exists on macOS only.
        if (!enabled) return
        // Every service this suite used, whatever the scenario left behind.
        val leftovers = dumpKeychain().map { it.first }.filter { it.contains(PREFIX) }.distinct()
        for (service in leftovers) ChildJvm.run(emptyMap(), "clear", service, timeoutSeconds = 60)
        val still = dumpKeychain().filter { it.first.contains(PREFIX) }
        assertTrue(still.isEmpty(), "items left in the login keychain: ${still.take(10)}")
    }

    private fun seed(scenario: String): Long {
        val seed = System.getProperty("nucleus.secureStorage.torture.seed")?.toLongOrNull() ?: Random.nextLong()
        println("[torture] secure-storage macOS $scenario seed=$seed")
        return seed
    }

    private fun iterations(default: Int): Int {
        val configured =
            System.getProperty("nucleus.secureStorage.torture.iterations")?.toIntOrNull()?.takeIf { it > 0 }
                ?: return default
        return maxOf(1, (default.toLong() * configured / FUZZ_STEPS).toInt())
    }

    private fun b64(text: String) = Base64.getEncoder().encodeToString(text.toByteArray())

    @Test
    fun seededFuzzAgreesWithSecurityTool() {
        val seed = seed("fuzz")
        val services = listOf("$PREFIX.fuzz.a", "$PREFIX fuzz/b@é", "🔑.$PREFIX.c")
        val child =
            RunningChild(
                ChildJvm.start(
                    emptyMap(),
                    "fuzz",
                    "$seed",
                    "${iterations(FUZZ_STEPS)}",
                    *services.map(::b64).toTypedArray(),
                ),
            )
        val result = child.result(timeoutSeconds = 900)
        assertTrue(result.startsWith("OK "), "seed $seed: $result")
        assertEquals(emptyList(), child.lines.filter { it.startsWith("FAIL ") }, "seed $seed: broken contracts")
        assertModelMatchesKeychain(child.lines, services, seed)
        services.forEach { ChildJvm.run(emptyMap(), "clear", it, timeoutSeconds = 60) }
    }

    @Test
    fun parallelProcessesFuzzWithoutInterference() {
        val seed = seed("parallel-fuzz")
        val runs =
            (0 until 4).map { index ->
                val services = listOf("$PREFIX.p$index.a", "$PREFIX.p$index.b")
                services to
                    RunningChild(
                        ChildJvm.start(
                            emptyMap(),
                            "fuzz",
                            "${seed + index}",
                            "${iterations(150)}",
                            *services.map(::b64).toTypedArray(),
                        ),
                    )
            }
        val results = runs.map { (_, child) -> child.result(timeoutSeconds = 900) }
        runs.forEachIndexed { index, (services, child) ->
            assertTrue(results[index].startsWith("OK "), "seed ${seed + index}: ${results[index]}")
            assertEquals(
                emptyList(),
                child.lines.filter { it.startsWith("FAIL ") },
                "process $index (seed ${seed + index})",
            )
            assertModelMatchesKeychain(child.lines, services, seed + index)
        }
    }

    @Test
    fun stormInOneProcess() {
        val seed = seed("storm")
        val child =
            RunningChild(ChildJvm.start(emptyMap(), "storm", "$seed", "16", "${iterations(60)}", "$PREFIX.storm"))
        val result = child.result(timeoutSeconds = 900)
        assertEquals("OK failures=0", result, "seed $seed: ${child.lines.filter { it.startsWith("FAIL ") }.take(20)}")
    }

    @Test
    fun killNineDuringWrites() {
        val seed = seed("kill-writes")
        val random = Random(seed)
        repeat(iterations(8)) { round ->
            val writer = RunningChild(ChildJvm.start(emptyMap(), "writer", "$PREFIX.kill", "counter"))
            waitFor("round $round: first write") { writer.lines.any { it.startsWith("DONE ") } }
            Thread.sleep(random.nextLong(20, 1_500))
            val lines = writer.kill()
            val done = lines.lastOrNull { it.startsWith("DONE ") }?.substringAfter(' ')?.toLong() ?: 0
            val attempted = lines.lastOrNull { it.startsWith("ATTEMPT ") }?.substringAfter(' ')?.toLong() ?: 0
            val next = ChildJvm.run(emptyMap(), "get", "$PREFIX.kill", "counter", timeoutSeconds = 30)
            assertTrue(
                next == "OK v$done" || next == "OK v$attempted",
                "round $round (seed $seed): reads $next after DONE $done / ATTEMPT $attempted",
            )
            val items = dumpKeychain().filter { it.first == "$PREFIX.kill" }
            assertEquals(1, items.size, "round $round: duplicate items after the kill: $items")
        }
    }

    @Test
    fun killNineDuringKeyCreation() {
        val seed = seed("kill-key-creation")
        val random = Random(seed)
        repeat(iterations(6)) { round ->
            val keyName = "kill-key-$round"
            val goAt = System.currentTimeMillis() + 3_000
            val racers =
                (0 until 3).map {
                    RunningChild(
                        ChildJvm.start(emptyMap(), "encrypt", "$PREFIX.killkey", keyName, "$goAt", "racer-$it"),
                    )
                }
            val victim = random.nextInt(racers.size)
            Thread.sleep(goAt - System.currentTimeMillis() + random.nextLong(0, 40))
            racers[victim].kill()
            racers.forEachIndexed { index, racer ->
                if (index == victim) return@forEachIndexed
                val result = racer.result(timeoutSeconds = 60)
                assertTrue(result.startsWith("OK "), "round $round racer $index: $result")
                val opened =
                    ChildJvm.run(
                        emptyMap(),
                        "decrypt",
                        "$PREFIX.killkey",
                        keyName,
                        result.removePrefix("OK "),
                        timeoutSeconds = 30,
                    )
                assertEquals("OK racer-$index", opened, "round $round (seed $seed): racer $index's ciphertext")
            }
            val started = System.currentTimeMillis()
            val after =
                ChildJvm.run(
                    emptyMap(),
                    "encrypt",
                    "$PREFIX.killkey",
                    keyName,
                    "0",
                    "after",
                    timeoutSeconds = 30,
                )
            assertTrue(after.startsWith("OK "), "round $round: a process after the kill: $after")
            assertTrue(System.currentTimeMillis() - started < 20_000, "round $round: the lock was not released")
            val keys = dumpKeychain().filter { it.first == "$PREFIX.killkey" && it.second.contains(keyName) }
            assertEquals(1, keys.size, "round $round: one key item expected, got $keys")
        }
    }

    @Test
    fun noDescriptorOrThreadLeak() {
        val result = ChildJvm.run(emptyMap(), "leaks", "${iterations(3_000)}", "$PREFIX.leaks", timeoutSeconds = 900)
        println("leaks: $result")
        val match = Regex("fds=(-?\\d+)->(-?\\d+) threads=(\\d+)->(\\d+)").find(result) ?: fail(result)
        val (fdsBefore, fdsAfter, threadsBefore, threadsAfter) = match.destructured
        assertTrue(fdsBefore.toInt() > 0, "fd count unavailable: $result")
        assertTrue(fdsAfter.toInt() - fdsBefore.toInt() <= 4, "descriptors grew: $result")
        assertTrue(threadsAfter.toInt() - threadsBefore.toInt() <= 4, "threads grew: $result")
    }

    /** Unsigned java has no keychain-access-groups: the Data Protection keychain must refuse cleanly. */
    @Test
    fun dataProtectionKeychainWithoutEntitlementIsAccessDenied() =
        runBlocking {
            val options = SecretStoreOptions(macOsDataProtectionKeychain = true)
            val availability = SecureStorage.availability(options)
            println("data protection availability: $availability")
            assertEquals(SecureStorageError.AccessDenied, availability.error, "availability must report the refusal")
            assertEquals(
                dev.nucleusframework.securestorage.SecureStorageBackend.DataProtectionKeychain,
                availability.backend,
            )
            assertTrue(SecureStorage.availability().isAvailable, "the legacy keychain stays available")
            val error =
                runCatching { SecretStore("$PREFIX.dp", options).setString("a", "b") }
                    .exceptionOrNull() as? SecureStorageException
            println("data protection set: ${error?.error} ${error?.message}")
            assertEquals(SecureStorageError.AccessDenied, error?.error, "set on the Data Protection keychain")
            Unit
        }

    /** Model (written by the fuzzing process) vs. `security dump-keychain` and a fresh reader. */
    private fun assertModelMatchesKeychain(
        lines: List<String>,
        services: List<String>,
        seed: Long,
    ) {
        val decoder = Base64.getDecoder()
        val model =
            lines
                .filter { it.startsWith("MODEL ") }
                .map { it.split(' ') }
                .groupBy({ String(decoder.decode(it[1])) }, { String(decoder.decode(it[2])) to decoder.decode(it[3]) })
        val dump = dumpKeychain()
        for (service in services) {
            val expected = model[service].orEmpty().toMap()
            val actual =
                dump.filter { it.first == service }.map { it.second }.filterNot {
                    it.startsWith(
                        "torture-key-",
                    )
                }
            assertEquals(actual.size, actual.toSet().size, "seed $seed: duplicate accounts in \"$service\"")
            assertEquals(expected.keys, actual.toSet(), "seed $seed: accounts of \"$service\" seen by security")
        }
        // Values: a fresh process reads a sample of them back (UTF-8 values only through `get`).
        val sample =
            model
                .flatMap { (s, m) ->
                    m.map { Triple(s, it.first, it.second) }
                }.shuffled(Random(seed))
                .take(15)
        for ((service, account, value) in sample) {
            val text =
                runCatching {
                    Charsets.UTF_8
                        .newDecoder()
                        .decode(
                            java.nio.ByteBuffer.wrap(value),
                        ).toString()
                }.getOrNull()
                    ?: continue
            if (text.any { it == '\n' || it == '\r' }) continue
            val read = ChildJvm.run(emptyMap(), "get", service, account, timeoutSeconds = 30)
            assertEquals("OK $text", read, "seed $seed: $service/$account")
        }
    }

    /** (service, account) of every generic password of the default keychain, decoded. */
    private fun dumpKeychain(): List<Pair<String, String>> {
        val process = ProcessBuilder("/usr/bin/security", "dump-keychain").redirectErrorStream(true).start()
        val text = process.inputStream.bufferedReader().readText()
        process.waitFor(60, TimeUnit.SECONDS)
        val items = mutableListOf<Pair<String, String>>()
        for (block in text.split("keychain: ")) {
            if (!block.contains("class: \"genp\"")) continue
            val service = attribute(block, "svce") ?: continue
            val account = attribute(block, "acct") ?: continue
            items += service to account
        }
        return items
    }

    private fun attribute(
        block: String,
        name: String,
    ): String? {
        val line = block.lines().firstOrNull { it.trim().startsWith("\"$name\"<blob>=") } ?: return null
        val value = line.substringAfter("<blob>=")
        if (value == "<NULL>") return null
        if (value.startsWith("0x")) {
            val hex = value.removePrefix("0x").substringBefore(' ')
            return String(
                ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() },
                Charsets.UTF_8,
            )
        }
        return value.removeSurrounding("\"")
    }

    private fun waitFor(
        what: String,
        condition: () -> Boolean,
    ) {
        val deadline = System.currentTimeMillis() + 60_000
        while (!condition()) {
            if (System.currentTimeMillis() > deadline) fail("timed out waiting for $what")
            Thread.sleep(20)
        }
    }

    private companion object {
        const val PREFIX = "dev.nucleusframework.securestorage.mactorture"
        const val FUZZ_STEPS = 400
    }
}
