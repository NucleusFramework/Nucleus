package dev.nucleusframework.securestorage

import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AtomicSecretFileTest {
    private val directory: File = Files.createTempDirectory("nucleus-atomic-secret-file").toFile()

    @AfterTest
    fun cleanUp() {
        directory.walkBottomUp().forEach {
            it.setReadable(true, true)
            it.setWritable(true, true)
            it.delete()
        }
    }

    @Test
    fun writeReplacesTheTargetAndLeavesNoTemporary() {
        val target = File(directory, "secret")
        AtomicSecretFile.write(target, byteArrayOf(1, 2, 3), ownerOnly = true)
        AtomicSecretFile.write(target, byteArrayOf(4), ownerOnly = true)
        assertContentEquals(byteArrayOf(4), target.readBytes())
        assertEquals(listOf("secret"), directory.list()!!.toList())
    }

    @Test
    fun aStaleTemporaryIsSwept() {
        val stale = staleTemporary()
        AtomicSecretFile.sweep(directory)
        assertFalse(stale.exists())
    }

    /** A writer SIGKILLed inside restrictToOwner leaves a mode 0000 temporary. */
    @Test
    fun aStaleTemporaryNobodyMayOpenIsSweptToo() {
        val stale = staleTemporary()
        stale.setReadable(false, false)
        stale.setWritable(false, false)
        AtomicSecretFile.sweep(directory)
        assertFalse(stale.exists())
    }

    @Test
    fun aRecentTemporaryIsKept() {
        val recent = File.createTempFile(".secret-", ".tmp", directory)
        AtomicSecretFile.sweep(directory)
        assertTrue(recent.exists())
    }

    @Test
    fun aTemporaryWhoseWriterHoldsTheLockIsKept() {
        val held = staleTemporary()
        // Another process's lock: a child holding it would be closer, but a lock this JVM holds
        // through another channel is refused the same way (OverlappingFileLockException).
        RandomAccessFile(held, "rw").channel.use { channel ->
            channel.lock().use {
                AtomicSecretFile.sweep(directory)
                assertTrue(held.exists())
            }
        }
    }

    /**
     * Pins [SecretFiles.locksBlockReaders] to what this OS does: Windows byte-range locks make
     * another handle's read fail (so the writer must release before renaming the file into
     * place), POSIX locks are advisory.
     */
    @Test
    fun locksBlockReadersMatchesTheOs() {
        val file = File(directory, "locked").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val blocked =
            SecretFiles.openChannel(file).use { channel ->
                channel.lock().use {
                    try {
                        Files.readAllBytes(file.toPath())
                        false
                    } catch (_: java.io.IOException) {
                        true
                    }
                }
            }
        assertEquals(blocked, SecretFiles.locksBlockReaders)
    }

    /**
     * A reader holding the target for a while (Windows refuses to replace an open file): the
     * write waits for it instead of failing, and the reader keeps reading the old content.
     */
    @Test
    fun aReaderHoldingTheTargetDelaysTheReplaceWithoutFailingIt() {
        val target = File(directory, "secret")
        AtomicSecretFile.write(target, byteArrayOf(1), ownerOnly = true)
        val reader = Files.newInputStream(target.toPath())
        val closer =
            thread {
                Thread.sleep(200)
                reader.close()
            }
        AtomicSecretFile.write(target, byteArrayOf(2), ownerOnly = true)
        closer.join()
        assertContentEquals(byteArrayOf(2), target.readBytes())
    }

    private fun staleTemporary(): File =
        File.createTempFile(".secret-", ".tmp", directory).apply {
            writeBytes(byteArrayOf(9))
            setLastModified(System.currentTimeMillis() - 60_000)
        }
}
