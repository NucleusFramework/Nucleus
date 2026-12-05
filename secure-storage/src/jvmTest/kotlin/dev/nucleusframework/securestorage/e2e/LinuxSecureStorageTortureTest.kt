package dev.nucleusframework.securestorage.e2e

import org.junit.Assume.assumeTrue
import java.nio.file.Files
import java.util.Base64
import kotlin.random.Random
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The secure-storage torture suite on Linux. Every scenario runs in child JVMs on a private
 * session bus with a gnome-keyring of its own (the user's keyring is never touched), and checks
 * against oracles that share no code with ours: libsecret reading the Secret Service
 * (`libsecret_dump.py`), `/proc`, the file system.
 *
 * Opt-in with `NUCLEUS_SECURE_STORAGE_TORTURE=1` (a few minutes); needs `dbus-daemon`, `gdbus`,
 * `gnome-keyring-daemon` and python3 with GObject introspection (libsecret, Gio).
 * Seeds are printed (`[torture] … seed=`); replay with `-PsecureStorageSeed=<seed>`, scale with
 * `-PsecureStorageIterations=<n>`.
 */
class LinuxSecureStorageTortureTest {
    @BeforeTest
    fun requireOptIn() {
        assumeTrue(
            "set NUCLEUS_SECURE_STORAGE_TORTURE=1 to run",
            System.getenv("NUCLEUS_SECURE_STORAGE_TORTURE") == "1",
        )
        assumeTrue(
            "needs dbus-daemon, gdbus, gnome-keyring-daemon",
            PrivateSessionBus.isSupported && PrivateSessionBus.hasGnomeKeyring,
        )
        assumeTrue("needs python3 with GObject introspection", PrivateSessionBus.hasPythonGio)
    }

    private fun seed(scenario: String): Long {
        val seed = System.getProperty("nucleus.secureStorage.torture.seed")?.toLongOrNull() ?: Random.nextLong()
        println("[torture] secure-storage $scenario seed=$seed")
        return seed
    }

    /**
     * [default] scaled by `-PsecureStorageIterations`: that value is the length of the main fuzz
     * ([FUZZ_STEPS] by default), and every other count follows in proportion (600 makes 12
     * kill rounds out of 8, not 600).
     */
    private fun iterations(default: Int): Int {
        val configured =
            System.getProperty("nucleus.secureStorage.torture.iterations")?.toIntOrNull()?.takeIf { it > 0 }
                ?: return default
        return maxOf(1, (default.toLong() * configured / FUZZ_STEPS).toInt())
    }

    private fun b64(text: String) = Base64.getEncoder().encodeToString(text.toByteArray())

    /**
     * Seeded random operations (hostile names, boundary and 1 MB values, clears, SafeStorage
     * round trips and tampering), checked step by step against the model, then the model
     * checked against what libsecret reads.
     */
    @Test
    fun seededFuzzAgreesWithLibsecret() {
        val seed = seed("fuzz")
        PrivateSessionBus.start().use { bus ->
            bus.startGnomeKeyring(unlockPassword = "torture")
            val services = listOf("torture.fuzz.a", "torture fuzz/b@é", "🔑.torture.c")
            val child =
                RunningChild(
                    ChildJvm.start(
                        bus.env,
                        "fuzz",
                        "$seed",
                        "${iterations(FUZZ_STEPS)}",
                        *services.map(::b64).toTypedArray(),
                    ),
                )
            val result = child.result(timeoutSeconds = 600)
            val failures = child.lines.filter { it.startsWith("FAIL ") }
            assertTrue(result.startsWith("OK "), "seed $seed: $result")
            assertEquals(emptyList(), failures, "seed $seed: broken contracts")
            assertModelMatchesLibsecret(bus, child.lines, services, seed)
        }
    }

    /** Four processes fuzzing at once, each on services of its own, all checked by libsecret. */
    @Test
    fun parallelProcessesFuzzWithoutInterference() {
        val seed = seed("parallel-fuzz")
        PrivateSessionBus.start().use { bus ->
            bus.startGnomeKeyring(unlockPassword = "torture")
            val runs =
                (0 until PARALLEL_PROCESSES).map { index ->
                    val services = listOf("torture.p$index.a", "torture.p$index.b")
                    services to
                        RunningChild(
                            ChildJvm.start(
                                bus.env,
                                "fuzz",
                                "${seed + index}",
                                "${iterations(150)}",
                                *services.map(::b64).toTypedArray(),
                            ),
                        )
                }
            // Every process done before libsecret looks: the others' deletes would race its listing.
            val results = runs.map { (_, child) -> child.result(timeoutSeconds = 600) }
            runs.forEachIndexed { index, (services, child) ->
                assertTrue(results[index].startsWith("OK "), "seed ${seed + index}: ${results[index]}")
                assertEquals(
                    emptyList(),
                    child.lines.filter { it.startsWith("FAIL ") },
                    "process $index (seed ${seed + index})",
                )
                assertModelMatchesLibsecret(bus, child.lines, services, seed + index)
            }
        }
    }

    /** 16 coroutines on all cores of one process: own accounts, shared accounts, one SafeStorage key. */
    @Test
    fun stormInOneProcess() {
        val seed = seed("storm")
        PrivateSessionBus.start().use { bus ->
            bus.startGnomeKeyring(unlockPassword = "torture")
            val child =
                RunningChild(ChildJvm.start(bus.env, "storm", "$seed", "16", "${iterations(60)}", "torture.storm"))
            val result = child.result(timeoutSeconds = 600)
            assertEquals(
                "OK failures=0",
                result,
                "seed $seed: ${child.lines.filter { it.startsWith("FAIL ") }.take(20)}",
            )
        }
    }

    /**
     * A writer killed with SIGKILL at a random instant, again and again: the item must hold the
     * last value it finished writing or the one in flight, whole, and the next process must get
     * through (no lock, session or prompt left behind).
     */
    @Test
    fun killNineDuringWrites() {
        val seed = seed("kill-writes")
        val random = Random(seed)
        PrivateSessionBus.start().use { bus ->
            bus.startGnomeKeyring(unlockPassword = "torture")
            repeat(iterations(8)) { round ->
                val writer = RunningChild(ChildJvm.start(bus.env, "writer", "torture.kill", "counter"))
                waitFor("round $round: first write") { writer.lines.any { it.startsWith("DONE ") } }
                Thread.sleep(random.nextLong(20, 1_500))
                val lines = writer.kill()
                val done = lines.lastOrNull { it.startsWith("DONE ") }?.substringAfter(' ')?.toLong() ?: 0
                val attempted = lines.lastOrNull { it.startsWith("ATTEMPT ") }?.substringAfter(' ')?.toLong() ?: 0
                val stored = bus.libsecretDump("torture.kill")["counter"]?.let(::String)
                assertTrue(
                    stored == "v$done" || stored == "v$attempted",
                    "round $round (seed $seed): holds $stored after DONE $done / ATTEMPT $attempted",
                )
                val next = ChildJvm.run(bus.env, "get", "torture.kill", "counter", timeoutSeconds = 30)
                assertEquals("OK $stored", next, "round $round: the next process")
            }
        }
    }

    /**
     * Three processes race to create one SafeStorage key and one is SIGKILLed at a random
     * instant: the survivors' ciphertexts must still open, and a new process must create or read
     * the key at once (a dead process's file lock is released by the OS).
     */
    @Test
    fun killNineDuringKeyCreation() {
        val seed = seed("kill-key-creation")
        val random = Random(seed)
        PrivateSessionBus.start().use { bus ->
            bus.startGnomeKeyring(unlockPassword = "torture")
            repeat(iterations(6)) { round ->
                val keyName = "kill-key-$round"
                val goAt = System.currentTimeMillis() + 3_000
                val racers =
                    (0 until 3).map {
                        RunningChild(ChildJvm.start(bus.env, "encrypt", "torture.kill", keyName, "$goAt", "racer-$it"))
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
                            bus.env,
                            "decrypt",
                            "torture.kill",
                            keyName,
                            result.removePrefix("OK "),
                            timeoutSeconds = 30,
                        )
                    assertEquals("OK racer-$index", opened, "round $round (seed $seed): racer $index's ciphertext")
                }
                val started = System.currentTimeMillis()
                val after = ChildJvm.run(bus.env, "encrypt", "torture.kill", keyName, "0", "after", timeoutSeconds = 30)
                assertTrue(after.startsWith("OK "), "round $round: a process after the kill: $after")
                assertTrue(System.currentTimeMillis() - started < 20_000, "round $round: the lock was not released")
            }
        }
    }

    /**
     * The keyring daemon is SIGKILLed under a process reading in a loop, then started again:
     * reads fail as Unavailable meanwhile (never hang, never crash) and work again afterwards in
     * the same process (the connection is reopened).
     */
    @Test
    fun keyringDaemonDiesAndComesBack() {
        PrivateSessionBus.start().use { bus ->
            bus.startGnomeKeyring(unlockPassword = "torture")
            assertEquals("OK stored", ChildJvm.run(bus.env, "set", "torture.daemon", "token", "survives"))
            val reader = RunningChild(ChildJvm.start(bus.env, "loop-get", "torture.daemon", "token", "12000"))
            waitFor("first read") { reader.lines.any { it == "READ value" } }
            Thread.sleep(1_000)
            bus.killGnomeKeyring()
            Thread.sleep(2_500)
            bus.startGnomeKeyring(unlockPassword = "torture")
            val result = reader.result(timeoutSeconds = 60)
            val reads = reader.lines.filter { it.startsWith("READ ") }.map { it.removePrefix("READ ") }
            println("daemon restart: $result ${reader.lines.filter { it.startsWith("ERROR ") }.distinct()}")
            assertTrue(result.startsWith("OK "), result)
            val firstGap = reads.indexOfFirst { it != "value" }
            assertTrue(firstGap > 0, "reads never failed while the daemon was dead: $result")
            assertTrue(
                reads.drop(firstGap).all { it == "value" || it == "Unavailable" },
                "unexpected outcomes: $result",
            )
            assertEquals("value", reads.last(), "reads did not recover after the restart: $result")
        }
    }

    /** Thousands of operations: descriptors (sockets of D-Bus connections) and threads stay flat. */
    @Test
    fun noDescriptorOrThreadLeak() {
        PrivateSessionBus.start().use { bus ->
            bus.startGnomeKeyring(unlockPassword = "torture")
            val result = ChildJvm.run(bus.env, "leaks", "${iterations(3_000)}", "torture.leaks", timeoutSeconds = 900)
            println("leaks: $result")
            val match = Regex("fds=(\\d+)->(\\d+) threads=(\\d+)->(\\d+)").find(result) ?: fail(result)
            val (fdsBefore, fdsAfter, threadsBefore, threadsAfter) = match.destructured
            assertTrue(fdsAfter.toInt() - fdsBefore.toInt() <= 4, "descriptors grew: $result")
            assertTrue(threadsAfter.toInt() - threadsBefore.toInt() <= 4, "threads grew: $result")
        }
    }

    /**
     * Prompts that never complete, call after call: each fails within the timeout, and the threads
     * left in native code stay bounded by the number of timeouts (nothing piles up per call).
     */
    @Test
    fun repeatedHungPromptsStayBounded() {
        PrivateSessionBus.start().use { bus ->
            bus.startHangingSecretService()
            val calls = 6
            val command =
                ChildJvm.command("loop-get", "torture.hang", "token", "${calls * 1_000L}").toMutableList().apply {
                    add(1, "-Dnucleus.secureStorage.promptTimeoutSeconds=1")
                }
            val started = System.currentTimeMillis()
            val child = RunningChild(ChildJvm.start(command, bus.env))
            val result = child.result(timeoutSeconds = 120)
            val seconds = (System.currentTimeMillis() - started) / 1_000
            println("hung prompts: $result in $seconds s")
            assertTrue(result.startsWith("OK Unavailable="), result)
            assertTrue(child.lines.filter { it.startsWith("READ ") }.all { it == "READ Unavailable" }, result)
        }
    }

    /**
     * Writers on the Flatpak file store SIGKILLed at random: the file holds a whole value (never
     * Corrupted), and no temporary file is left behind to pile up.
     */
    @Test
    fun flatpakStoreSurvivesKillNine() {
        val seed = seed("flatpak-kill")
        val random = Random(seed)
        val root = Files.createTempDirectory("nucleus-flatpak-torture").toFile()
        try {
            repeat(iterations(10)) { round ->
                val writers =
                    (0 until 2).map {
                        RunningChild(
                            ChildJvm.start(emptyMap(), "flatpak-writer", root.path, "counter"),
                        )
                    }
                writers.forEach { writer ->
                    waitFor("round $round: first write") { writer.lines.any { it.startsWith("DONE ") } }
                }
                Thread.sleep(random.nextLong(5, 400))
                writers.forEach { it.kill() }
            }
            // A killed writer's temporary may stay until the next write sweeps it (after a grace
            // period that protects one being created): the store must not accumulate them.
            Thread.sleep(2_500)
            val after = RunningChild(ChildJvm.start(emptyMap(), "flatpak-writer", root.path, "counter"))
            waitFor("a write after the kills") { after.lines.any { it.startsWith("DONE ") } }
            after.kill()
            val files = root.walkTopDown().filter { it.isFile }.toList()
            val temporary = files.filter { it.name.endsWith(".tmp") }
            assertTrue(
                temporary.size <= 1,
                "seed $seed: temporaries of dead writers piled up: ${temporary.map { it.name }}",
            )
            assertEquals(1, files.size - temporary.size, "seed $seed: ${files.map { it.name }}")
            // Whatever instant the last writer died at, the file holds a whole value.
            val read = ChildJvm.run(emptyMap(), "flatpak-get", root.path, "counter", timeoutSeconds = 30)
            assertTrue(Regex("OK v\\d+").matches(read), "seed $seed: after the kills the file reads $read")
        } finally {
            root.deleteRecursively()
        }
    }

    private fun assertModelMatchesLibsecret(
        bus: PrivateSessionBus,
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
        for (service in services) {
            val expected = model[service].orEmpty().toMap()
            // SafeStorage keys are accounts of the service too: not part of the model.
            val actual = bus.libsecretDump(service).filterKeys { !it.startsWith("torture-key-") }
            assertEquals(expected.keys, actual.keys, "seed $seed: accounts of \"$service\" seen by libsecret")
            expected.forEach { (account, value) ->
                assertTrue(
                    value.contentEquals(actual[account]),
                    "seed $seed: \"$service\"/\"$account\" differs in libsecret",
                )
            }
        }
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
        const val PARALLEL_PROCESSES = 4
        const val FUZZ_STEPS = 400
    }
}
