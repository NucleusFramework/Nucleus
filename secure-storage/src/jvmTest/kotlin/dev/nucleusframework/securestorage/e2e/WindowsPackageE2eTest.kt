package dev.nucleusframework.securestorage.e2e

import org.junit.AfterClass
import org.junit.Assume.assumeTrue
import org.junit.BeforeClass
import java.io.File
import java.security.MessageDigest
import java.util.Base64
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The Windows package store ([dev.nucleusframework.securestorage.SecretStoreOptions.windowsPackageStore])
 * inside real MSIX packages, registered loose for the run ([WindowsTestPackage]) and removed after.
 * Every child JVM runs with the package's identity. The oracles do not go through the library:
 * WinRT's `ApplicationData.Current.LocalFolder` for the location, .NET's
 * `ProtectedData.Unprotect` from an unpackaged PowerShell for the content, `cmdkey` for the
 * Credential Manager.
 *
 * Opt-in with `NUCLEUS_SECURE_STORAGE_E2E=1` on Windows with Developer Mode on.
 */
class WindowsPackageE2eTest {
    private val base64 = Base64.getEncoder()

    private fun b64(text: String) = base64.encodeToString(text.toByteArray())

    private fun seed(scenario: String): Long {
        val seed = System.getProperty("nucleus.secureStorage.torture.seed")?.toLongOrNull() ?: Random.nextLong()
        println("[torture] secure-storage Windows package $scenario seed=$seed")
        return seed
    }

    private fun iterations(default: Int): Int {
        val configured =
            System.getProperty("nucleus.secureStorage.torture.iterations")?.toIntOrNull()?.takeIf { it > 0 }
                ?: return default
        return maxOf(1, (default.toLong() * configured / FUZZ_STEPS).toInt())
    }

    @Test
    fun theStoreLivesInThePackageLocalState() {
        assertEquals("OK ${app.familyName}", app.run("identity"))
        assertEquals("OK WindowsPackageStore null null", app.run("availability"))
        // Where WinRT itself says the package's local folder is.
        assertEquals(File(app.localFolder()), app.storeRoot.parentFile)
    }

    @Test
    fun secretsCrossProcessesOfThePackageOnly() {
        val service = "$PREFIX.cross"
        assertEquals("OK stored", app.run("set", service, "token", "packaged value"))
        assertEquals("OK packaged value", app.run("get", service, "token"))
        assertTrue(File(app.storeRoot, "${sha256(service)}\\${sha256("token")}").isFile)
        // Not in the Credential Manager.
        assertFalse(WindowsTestPackage.powershell("cmdkey /list").contains(service))
        // Another package has a store of its own.
        assertEquals("OK <null>", other.run("get", service, "token"))
        // A process without package identity is refused, whatever it asks.
        val command = ChildJvm.command("get", service, "token").toMutableList()
        command.add(1, "-Dnucleus.e2e.packageStore=true")
        val unpackaged = ChildJvm.result(ChildJvm.start(command))
        assertTrue(unpackaged.startsWith("ERR AccessDenied"), unpackaged)
        assertEquals("OK cleared", app.run("clear", service))
        assertFalse(File(app.storeRoot, sha256(service)).exists())
    }

    /** Four processes create the same SafeStorage key at once: every ciphertext still opens. */
    @Test
    fun safeStorageKeyCreationRaceAcrossProcesses() {
        val service = "$PREFIX.race"
        repeat(3) { round ->
            val goAt = System.currentTimeMillis() + 6_000
            val children = List(4) { app.start("encrypt", service, "race-$round", "$goAt", "plain-$it") }
            val sealed = children.map { it.result(120) }
            sealed.forEach { assertTrue(it.startsWith("OK "), "round $round: $sealed") }
            sealed.forEachIndexed { i, line ->
                assertEquals(
                    "OK plain-$i",
                    app.run("decrypt", service, "race-$round", line.removePrefix("OK ")),
                    "round $round",
                )
            }
        }
        app.run("clear", service)
    }

    /** The seeded fuzz in the package, its model checked against the files by DPAPI from outside. */
    @Test
    fun seededFuzzAgreesWithDpapiOracle() {
        val seed = seed("fuzz")
        val services = listOf("$PREFIX.fuzz.a", "$PREFIX fuzz/b@é", "🔑.$PREFIX.c")
        val child = app.start("fuzz", "$seed", "${iterations(FUZZ_STEPS)}", *services.map(::b64).toTypedArray())
        val result = child.result(900)
        assertTrue(result.startsWith("OK "), "seed $seed: $result")
        assertEquals(emptyList(), child.lines.filter { it.startsWith("FAIL ") }, "seed $seed: broken contracts")
        val model =
            child.lines.filter { it.startsWith("MODEL ") }.map { line ->
                val (service, account, value) = line.removePrefix("MODEL ").split(' ')
                Triple(String(Base64.getDecoder().decode(service)), String(Base64.getDecoder().decode(account)), value)
            }
        assertTrue(model.isNotEmpty(), "seed $seed: the fuzz ended with no secret")
        val opened = dpapiOracle(model.map { (service, account, _) -> service to account })
        assertEquals(model.size, opened.size, "seed $seed: the oracle read ${opened.size} of ${model.size} files")
        println("[torture] Windows package fuzz: ${model.size} secrets checked by the DPAPI oracle")
        model.zip(opened).forEach { (entry, read) ->
            assertEquals(entry.third, read, "seed $seed: ${entry.first} / ${entry.second}")
        }
        services.forEach { app.run("clear", it) }
    }

    @Test
    fun stormOfCoroutines() {
        val seed = seed("storm")
        val result =
            app.run(
                "storm",
                "$seed",
                "16",
                "${iterations(STORM_OPERATIONS)}",
                "$PREFIX.storm",
                timeoutSeconds = 600,
            )
        assertEquals("OK failures=0", result, "seed $seed")
        app.run("clear", "$PREFIX.storm")
    }

    /** A writer killed mid-write leaves the last finished value or the attempted one, and no temp file. */
    @Test
    fun killedWriterLeavesAWholeValue() {
        val service = "$PREFIX.kill"
        val random = Random(seed("kill"))
        repeat(KILLS) { round ->
            val writer = app.start("writer", service, "account")
            val pid = writer.awaitLine(120) { it.startsWith("PID ") }?.removePrefix("PID ")
            assertTrue(pid != null, "round $round: no writer pid: ${writer.lines.takeLast(3)}")
            assertTrue(writer.awaitLine(120) { it.startsWith("DONE ") } != null, "round $round: no write done")
            Thread.sleep(random.nextLong(0, 400))
            WindowsTestPackage.powershell("Stop-Process -Id $pid -Force")
            writer.process.waitFor()
            val done =
                writer.lines
                    .lastOrNull { it.startsWith("DONE ") }
                    ?.removePrefix("DONE ")
                    ?.toLong() ?: 0
            val value = app.run("get", service, "account")
            assertTrue(value == "OK v$done" || value == "OK v${done + 1}", "round $round: done=$done read $value")
        }
        // The next write sweeps the temporaries of the killed writers (past their grace period).
        Thread.sleep(2_500)
        app.run("set", service, "account", "final")
        val leftovers =
            File(
                app.storeRoot,
                sha256(service),
            ).listFiles()!!.map { it.name }.filter { it.endsWith(".tmp") }
        assertEquals(emptyList(), leftovers)
        app.run("clear", service)
    }

    /**
     * Readers in other processes while a writer replaces the file in a loop: Windows replaces a
     * file another process has open, and readers never see a torn, locked or missing file.
     */
    @Test
    fun readersInOtherProcessesDuringRewrites() {
        val service = "$PREFIX.readers"
        assertEquals("OK stored", app.run("set", service, "account", "v0"))
        val writer = app.start("writer", service, "account")
        assertTrue(
            writer.awaitLine(120) { it.startsWith("DONE ") } != null,
            "no write done: ${writer.lines.takeLast(3)}",
        )
        val readers = List(3) { app.start("loop-get", service, "account", "8000") }
        val results = readers.map { it.result(120) }
        val pid = writer.lines.first { it.startsWith("PID ") }.removePrefix("PID ")
        WindowsTestPackage.powershell("Stop-Process -Id $pid -Force")
        writer.process.waitFor()
        val writes = writer.lines.count { it.startsWith("DONE ") }
        println("[torture] Windows package readers: $writes writes, readers $results")
        assertTrue(writes > 20, "the writer barely wrote: $writes")
        results.forEach {
            assertTrue(
                Regex("OK value=\\d+").matches(it),
                "a reader saw something else than a value: $it",
            )
        }
        readers.forEach { reader -> assertEquals(emptyList(), reader.lines.filter { it.startsWith("ERROR ") }) }
        app.run("clear", service)
    }

    @Test
    fun noThreadLeak() {
        val result = app.run("leaks", "2000", "$PREFIX.leaks", timeoutSeconds = 600)
        val threads = Regex("threads=(\\d+)->(\\d+)").find(result)?.destructured
        assertTrue(threads != null, result)
        val (before, after) = threads
        assertTrue(after.toInt() <= before.toInt() + 2, result)
    }

    /** Windows deletes the package's LocalState, and the secrets with it, on uninstall. */
    @Test
    fun uninstallingTheAppDeletesItsSecrets() {
        WindowsTestPackage.register("$PACKAGE.Uninstall", workDirectory).use { doomed ->
            assertEquals("OK stored", doomed.run("set", "$PREFIX.doomed", "token", "gone with the app"))
            val root = doomed.storeRoot
            assertTrue(root.isDirectory)
            doomed.close()
            assertFalse(root.exists(), "$root survived the uninstall")
        }
    }

    /**
     * Opens each (service, account) file of the app's store with .NET's DPAPI from an unpackaged
     * PowerShell: the content in base64, or `ERR <message>`.
     */
    private fun dpapiOracle(entries: List<Pair<String, String>>): List<String> {
        val list = File.createTempFile("oracle", ".txt", workDirectory)
        val out = File.createTempFile("oracle", ".out", workDirectory)
        list.writeText(
            entries.joinToString("\n") { (service, account) ->
                val file = File(app.storeRoot, "${sha256(service)}\\${sha256(account)}").path
                val entropy = KEY_INFO.toByteArray() + 0 + "$service\u0000$account".toByteArray(Charsets.UTF_8)
                "$file\t${base64.encodeToString(entropy)}"
            },
        )
        val script = File.createTempFile("oracle", ".ps1", workDirectory)
        script.writeText(
            """
            Add-Type -AssemblyName System.Security
            ${'$'}results = foreach (${'$'}line in Get-Content -Encoding UTF8 '${list.path}') {
                ${'$'}path, ${'$'}entropy = ${'$'}line -split "`t"
                try {
                    ${'$'}bytes = [IO.File]::ReadAllBytes(${'$'}path)
                    if (${'$'}bytes[0] -ne 1) { 'ERR version'; continue }
                    ${'$'}blob = New-Object byte[] (${'$'}bytes.Length - 1)
                    [Array]::Copy(${'$'}bytes, 1, ${'$'}blob, 0, ${'$'}blob.Length)
                    ${'$'}plain = [Security.Cryptography.ProtectedData]::Unprotect(
                        ${'$'}blob, [Convert]::FromBase64String(${'$'}entropy), 'CurrentUser')
                    [Convert]::ToBase64String(${'$'}plain)
                } catch { "ERR " + ${'$'}_.Exception.Message }
            }
            ${'$'}results | Set-Content -Encoding ASCII '${out.path}'
            """.trimIndent(),
        )
        WindowsTestPackage.powershell("& '${script.path}'")
        return out.readLines().map { it.trim() }
    }

    private fun sha256(text: String): String =
        MessageDigest
            .getInstance(
                "SHA-256",
            ).digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    companion object {
        private const val PACKAGE = "Nucleus.SecureStorageE2E"
        private const val PREFIX = "dev.nucleusframework.securestorage.package-e2e"
        private const val KEY_INFO = "dev.nucleusframework.secure-storage/windows-package/v1"
        private const val FUZZ_STEPS = 400
        private const val STORM_OPERATIONS = 150
        private const val KILLS = 8

        private val workDirectory = File("build/tmp/secure-storage-package-e2e").absoluteFile
        private lateinit var app: WindowsTestPackage
        private lateinit var other: WindowsTestPackage

        @BeforeClass
        @JvmStatic
        fun registerPackages() {
            assumeTrue("set NUCLEUS_SECURE_STORAGE_E2E=1 to run", System.getenv("NUCLEUS_SECURE_STORAGE_E2E") == "1")
            assumeTrue("needs Windows with Developer Mode", WindowsTestPackage.supported())
            workDirectory.mkdirs()
            app = WindowsTestPackage.register(PACKAGE, workDirectory)
            other = WindowsTestPackage.register("$PACKAGE.Other", workDirectory)
        }

        @AfterClass
        @JvmStatic
        fun removePackages() {
            if (::app.isInitialized) app.close()
            if (::other.isInitialized) other.close()
        }
    }
}
