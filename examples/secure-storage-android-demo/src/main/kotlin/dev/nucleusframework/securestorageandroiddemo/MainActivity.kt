package dev.nucleusframework.securestorageandroiddemo

import android.app.Activity
import android.os.Bundle
import android.util.Log
import android.widget.ScrollView
import android.widget.TextView
import dev.nucleusframework.securestorage.SafeStorage
import dev.nucleusframework.securestorage.SecretAccessibility
import dev.nucleusframework.securestorage.SecretStore
import dev.nucleusframework.securestorage.SecretStoreOptions
import dev.nucleusframework.securestorage.SecureStorage
import dev.nucleusframework.securestorage.SecureStorageBackend
import dev.nucleusframework.securestorage.SecureStorageError
import dev.nucleusframework.securestorage.SecureStorageException
import dev.nucleusframework.securestorage.torture.SecureStorageTorture
import dev.nucleusframework.securestorageandroiddemo.RaceService.Companion.RACE_OPTIONS
import dev.nucleusframework.securestorageandroiddemo.RaceService.Companion.SERVICE
import dev.nucleusframework.securestorageandroiddemo.RaceService.Companion.TAG
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.security.KeyStore

/**
 * The secure-storage E2E suite on a device: each suite logs `RESULT <suite> PASS|FAIL <detail>`
 * on logcat (tag `SecureStorageE2E`) and on screen, then `DONE pass=<n> fail=<n>`.
 *
 * Driven over adb by `scripts/secure-storage-android-e2e.sh`, or by hand:
 * `adb shell am start -n dev.nucleusframework.securestorageandroiddemo/.MainActivity --es suite <suites>`
 * where `<suites>` is `all` or a comma-separated list of [suites] names; `persist-write` and
 * `persist-read` (run across a `force-stop`) are not part of `all`.
 */
class MainActivity : Activity() {
    private lateinit var output: TextView
    private val scope = MainScope()
    private var passed = 0
    private var failed = 0

    /** The torture suites' seed and size, from the `seed` / `steps` extras (`scripts/torture.sh`). */
    private var tortureSeed = 0L
    private var tortureSteps = 300

    private val suites: Map<String, suspend () -> String> =
        linkedMapOf(
            "unlocked-required-probe" to ::unlockedRequiredProbe,
            "availability" to ::availability,
            "round-trip" to ::roundTrip,
            "accessibilities" to ::accessibilities,
            "edge-cases" to ::edgeCases,
            "concurrency" to ::concurrency,
            "files-on-disk" to ::filesOnDisk,
            "safe-storage" to ::safeStorage,
            "key-lost" to ::keyLost,
            "clear" to ::clear,
            "multi-process-race" to ::multiProcessRace,
            "persist-write" to ::persistWrite,
            "persist-read" to ::persistRead,
            "locked-prepare" to ::lockedPrepare,
            "locked-read" to ::lockedRead,
            "torture-fuzz" to ::tortureFuzz,
            "torture-storm" to ::tortureStorm,
            "torture-kill-start" to ::tortureKillStart,
            "torture-kill-now" to ::tortureKillNow,
            "torture-kill-check" to ::tortureKillCheck,
        )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // The race starts services, which Android refuses to a background app: stay in front,
        // screen on, even when adb launches the suite on a sleeping device.
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        }
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        output = TextView(this).apply { setPadding(32, 32, 32, 32) }
        setContentView(ScrollView(this).apply { addView(output) })
        start(intent)
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        start(intent)
    }

    private fun start(intent: android.content.Intent) {
        tortureSeed = intent.getStringExtra("seed")?.toLongOrNull() ?: kotlin.random.Random.nextLong()
        tortureSteps = intent.getStringExtra("steps")?.toIntOrNull() ?: tortureSteps
        run(intent.getStringExtra("suite") ?: "all")
    }

    override fun onDestroy() {
        scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        super.onDestroy()
    }

    private fun run(selection: String) {
        val names =
            if (selection == "all") {
                suites.keys.filterNot {
                    it.startsWith("persist-") ||
                        it.startsWith("locked-") ||
                        it.startsWith("torture-")
                }
            } else {
                selection.split(',').map { it.trim() }
            }
        passed = 0
        failed = 0
        scope.launch {
            log("START ${names.joinToString(",")} on API ${android.os.Build.VERSION.SDK_INT} ${android.os.Build.MODEL}")
            for (name in names) {
                val suite = suites[name]
                if (suite == null) {
                    record(name, false, "unknown suite")
                    continue
                }
                val result = runCatching { withContext(Dispatchers.IO) { suite() } }
                result
                    .onSuccess { record(name, true, it) }
                    .onFailure {
                        val kind = (it as? SecureStorageException)?.error?.let { error -> "[$error] " } ?: ""
                        record(name, false, "$kind${it::class.simpleName}: ${it.message}")
                    }
            }
            log("DONE pass=$passed fail=$failed")
        }
    }

    private fun record(
        suite: String,
        ok: Boolean,
        detail: String,
    ) {
        if (ok) passed++ else failed++
        log("RESULT $suite ${if (ok) "PASS" else "FAIL"} $detail")
    }

    private fun log(line: String) {
        Log.i(TAG, line)
        output.append(line + "\n")
    }

    // --- Suites. Each returns a summary, and throws (check/error) on the first broken expectation.

    /**
     * Diagnostic, always passes: whether this device can create and use a Keystore key with
     * `setUnlockedDeviceRequired(true)`, which the library no longer requests before Android 15.
     * On Android 12–14 without a secure lock screen, Google documents that it cannot.
     */
    @Suppress("RedundantSuspendModifier") // a suite like the others
    private suspend fun unlockedRequiredProbe(): String {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.P) return "API < 28: flag unavailable"
        val alias = "probe.unlocked-required"
        val outcome =
            runCatching {
                val spec =
                    android.security.keystore.KeyGenParameterSpec
                        .Builder(
                            alias,
                            android.security.keystore.KeyProperties.PURPOSE_ENCRYPT or
                                android.security.keystore.KeyProperties.PURPOSE_DECRYPT,
                        ).setBlockModes(android.security.keystore.KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(android.security.keystore.KeyProperties.ENCRYPTION_PADDING_NONE)
                        .setUnlockedDeviceRequired(true)
                        .build()
                val generator = javax.crypto.KeyGenerator.getInstance("AES", "AndroidKeyStore")
                generator.init(spec)
                val key = generator.generateKey()
                val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, key)
                val sealed = cipher.doFinal(byteArrayOf(1, 2, 3))
                cipher.init(javax.crypto.Cipher.DECRYPT_MODE, key, javax.crypto.spec.GCMParameterSpec(128, cipher.iv))
                cipher.doFinal(sealed)
                "works"
            }.getOrElse { "FAILS (${it::class.simpleName}: ${it.message})" }
        runCatching { keyStore().deleteEntry(alias) }
        val secure = (getSystemService(KEYGUARD_SERVICE) as android.app.KeyguardManager).isDeviceSecure
        return "setUnlockedDeviceRequired key $outcome (secure lock screen: $secure)"
    }

    private suspend fun availability(): String {
        val availability = SecureStorage.availability()
        check(SecureStorage.backend == SecureStorageBackend.AndroidKeystore) { "backend ${SecureStorage.backend}" }
        check(availability.isAvailable) { "unavailable: $availability" }
        return "AndroidKeystore available"
    }

    private suspend fun roundTrip(): String {
        val store = SecretStore(SERVICE)
        store.delete("token")
        check(store.getString("token") == null) { "fresh account not empty" }
        store.setString("token", "première")
        check(store.getString("token") == "première") { "first value" }
        store.setString("token", "seconde")
        check(store.getString("token") == "seconde") { "overwrite" }
        check(store.contains("token")) { "contains" }
        check(store.delete("token")) { "delete existing" }
        check(!store.delete("token")) { "delete missing" }
        check(store.getString("token") == null) { "deleted still reads" }
        return "set, get, overwrite, delete, missing → null"
    }

    /** The default (WhenUnlocked) included: on Android 12–14 without a lock screen it used to fail. */
    private suspend fun accessibilities(): String {
        val locked = (getSystemService(KEYGUARD_SERVICE) as android.app.KeyguardManager).isDeviceSecure
        for (accessibility in SecretAccessibility.entries) {
            val store = SecretStore(SERVICE, SecretStoreOptions(accessibility))
            store.setString("accessibility-$accessibility", accessibility.name)
            check(store.getString("accessibility-$accessibility") == accessibility.name) { "$accessibility round trip" }
            check(store.delete("accessibility-$accessibility")) { "$accessibility delete" }
        }
        return "all ${SecretAccessibility.entries.size} levels (secure lock screen: $locked)"
    }

    private suspend fun edgeCases(): String {
        val store = SecretStore(SERVICE)
        store.set("empty", ByteArray(0))
        check(store.get("empty")?.size == 0) { "empty secret" }
        val large = ByteArray(1_000_000) { (it * 7).toByte() }
        store.set("large", large)
        check(store.get("large").contentEquals(large)) { "1 MB secret" }
        val names = listOf("compte-é-日本語-🔑", "a/b/../c", ".", "x".repeat(2_000))
        for (name in names) {
            store.setString(name, name.reversed())
            check(store.getString(name) == name.reversed()) { "account '$name'" }
            store.delete(name)
        }
        store.delete("empty")
        store.delete("large")
        return "empty, 1 MB, unicode, path-like and 2000-char account names"
    }

    private suspend fun concurrency(): String {
        val store = SecretStore(SERVICE)
        val count = 40
        kotlinx.coroutines.coroutineScope {
            (0 until count)
                .map { i ->
                    async(Dispatchers.Default) { store.setString("parallel-$i", "value-$i") }
                }.awaitAll()
            val values =
                (0 until count)
                    .map { i ->
                        async(Dispatchers.Default) { store.getString("parallel-$i") }
                    }.awaitAll()
            values.forEachIndexed { i, value -> check(value == "value-$i") { "parallel-$i read $value" } }
            (0 until count).map { i -> async(Dispatchers.Default) { store.delete("parallel-$i") } }.awaitAll()
        }
        return "$count parallel writes, reads and deletes"
    }

    private suspend fun filesOnDisk(): String {
        val marker = "plaintext-marker-${System.nanoTime()}"
        val store = SecretStore(SERVICE)
        store.setString("marker", marker)
        val root = File(noBackupFilesDir, "nucleus-secure-storage")
        val files = root.walkTopDown().filter { it.isFile && !it.name.endsWith(".lock") }.toList()
        check(files.isNotEmpty()) { "no file under $root" }
        val leaking = files.filter { String(it.readBytes(), Charsets.ISO_8859_1).contains(marker) }
        check(leaking.isEmpty()) { "plaintext in $leaking" }
        val outsideNoBackup =
            filesDir
                .walkTopDown()
                .filter {
                    it.isFile &&
                        it.path.contains(
                            "nucleus-secure-storage",
                        )
                }.toList()
        check(outsideNoBackup.isEmpty()) { "secrets outside noBackupFilesDir: $outsideNoBackup" }
        store.delete("marker")
        return "${files.size} sealed files in noBackupFilesDir, no plaintext"
    }

    private suspend fun safeStorage(): String {
        val safe = SafeStorage(SERVICE, keyName = "suite-${System.nanoTime()}")
        check(safe.isEncryptionAvailable()) { "not available" }
        val large = ByteArray(256 * 1024) { (it * 13).toByte() }
        val sealed = safe.encrypt(large)
        check(safe.decrypt(sealed).contentEquals(large)) { "256 KB round trip" }
        val tampered = sealed.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 1).toByte() }
        expectError(SecureStorageError.Corrupted, "tampered") { safe.decrypt(tampered) }
        val bound = safe.encryptString("user 1", "profile:1".encodeToByteArray())
        check(safe.decryptString(bound, "profile:1".encodeToByteArray()) == "user 1") { "bound round trip" }
        expectError(SecureStorageError.Corrupted, "other associated data") {
            safe.decrypt(bound, "profile:2".encodeToByteArray())
        }
        check(safe.deleteKey()) { "deleteKey found nothing" }
        expectError(SecureStorageError.KeyChanged, "after deleteKey") { safe.decrypt(sealed) }
        safe.encrypt(ByteArray(1)) // a new key
        expectError(SecureStorageError.KeyChanged, "after a new key") { safe.decrypt(sealed) }
        safe.deleteKey()
        return "256 KB round trip, tamper and other associated data → Corrupted, deleteKey and new key → KeyChanged"
    }

    /** `clear` deletes every secret and SafeStorage key of one service, no other service's. */
    private suspend fun clear(): String {
        val cleared = SecretStore("$SERVICE.clear")
        val other = SecretStore("$SERVICE.clear.other")
        cleared.setString("a", "1")
        cleared.setString("b", "2")
        other.setString("a", "kept")
        val safe = SafeStorage("$SERVICE.clear", keyName = "clear-key")
        val sealed = safe.encryptString("x")
        val otherSafe = SafeStorage("$SERVICE.clear.other", keyName = "clear-key")
        val otherSealed = otherSafe.encryptString("y")

        cleared.clear()
        check(cleared.getString("a") == null && cleared.getString("b") == null) { "secrets survived clear" }
        expectError(SecureStorageError.KeyChanged, "SafeStorage after clear") { safe.decrypt(sealed) }
        check(other.getString("a") == "kept") { "clear touched another service" }
        check(otherSafe.decryptString(otherSealed) == "y") { "clear touched another service's SafeStorage key" }
        cleared.clear() // nothing left: not an error
        other.clear()
        return "one service's secrets and SafeStorage keys deleted, the other service intact"
    }

    /** The Keystore loses the key (lock screen removed on some devices, restore elsewhere). */
    private suspend fun keyLost(): String {
        val store = SecretStore(SERVICE)
        store.setString("survivor", "before")
        keyStore().deleteEntry("nucleus.secure-storage.${SecretStoreOptions().accessibility}")
        expectError(SecureStorageError.KeyChanged, "read after the key was lost") { store.getString("survivor") }
        check(store.delete("survivor")) { "delete after loss" }
        store.setString("survivor", "after")
        check(store.getString("survivor") == "after") { "store again under a new key" }
        store.delete("survivor")
        return "lost key → KeyChanged, delete and store again work"
    }

    /**
     * Three processes create the same SafeStorage key and SecretStore key at the same instant.
     * Everything each of them sealed must still open afterwards.
     */
    private suspend fun multiProcessRace(): String {
        val rounds = 4
        val lost = mutableListOf<String>()
        repeat(rounds) { index ->
            val round = "${System.currentTimeMillis()}-$index"
            keyStore().deleteEntry("nucleus.secure-storage.${RACE_OPTIONS.accessibility}")
            val directory = File(filesDir, "race/$round")
            RaceService.start(this, round, goAt = System.currentTimeMillis() + RACE_START_DELAY_MILLIS)
            val deadline = System.currentTimeMillis() + RACE_TIMEOUT_MILLIS
            while (System.currentTimeMillis() < deadline &&
                (directory.list()?.size ?: 0) < RaceService.services.size
            ) {
                delay(100)
            }
            directory.listFiles()?.filter { it.name.endsWith(".error") }?.forEach {
                lost +=
                    "round $index ${it.name}: ${it.readText()}"
            }
            val safe = SafeStorage(SERVICE, keyName = "race-$round")
            val store = SecretStore(SERVICE, RACE_OPTIONS)
            for (racer in 1..RaceService.services.size) {
                val file = File(directory, "$racer")
                if (!file.exists()) {
                    if (!File(directory, "$racer.error").exists()) lost += "round $index racer $racer: no result"
                    continue
                }
                val opened = runCatching { safe.decryptString(file.readBytes()) }
                if (opened.getOrNull() != "racer-$racer") lost += "round $index racer $racer SafeStorage: $opened"
                val read = runCatching { store.getString("race-$round-$racer") }
                if (read.getOrNull() != "racer-$racer") lost += "round $index racer $racer SecretStore: $read"
                store.delete("race-$round-$racer")
            }
            safe.deleteKey()
            directory.deleteRecursively()
        }
        check(lost.isEmpty()) { lost.joinToString("; ") }
        return "$rounds rounds × ${RaceService.services.size} processes, nothing lost"
    }

    private suspend fun persistWrite(): String {
        val value = "persisted-${System.currentTimeMillis()}"
        SecretStore(SERVICE).setString("persist", value)
        File(filesDir, "persist.expected").writeText(value)
        File(filesDir, "persist.sealed").writeBytes(SafeStorage(SERVICE, keyName = "persist").encryptString(value))
        return value
    }

    private suspend fun persistRead(): String {
        val expected = File(filesDir, "persist.expected").readText()
        val read = SecretStore(SERVICE).getString("persist")
        check(read == expected) { "SecretStore read $read, expected $expected" }
        val opened =
            SafeStorage(
                SERVICE,
                keyName = "persist",
            ).decryptString(File(filesDir, "persist.sealed").readBytes())
        check(opened == expected) { "SafeStorage read $opened, expected $expected" }
        SecretStore(SERVICE).delete("persist")
        SafeStorage(SERVICE, keyName = "persist").deleteKey()
        return "read back after the process was killed: $expected"
    }

    /** Run unlocked: one secret per accessibility the locked device is then asked for. */
    private suspend fun lockedPrepare(): String {
        SecretStore(
            SERVICE,
            SecretStoreOptions(SecretAccessibility.WhenUnlocked),
        ).setString("locked-when", "when-unlocked")
        SecretStore(
            SERVICE,
            SecretStoreOptions(SecretAccessibility.AfterFirstUnlock),
        ).setString("locked-after", "after-first-unlock")
        return "stored"
    }

    /**
     * Run while the device is locked (secure lock screen): AfterFirstUnlock stays readable;
     * WhenUnlocked is refused from Android 15, where the library binds it to the unlocked state,
     * and readable before (where that binding is broken, so the library does not ask for it).
     */
    private suspend fun lockedRead(): String {
        val keyguard = getSystemService(KEYGUARD_SERVICE) as android.app.KeyguardManager
        check(
            keyguard.isDeviceSecure && keyguard.isDeviceLocked,
        ) { "the device is not locked behind a secure lock screen" }
        val after = SecretStore(SERVICE, SecretStoreOptions(SecretAccessibility.AfterFirstUnlock))
        check(after.getString("locked-after") == "after-first-unlock") { "AfterFirstUnlock unreadable while locked" }
        val whenUnlocked = SecretStore(SERVICE, SecretStoreOptions(SecretAccessibility.WhenUnlocked))
        val bound = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.VANILLA_ICE_CREAM
        if (bound) {
            expectError(
                SecureStorageError.Unavailable,
                "WhenUnlocked while locked",
            ) { whenUnlocked.getString("locked-when") }
        } else {
            check(
                whenUnlocked.getString("locked-when") == "when-unlocked",
            ) { "WhenUnlocked unreadable before Android 15" }
        }
        after.delete("locked-after")
        whenUnlocked.delete("locked-when")
        val whenUnlockedOutcome = if (bound) "refused (Unavailable)" else "readable (not bound before 15)"
        return "AfterFirstUnlock readable, WhenUnlocked $whenUnlockedOutcome"
    }

    /**
     * The shared seeded fuzz ([SecureStorageTorture.fuzz]) on Android: every accessibility level,
     * hostile names, boundary and 1 MB values, clears, SafeStorage tampering.
     */
    private suspend fun tortureFuzz(): String {
        val services = listOf("torture.fuzz.a", "torture fuzz/b@é", "🔑.torture.c")
        val outcome =
            SecureStorageTorture.fuzz(
                tortureSeed,
                tortureSteps,
                services,
                accessibilities = SecretAccessibility.entries,
            )
        // What the model ends with, read back by a fresh SecretStore: the files and keys on disk.
        val lost = mutableListOf<String>()
        for ((service, secrets) in outcome.model) {
            for ((account, value) in secrets) {
                if (!SecretStore(service).get(account).contentEquals(value)) {
                    lost +=
                        "${SecureStorageTorture.show(service)}/${SecureStorageTorture.show(account)}"
                }
            }
        }
        services.forEach { SecretStore(it).clear() }
        check(outcome.failures.isEmpty() && lost.isEmpty()) {
            "seed=$tortureSeed: ${outcome.failures.take(10)} lost=${lost.take(10)}"
        }
        return "seed=$tortureSeed ${outcome.operations} operations, model and disk agree"
    }

    private suspend fun tortureStorm(): String {
        val failures =
            SecureStorageTorture.storm(
                tortureSeed,
                workers = 16,
                operations = tortureSteps / 5,
                service = "torture.storm",
            )
        check(failures.isEmpty()) { "seed=$tortureSeed: ${failures.take(10)}" }
        return "seed=$tortureSeed 16 workers × ${tortureSteps / 5} operations"
    }

    /** Starts [WriterService] in its own process; the driver kills it with `kill -9`. */
    private suspend fun tortureKillStart(): String {
        File(filesDir, WriterService.LOG).delete()
        startService(android.content.Intent(this, WriterService::class.java))
        val log = File(filesDir, WriterService.LOG)
        val deadline = System.currentTimeMillis() + 30_000
        while (System.currentTimeMillis() < deadline && !(log.exists() && log.readText().contains("DONE"))) delay(20)
        check(log.exists() && log.readText().contains("DONE")) { "the writer never wrote" }
        return "writer running"
    }

    /**
     * SIGKILLs the `:writer` process (`Process.killProcess`: same uid, no root needed) and waits
     * until it is gone.
     */
    private suspend fun tortureKillNow(): String {
        val manager = getSystemService(ACTIVITY_SERVICE) as android.app.ActivityManager

        fun writerPid() = manager.runningAppProcesses?.firstOrNull { it.processName == "$packageName:writer" }?.pid
        val pid = writerPid() ?: error("no writer process")
        android.os.Process.killProcess(pid)
        val deadline = System.currentTimeMillis() + 10_000
        while (File("/proc/$pid").exists() && System.currentTimeMillis() < deadline) delay(10)
        check(!File("/proc/$pid").exists()) { "the writer survived SIGKILL" }
        return "killed $pid"
    }

    /**
     * After the writer was killed mid-write: the secret holds the last value written or the one in
     * flight, whole; no temporary file was left behind; the next write works.
     */
    private suspend fun tortureKillCheck(): String {
        val lines = File(filesDir, WriterService.LOG).readLines()
        val done = lines.lastOrNull { it.startsWith("DONE ") }?.substringAfter(' ')
        val attempted = lines.lastOrNull { it.startsWith("ATTEMPT ") }?.substringAfter(' ')
        val store = SecretStore(WriterService.SERVICE)
        val value = store.getString(WriterService.ACCOUNT)
        check(value == "v$done" || value == "v$attempted") { "holds $value after DONE $done / ATTEMPT $attempted" }
        val leftovers =
            File(noBackupFilesDir, "nucleus-secure-storage")
                .walkTopDown()
                .filter {
                    it.isFile &&
                        it.name.endsWith(".tmp")
                }.toList()
        check(leftovers.isEmpty()) { "temporary files left by the killed writer: ${leftovers.map { it.name }}" }
        store.setString(WriterService.ACCOUNT, "after")
        check(store.getString(WriterService.ACCOUNT) == "after") { "the next write" }
        return "holds $value (DONE $done, ATTEMPT $attempted), no leftovers"
    }

    private suspend fun expectError(
        error: SecureStorageError,
        what: String,
        block: suspend () -> Unit,
    ) {
        val thrown =
            try {
                block()
                null
            } catch (e: SecureStorageException) {
                e
            }
        check(
            thrown?.error == error,
        ) { "$what: expected $error, got ${thrown?.error ?: "no error"} (${thrown?.message})" }
    }

    private fun keyStore(): KeyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    private companion object {
        const val RACE_START_DELAY_MILLIS = 2_500L
        const val RACE_TIMEOUT_MILLIS = 30_000L
    }
}
