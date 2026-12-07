package dev.nucleusframework.securestorage

import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.OverlappingFileLockException

/**
 * Atomic, crash-safe writes of one sealed secret file, shared by the Flatpak store (desktop) and
 * Android (`src/jvmShared`, java.io only: java.nio.file needs Android 8).
 *
 * The content goes to a temporary file in the same directory, flushed to disk, then renamed over
 * the target: readers see the old file or the new one, never half of one. A process killed
 * between the two leaves its temporary behind, and the torture suite saw them pile up (one per
 * SIGKILL). So the writer holds an exclusive lock on its temporary until the rename, and every
 * write sweeps the directory: a temporary whose lock can be taken belongs to a dead process (the
 * kernel releases a dead process's locks) and goes. A grace period keeps a temporary that was
 * just created, before its writer took the lock.
 *
 * Opening and replacing go through [SecretFiles], which each JVM provides: Windows needs a
 * channel that allows a rename while open, a move that replaces the target, and the lock released
 * before the rename (a byte-range lock there blocks every other reader of the renamed file).
 */
internal object AtomicSecretFile {
    private const val PREFIX = ".secret-"
    private const val SUFFIX = ".tmp"
    private const val GRACE_MILLIS = 2_000L

    /**
     * Replaces [target] with [content]. [ownerOnly] restricts the file to the owner (`0600`)
     * before anything is written to it.
     */
    fun write(
        target: File,
        content: ByteArray,
        ownerOnly: Boolean,
    ) {
        val directory = target.parentFile ?: throw IOException("No directory for $target")
        sweep(directory)
        val temporary = File.createTempFile(PREFIX, SUFFIX, directory)
        try {
            if (ownerOnly) restrictToOwner(temporary)
            SecretFiles.openChannel(temporary).use { channel ->
                channel.lock().use { lock ->
                    val buffer = ByteBuffer.wrap(content)
                    while (buffer.hasRemaining()) channel.write(buffer)
                    channel.force(true)
                    if (SecretFiles.locksBlockReaders) lock.release()
                    SecretFiles.replace(temporary, target)
                }
            }
        } finally {
            temporary.delete()
        }
    }

    /** Deletes the temporaries of dead writers in [directory]. */
    fun sweep(directory: File) {
        val now = System.currentTimeMillis()
        val stale =
            directory.listFiles { file ->
                file.name.startsWith(PREFIX) && file.name.endsWith(SUFFIX) && now - file.lastModified() > GRACE_MILLIS
            } ?: return
        for (file in stale) {
            // A writer killed inside restrictToOwner leaves a file nobody may open (mode 0000):
            // past the grace period no writer is still restricting it, so give the owner its
            // rights back and look again (the torture suite left 3 of them in 10 rounds).
            if (!sweepOne(file) && file.exists() && !file.canWrite()) {
                file.setReadable(true, true)
                file.setWritable(true, true)
                sweepOne(file)
            }
        }
    }

    /** Deletes [file] if no writer holds its lock; false when it could not be opened. */
    private fun sweepOne(file: File): Boolean =
        try {
            SecretFiles.openChannel(file).use { channel ->
                // Taken: its writer is gone. Not taken (null): a writer still holds it.
                channel.tryLock()?.use { file.delete() }
            }
            true
        } catch (_: OverlappingFileLockException) {
            // This process holds it: a write in progress here.
            true
        } catch (_: IOException) {
            // Vanished meanwhile, or not openable (see sweep).
            false
        }

    private fun restrictToOwner(file: File) {
        file.setReadable(false, false)
        file.setWritable(false, false)
        file.setExecutable(false, false)
        file.setReadable(true, true)
        file.setWritable(true, true)
    }
}
