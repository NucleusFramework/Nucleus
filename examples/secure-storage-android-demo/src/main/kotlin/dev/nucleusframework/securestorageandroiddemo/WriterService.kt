package dev.nucleusframework.securestorageandroiddemo

import android.app.Service
import android.content.Intent
import android.os.IBinder
import dev.nucleusframework.securestorage.SecretStore
import dev.nucleusframework.securestorage.SecureStorage
import dev.nucleusframework.securestorage.initialize
import kotlinx.coroutines.runBlocking
import java.io.File
import java.io.FileOutputStream
import kotlin.concurrent.thread

/**
 * The victim of the `kill -9` torture, in a process of its own (`:writer`): sets `v1`, `v2`, …
 * forever on one account, logging `ATTEMPT n` before each write and `DONE n` after to
 * `filesDir/writer.log`, until the driver kills the process. The `kill-writer-check` suite then
 * reads what survived.
 */
class WriterService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        SecureStorage.initialize(this)
        thread(name = "torture-writer") {
            FileOutputStream(File(filesDir, LOG), true).bufferedWriter().use { log ->
                val store = SecretStore(SERVICE)
                var n = 0L
                runBlocking {
                    while (true) {
                        n++
                        log.write("ATTEMPT $n\n")
                        log.flush()
                        store.setString(ACCOUNT, "v$n")
                        log.write("DONE $n\n")
                        log.flush()
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    companion object {
        const val SERVICE = "dev.nucleusframework.securestorage.torture.kill"
        const val ACCOUNT = "counter"
        const val LOG = "writer.log"
    }
}
