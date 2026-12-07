package dev.nucleusframework.securestorage

import dev.nucleusframework.core.runtime.Platform
import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption

/**
 * The file primitives of [AtomicSecretFile] on desktop (java.nio.file).
 *
 * On Windows a java.nio channel is opened with `FILE_SHARE_DELETE`, so the file can be renamed
 * and deleted while open (a `RandomAccessFile` cannot), and an atomic move is `MoveFileEx` with
 * `MOVEFILE_REPLACE_EXISTING` (`File.renameTo` refuses an existing target there).
 */
internal object SecretFiles {
    /** 5 + 10 + … + 640 ms: about 1.3 s before giving up. */
    private const val REPLACE_ATTEMPTS = 8
    private const val REPLACE_FIRST_RETRY_MILLIS = 5L

    /** Windows byte-range locks are mandatory: a reader of a locked file fails. */
    val locksBlockReaders: Boolean = Platform.Current == Platform.Windows

    fun openChannel(file: File): FileChannel =
        FileChannel.open(file.toPath(), StandardOpenOption.READ, StandardOpenOption.WRITE)

    /**
     * Moves [source] over [target] atomically. `MoveFileEx` refuses to replace a file any other
     * handle has open, `FILE_SHARE_DELETE` or not (only a POSIX-semantics rename would): a reader
     * of this store holds it for one read, an antivirus or the indexer briefly, so the move is
     * retried with a backoff.
     */
    fun replace(
        source: File,
        target: File,
    ) {
        var delay = REPLACE_FIRST_RETRY_MILLIS
        for (attempt in 1..REPLACE_ATTEMPTS) {
            try {
                Files.move(source.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
                return
            } catch (e: AccessDeniedException) {
                if (attempt == REPLACE_ATTEMPTS) throw IOException("Cannot replace ${target.name}", e)
                Thread.sleep(delay)
                delay *= 2
            }
        }
    }
}
