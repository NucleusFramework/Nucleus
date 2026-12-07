package dev.nucleusframework.securestorage

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.channels.FileChannel

/** The file primitives of [AtomicSecretFile] on Android (java.io: java.nio.file needs API 26). */
internal object SecretFiles {
    /** POSIX locks are advisory: readers are never blocked. */
    val locksBlockReaders: Boolean
        get() = false

    fun openChannel(file: File): FileChannel = RandomAccessFile(file, "rw").channel

    /** `rename(2)` replaces the target atomically. */
    fun replace(
        source: File,
        target: File,
    ) {
        if (!source.renameTo(target)) throw IOException("Cannot replace ${target.name}")
    }
}
