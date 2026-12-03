package dev.nucleusframework.securestorageandroiddemo

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.util.Log
import dev.nucleusframework.securestorage.SafeStorage
import dev.nucleusframework.securestorage.SecretAccessibility
import dev.nucleusframework.securestorage.SecretStore
import dev.nucleusframework.securestorage.SecretStoreOptions
import dev.nucleusframework.securestorage.SecureStorage
import dev.nucleusframework.securestorage.initialize
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.concurrent.thread

/**
 * One racer of the multi-process suite, in a process of its own. At the agreed instant it
 * creates (if nobody did yet) the SafeStorage key and the SecretStore key of a fresh round, then
 * writes what it sealed where the activity reads it: `filesDir/race/<round>/<racer>`.
 */
abstract class RaceService : Service() {
    abstract val racer: Int

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        // The provider only runs in the main process.
        SecureStorage.initialize(this)
        val round = intent?.getStringExtra(EXTRA_ROUND) ?: return START_NOT_STICKY
        val goAt = intent.getLongExtra(EXTRA_GO_AT, 0L)
        thread(name = "racer-$racer") {
            val result =
                runCatching {
                    while (System.currentTimeMillis() < goAt) Thread.sleep(1)
                    runBlocking {
                        val sealed = SafeStorage(SERVICE, keyName = "race-$round").encryptString("racer-$racer")
                        SecretStore(SERVICE, RACE_OPTIONS).setString("race-$round-$racer", "racer-$racer")
                        sealed
                    }
                }
            val directory = File(filesDir, "race/$round").apply { mkdirs() }
            result
                .onSuccess { File(directory, "$racer").writeBytes(it) }
                .onFailure {
                    Log.e(TAG, "racer $racer failed", it)
                    File(directory, "$racer.error").writeText(it.toString())
                }
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    companion object {
        const val TAG = "SecureStorageE2E"
        const val SERVICE = "dev.nucleusframework.securestorage.e2e"
        const val EXTRA_ROUND = "round"
        const val EXTRA_GO_AT = "goAt"

        /** The SecretStore race uses a Keystore key of its own, deleted before each round. */
        val RACE_OPTIONS = SecretStoreOptions(SecretAccessibility.AfterFirstUnlockThisDeviceOnly)

        val services = listOf(RaceService1::class.java, RaceService2::class.java, RaceService3::class.java)

        fun start(
            context: Context,
            round: String,
            goAt: Long,
        ) {
            services.forEach { service ->
                context.startService(Intent(context, service).putExtra(EXTRA_ROUND, round).putExtra(EXTRA_GO_AT, goAt))
            }
        }
    }
}

class RaceService1 : RaceService() {
    override val racer = 1
}

class RaceService2 : RaceService() {
    override val racer = 2
}

class RaceService3 : RaceService() {
    override val racer = 3
}
