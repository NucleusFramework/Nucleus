package dev.nucleusframework.securestorage.e2e

import org.junit.Assume.assumeTrue
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The Flatpak path inside a real sandbox: the child JVM runs under `flatpak run` of an installed
 * app (the Lab, `dev.nucleusframework.Lab//master`, by default), so `/.flatpak-info` exists, the
 * Secret Service is out of reach and the Secret portal sees a real app id. The JDK and the test
 * classpath are reached through `--filesystem=home` (Gradle keeps both under the home directory).
 *
 * Opt-in with `NUCLEUS_SECURE_STORAGE_E2E=1`; `NUCLEUS_SECURE_STORAGE_FLATPAK_APP` names another
 * installed app to borrow. Every secret it writes lives in that app's sandbox data directory
 * (`~/.var/app/<id>/data/nucleus-secure-storage`) and is deleted again.
 */
class FlatpakSandboxE2eTest {
    /** An installed app ref, with its branch when several are installed (`id//branch`). */
    private val app = System.getenv("NUCLEUS_SECURE_STORAGE_FLATPAK_APP") ?: "dev.nucleusframework.Lab//master"

    @BeforeTest
    fun requireSandbox() {
        assumeTrue("set NUCLEUS_SECURE_STORAGE_E2E=1 to run", System.getenv("NUCLEUS_SECURE_STORAGE_E2E") == "1")
        assumeTrue("needs flatpak and the $app Flatpak installed", installed(app))
        val home = System.getProperty("user.home")
        assumeTrue(
            "the JDK must be under the home directory to be visible in the sandbox",
            File(System.getProperty("java.home")).canonicalPath.startsWith(home),
        )
    }

    @Test
    fun secretsAndSafeStorageGoThroughTheSecretPortal() {
        val availability = run("availability")
        assertTrue(availability.startsWith("OK FlatpakSecretPortal null"), availability)

        assertEquals("OK <null>", run("get", SERVICE, "token"))
        assertEquals("OK stored", run("set", SERVICE, "token", "dans le bac à sable"))
        // Another sandboxed process reads it: the portal hands out the same secret every time.
        assertEquals("OK dans le bac à sable", run("get", SERVICE, "token"))
        assertEquals("OK true", run("delete", SERVICE, "token"))
        assertEquals("OK <null>", run("get", SERVICE, "token"))

        val sealed = run("encrypt", SERVICE, "flatpak-key", "0", "chiffré").removePrefix("OK ")
        assertEquals("OK chiffré", run("decrypt", SERVICE, "flatpak-key", sealed))
        // The SafeStorage key itself is a secret of the file store: clear() deletes it with the rest.
        assertEquals("OK stored", run("set", SERVICE, "other", "x"))
        assertEquals("OK cleared", run("clear", SERVICE))
        assertEquals("OK <null>", run("get", SERVICE, "other"))
        assertTrue(run("decrypt", SERVICE, "flatpak-key", sealed).startsWith("ERR KeyChanged"))

        // Leave the borrowed app's data as it was: drop the now empty directory of this service.
        val appId = app.substringBefore("//")
        val store = File(System.getProperty("user.home"), ".var/app/$appId/data/nucleus-secure-storage")
        store.listFiles()?.filter { it.isDirectory && it.list()?.isEmpty() == true }?.forEach { it.delete() }
        if (store.list()?.all { it == "portal-token" } == true) store.deleteRecursively()
    }

    private fun run(vararg args: String): String {
        val java = File(System.getProperty("java.home"), "bin/java").canonicalPath
        val command =
            listOf(
                // No document portal: it is not needed, and not mounted in every session (IDEs, SSH).
                "flatpak",
                "run",
                "--no-documents-portal",
                "--filesystem=home",
                "--command=$java",
                app,
                "-cp",
                System.getProperty("java.class.path"),
                E2eChild::class.java.name,
            ) + args
        val result = ChildJvm.result(ProcessBuilder(command).start(), timeoutSeconds = 120)
        println("flatpak ${args.first()}: $result")
        return result
    }

    private fun installed(app: String): Boolean =
        runCatching {
            val probe = ProcessBuilder("flatpak", "info", app).redirectErrorStream(true).start()
            probe.waitFor(30, TimeUnit.SECONDS) && probe.exitValue() == 0
        }.getOrDefault(false)

    private companion object {
        const val SERVICE = "dev.nucleusframework.securestorage.e2e.flatpak"
    }
}
