package dev.nucleusframework.securestorage.e2e

import org.junit.Assume.assumeTrue
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The Linux Secret Service path end to end, in child JVMs on a private session bus, so the
 * user's keyring is never touched: no daemon at all (headless), a gnome-keyring unlocked the
 * way CI does it, one that is locked with no prompter to ask (a prompt nobody will ever see),
 * and several processes racing to create a SafeStorage key.
 *
 * Opt-in with `NUCLEUS_SECURE_STORAGE_E2E=1`; needs `dbus-daemon`, `gdbus` and
 * `gnome-keyring-daemon`.
 */
class LinuxSecretServiceE2eTest {
    @BeforeTest
    fun requireOptIn() {
        assumeTrue("set NUCLEUS_SECURE_STORAGE_E2E=1 to run", System.getenv("NUCLEUS_SECURE_STORAGE_E2E") == "1")
        assumeTrue("needs dbus-daemon and gdbus on Linux", PrivateSessionBus.isSupported)
    }

    @Test
    fun withoutSecretServiceEverythingIsUnavailableQuickly() {
        PrivateSessionBus.start().use { bus ->
            val started = System.currentTimeMillis()
            val availability = ChildJvm.run(bus.env, "availability")
            assertTrue(availability.startsWith("OK SecretService Unavailable"), availability)
            val set = ChildJvm.run(bus.env, "set", SERVICE, "token", "v")
            println("no Secret Service: $availability / $set")
            assertTrue(set.startsWith("ERR Unavailable"), set)
            val encrypt = ChildJvm.run(bus.env, "encrypt", SERVICE, "key", "0", "x")
            assertTrue(encrypt.startsWith("ERR Unavailable"), encrypt)
            val seconds = (System.currentTimeMillis() - started) / 1000
            assertTrue(seconds < 30, "took $seconds s")
        }
    }

    @Test
    fun unlockedKeyringRoundTripsAcrossProcesses() {
        assumeTrue(PrivateSessionBus.hasGnomeKeyring)
        PrivateSessionBus.start().use { bus ->
            bus.startGnomeKeyring(unlockPassword = "e2e")
            assertTrue(ChildJvm.run(bus.env, "availability").startsWith("OK SecretService null"))
            assertEquals("OK <null>", ChildJvm.run(bus.env, "get", SERVICE, "token"))
            assertEquals("OK stored", ChildJvm.run(bus.env, "set", SERVICE, "token", "première"))
            // Another process reads what the first one wrote.
            assertEquals("OK première", ChildJvm.run(bus.env, "get", SERVICE, "token"))
            assertEquals("OK stored", ChildJvm.run(bus.env, "set", SERVICE, "token", "seconde"))
            assertEquals("OK seconde", ChildJvm.run(bus.env, "get", SERVICE, "token"))
            assertEquals("OK true", ChildJvm.run(bus.env, "delete", SERVICE, "token"))
            assertEquals("OK false", ChildJvm.run(bus.env, "delete", SERVICE, "token"))

            val sealed = ChildJvm.run(bus.env, "encrypt", SERVICE, "key", "0", "chiffré").removePrefix("OK ")
            assertEquals("OK chiffré", ChildJvm.run(bus.env, "decrypt", SERVICE, "key", sealed))
        }
    }

    /** `clear` deletes every secret of one service (its SafeStorage key included), no other service's. */
    @Test
    fun clearDeletesOneServiceOnly() {
        assumeTrue(PrivateSessionBus.hasGnomeKeyring)
        PrivateSessionBus.start().use { bus ->
            bus.startGnomeKeyring(unlockPassword = "e2e")
            val other = "$SERVICE.other"
            assertEquals("OK stored", ChildJvm.run(bus.env, "set", SERVICE, "a", "1"))
            assertEquals("OK stored", ChildJvm.run(bus.env, "set", SERVICE, "b", "2"))
            assertEquals("OK stored", ChildJvm.run(bus.env, "set", other, "a", "kept"))
            val sealed = ChildJvm.run(bus.env, "encrypt", SERVICE, "key", "0", "x").removePrefix("OK ")

            assertEquals("OK cleared", ChildJvm.run(bus.env, "clear", SERVICE))
            assertEquals("OK <null>", ChildJvm.run(bus.env, "get", SERVICE, "a"))
            assertEquals("OK <null>", ChildJvm.run(bus.env, "get", SERVICE, "b"))
            assertTrue(ChildJvm.run(bus.env, "decrypt", SERVICE, "key", sealed).startsWith("ERR KeyChanged"))
            assertEquals("OK kept", ChildJvm.run(bus.env, "get", other, "a"))
            // Clearing an empty service is not an error.
            assertEquals("OK cleared", ChildJvm.run(bus.env, "clear", SERVICE))
        }
    }

    /**
     * Processes started together all find no key, and each creates one. Every ciphertext they
     * return must still decrypt afterwards: the key one of them used must not have been replaced.
     */
    @Test
    fun keyCreationRaceAcrossProcessesLosesNothing() {
        assumeTrue(PrivateSessionBus.hasGnomeKeyring)
        PrivateSessionBus.start().use { bus ->
            bus.startGnomeKeyring(unlockPassword = "e2e")
            val lost = mutableListOf<String>()
            repeat(RACE_ROUNDS) { round ->
                val keyName = "race-$round"
                val goAt = System.currentTimeMillis() + RACE_START_DELAY_MILLIS
                val racers =
                    (0 until RACERS).map {
                        ChildJvm.start(
                            bus.env,
                            "encrypt",
                            SERVICE,
                            keyName,
                            "$goAt",
                            "racer-$it",
                        )
                    }
                val sealed = racers.map { ChildJvm.result(it) }
                sealed.forEachIndexed { racer, result ->
                    assertTrue(result.startsWith("OK "), "round $round racer $racer: $result")
                    val opened = ChildJvm.run(bus.env, "decrypt", SERVICE, keyName, result.removePrefix("OK "))
                    if (opened != "OK racer-$racer") lost += "round $round racer $racer: $opened"
                }
            }
            assertEquals(emptyList(), lost, "ciphertexts made undecryptable by a concurrent key creation")
        }
    }

    /** A locked gnome-keyring with no prompter on the bus refuses at once: no hang, no new key. */
    @Test
    fun aLockedKeyringWithoutPrompterIsUnavailable() {
        assumeTrue(PrivateSessionBus.hasGnomeKeyring)
        PrivateSessionBus.start().use { bus ->
            bus.startGnomeKeyring(unlockPassword = null)
            val started = System.currentTimeMillis()
            val set = ChildJvm.run(bus.env, "set", SERVICE, "token", "v")
            val encrypt = ChildJvm.run(bus.env, "encrypt", SERVICE, "key", "0", "x")
            val seconds = (System.currentTimeMillis() - started) / 1000
            println("locked keyring, no prompter: $set / $encrypt after $seconds s")
            assertTrue(set.startsWith("ERR Unavailable"), set)
            assertTrue(encrypt.startsWith("ERR Unavailable"), encrypt)
            assertTrue(seconds < 30, "took $seconds s")
        }
    }

    /**
     * A Secret Service whose unlock prompt never completes (gnome-keyring with concurrent
     * unlocks, mitya57/secretstorage#33). The call must fail within the prompt timeout instead
     * of hanging, and the process must still answer the next call.
     */
    @Test
    fun aPromptThatNeverCompletesTimesOut() {
        assumeTrue("needs python3 with GObject introspection", PrivateSessionBus.hasPythonGio)
        PrivateSessionBus.start().use { bus ->
            bus.startHangingSecretService()
            val command =
                ChildJvm.command("get-twice", SERVICE, "token").toMutableList().apply {
                    add(1, "-Dnucleus.secureStorage.promptTimeoutSeconds=3")
                }
            val started = System.currentTimeMillis()
            val result = ChildJvm.result(ChildJvm.start(command, bus.env), timeoutSeconds = 60)
            val seconds = (System.currentTimeMillis() - started) / 1000
            println("prompt that never completes: $result after $seconds s")
            // Both calls time out: the first one's stuck thread does not block the second.
            assertTrue(result.startsWith("OK Unavailable,Unavailable"), result)
            assertTrue(seconds < 30, "took $seconds s: $result")
        }
    }

    /**
     * The user cancels the unlock dialog: reported as `UserCanceled`, not as "no keyring". The
     * first two sessions are refused, as kwalletd refuses a short Diffie-Hellman key once in ~256
     * sessions: the third attempt gets through, so the store is reached at all.
     */
    @Test
    fun aDismissedPromptIsAUserCancelAndRefusedSessionsAreRetried() {
        assumeTrue("needs python3 with GObject introspection", PrivateSessionBus.hasPythonGio)
        PrivateSessionBus.start().use { bus ->
            bus.startHangingSecretService(prompt = "dismiss", openSessionFailures = 2)
            val result = ChildJvm.run(bus.env, "get", SERVICE, "token")
            println("dismissed prompt after 2 refused sessions: $result")
            assertTrue(result.startsWith("ERR UserCanceled"), result)
        }
    }

    private companion object {
        const val SERVICE = "dev.nucleusframework.securestorage.e2e"
        const val RACE_ROUNDS = 5
        const val RACERS = 4
        const val RACE_START_DELAY_MILLIS = 4_000L
    }
}
