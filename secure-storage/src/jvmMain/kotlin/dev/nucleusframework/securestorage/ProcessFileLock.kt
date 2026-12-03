package dev.nucleusframework.securestorage

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.ConcurrentHashMap
import java.util.logging.Level
import java.util.logging.Logger

/**
 * A lock shared by the processes of one user: an exclusive `FileChannel` lock on
 * `<directory>/<sha256(name)>.lock`, taken behind an in-process [Mutex] per name (a JVM may hold a
 * file lock only once, and two coroutines of one process must queue too). Released with the
 * channel; the OS releases it if the process dies.
 *
 * A directory that cannot be written degrades to the in-process lock with a warning: other
 * processes are then not excluded, which is what the code did before the lock existed.
 */
internal object ProcessFileLock {
    private val logger = Logger.getLogger(ProcessFileLock::class.java.name)
    private val mutexes = ConcurrentHashMap<String, Mutex>()

    suspend fun <T> withLock(
        directory: Path,
        name: String,
        block: suspend () -> T,
    ): T =
        mutexes.computeIfAbsent(name) { Mutex() }.withLock {
            val channel = withContext(Dispatchers.IO) { acquire(directory, name) }
            try {
                block()
            } finally {
                if (channel != null) withContext(NonCancellable + Dispatchers.IO) { channel.close() }
            }
        }

    /** Opens and locks the file, blocking until no other process holds it. */
    private fun acquire(
        directory: Path,
        name: String,
    ): FileChannel? =
        try {
            Files.createDirectories(directory)
            val channel =
                FileChannel.open(
                    directory.resolve("${sha256Hex(name)}.lock"),
                    StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE,
                )
            try {
                channel.lock()
                channel
            } catch (e: IOException) {
                channel.close()
                throw e
            }
        } catch (e: IOException) {
            logger.log(Level.WARNING, "No cross-process lock in $directory; other processes are not excluded", e)
            null
        }
}
