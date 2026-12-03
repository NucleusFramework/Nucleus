package dev.nucleusframework.securestorage

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.channels.FileLock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * A lock shared by the processes of the app (`android:process` services and the like): an
 * exclusive file lock on `<directory>/<sha256(name)>.lock`, taken behind an in-process lock per
 * name (a JVM may hold a file lock only once). The OS releases it if the process dies. Without a
 * directory (the provider has not run) only this process is excluded.
 *
 * The desktop counterpart is jvmMain's `ProcessFileLock`. Android also has a blocking form,
 * because the Keystore calls it guards are blocking.
 */
internal object ProcessFileLock {
    private const val TAG = "NucleusSecureStorage"
    private val threadLocks = ConcurrentHashMap<String, ReentrantLock>()
    private val coroutineLocks = ConcurrentHashMap<String, Mutex>()

    fun <T> withLockBlocking(
        directory: File?,
        name: String,
        block: () -> T,
    ): T =
        threadLocks.getOrPut(name) { ReentrantLock() }.withLock {
            val fileLock = directory?.let { acquire(it, name) }
            try {
                block()
            } finally {
                fileLock?.let(::release)
            }
        }

    suspend fun <T> withLock(
        directory: File?,
        name: String,
        block: suspend () -> T,
    ): T =
        coroutineLocks.getOrPut(name) { Mutex() }.withLock {
            val fileLock = directory?.let { withContext(Dispatchers.IO) { acquire(it, name) } }
            try {
                block()
            } finally {
                fileLock?.let { withContext(NonCancellable + Dispatchers.IO) { release(it) } }
            }
        }

    private fun acquire(
        directory: File,
        name: String,
    ): FileLock? =
        try {
            directory.mkdirs()
            val channel = RandomAccessFile(File(directory, "${sha256Hex(name)}.lock"), "rw").channel
            try {
                channel.lock()
            } catch (e: IOException) {
                channel.close()
                throw e
            }
        } catch (e: IOException) {
            Log.w(TAG, "No cross-process lock in $directory; other processes are not excluded", e)
            null
        }

    private fun release(lock: FileLock) {
        lock.release()
        lock.channel().close()
    }
}

/** Where the cross-process locks live; `null` before the provider ran. */
internal fun androidLockDirectory(): File? =
    AndroidSecureStorageContext.application?.let { File(it.noBackupFilesDir, "nucleus-secure-storage/locks") }

internal actual suspend fun <T> withKeyCreationLock(
    name: String,
    block: suspend () -> T,
): T = ProcessFileLock.withLock(androidLockDirectory(), name, block)
