package dev.nucleusframework.desktop.application.internal

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Reads whether a Windows PE image (`.exe` / `.dll`) carries an embedded Authenticode signature,
 * i.e. whether its security data directory is non-empty — the same check `signtool verify` starts
 * from, without needing a Windows SDK. A catalog-signed file reads as unsigned, which is what a
 * repackaged app wants: the catalog does not travel with the file. [removeSignature] strips one.
 */
internal object PeSignature {
    private const val DOS_MAGIC = 0x5A4D // "MZ"
    private const val E_LFANEW_OFFSET = 0x3C
    private const val INT_SIZE = 4
    private const val SHORT_SIZE = 2
    private const val PE_SIGNATURE = 0x00004550 // "PE" followed by two NUL bytes
    private const val COFF_HEADER_SIZE = 20
    private const val PE32_MAGIC = 0x10B
    private const val PE32_PLUS_MAGIC = 0x20B
    private const val PE32_DATA_DIRECTORIES_OFFSET = 96
    private const val PE32_PLUS_DATA_DIRECTORIES_OFFSET = 112
    private const val SECURITY_DIRECTORY_INDEX = 4
    private const val DATA_DIRECTORY_SIZE = 8
    private const val CHECKSUM_OFFSET = 64 // CheckSum, same place in PE32 and PE32+
    private const val UNSIGNED_SHORT_MASK = 0xFFFF
    private const val UNSIGNED_INT_MASK = 0xFFFFFFFFL

    /** Whether [file] is a PE image without an embedded signature. Non-PE files return `false`. */
    fun isUnsignedPe(file: File): Boolean =
        RandomAccessFile(file, "r").use { raf -> raf.securityDirectory()?.size == 0L }

    /** Whether [bytes] hold a PE image without an embedded signature. Non-PE data returns `false`. */
    fun isUnsignedPe(bytes: ByteArray): Boolean =
        securityDirectory { offset, length ->
            val end = offset + length
            if (offset < 0 || end > bytes.size) null else bytes.copyOfRange(offset.toInt(), end.toInt())
        }?.size == 0L

    /**
     * Removes the embedded Authenticode signature of the PE image [file], if it has one: clears its
     * security data directory and, when the certificate table is what ends the file, drops it too.
     * Returns whether a signature was removed; non-PE and unsigned files are left untouched.
     *
     * For a launcher jpackage copied from a signed template (Microsoft's JDK signs
     * `jpackageapplauncher*.exe`): writing the icon and version resources grows `.rsrc` and moves
     * what follows, so the copied directory then points into the middle of the image. Such a file
     * is neither signed nor signable — `signtool` and SignPath refuse it as malformed.
     */
    fun removeSignature(file: File): Boolean {
        // Read-only first: an unsigned file is never opened for writing, so its attributes do not matter.
        val directory = RandomAccessFile(file, "r").use { it.securityDirectory() }
        if (directory == null || directory.size == 0L) return false
        check(file.canWrite() || file.setWritable(true)) { "Cannot make ${file.name} writable to remove its signature" }
        return RandomAccessFile(file, "rw").use { raf ->
            raf.seek(directory.entryOffset)
            raf.write(ByteArray(DATA_DIRECTORY_SIZE))
            // The PE checksum covers the certificate table; 0 means "not computed", which the loader
            // accepts for anything but drivers and which signtool recomputes when it signs.
            raf.seek(directory.checksumOffset)
            raf.write(ByteArray(INT_SIZE))
            if (directory.offset + directory.size == raf.length() && directory.offset > directory.entryOffset) {
                raf.setLength(directory.offset)
            }
            true
        }
    }

    /** Where a PE image's security data directory entry lives, and what it points at. */
    private class SecurityDirectory(
        val entryOffset: Long,
        val checksumOffset: Long,
        val offset: Long,
        val size: Long,
    )

    private fun RandomAccessFile.securityDirectory(): SecurityDirectory? =
        securityDirectory { offset, count ->
            if (offset < 0 || offset + count > length()) return@securityDirectory null
            ByteArray(count).also {
                seek(offset)
                readFully(it)
            }
        }

    /** The security data directory, or `null` when the data is not a PE image. */
    @Suppress("ReturnCount")
    private fun securityDirectory(read: (offset: Long, length: Int) -> ByteArray?): SecurityDirectory? {
        val dos = read(0, E_LFANEW_OFFSET + INT_SIZE)?.le() ?: return null
        if (dos.getShort(0).toInt() != DOS_MAGIC) return null
        val peOffset = dos.getInt(E_LFANEW_OFFSET).toLong() and UNSIGNED_INT_MASK
        val optionalHeader = peOffset + INT_SIZE + COFF_HEADER_SIZE
        val headers = read(peOffset, INT_SIZE + COFF_HEADER_SIZE + SHORT_SIZE)?.le() ?: return null
        if (headers.getInt(0) != PE_SIGNATURE) return null
        val directories =
            when (headers.getShort(INT_SIZE + COFF_HEADER_SIZE).toInt() and UNSIGNED_SHORT_MASK) {
                PE32_MAGIC -> optionalHeader + PE32_DATA_DIRECTORIES_OFFSET
                PE32_PLUS_MAGIC -> optionalHeader + PE32_PLUS_DATA_DIRECTORIES_OFFSET
                else -> return null
            }
        val checksum = optionalHeader + CHECKSUM_OFFSET
        val securityEntry = directories + SECURITY_DIRECTORY_INDEX * DATA_DIRECTORY_SIZE
        // NumberOfRvaAndSizes is the optional header field right before the data directories.
        val count = read(directories - INT_SIZE, INT_SIZE)?.le()?.getInt(0) ?: return null
        if (count <= SECURITY_DIRECTORY_INDEX) return SecurityDirectory(securityEntry, checksum, 0, 0)
        val entry = read(securityEntry, DATA_DIRECTORY_SIZE)?.le() ?: return null
        return SecurityDirectory(
            entryOffset = securityEntry,
            checksumOffset = checksum,
            // Unlike every other directory, the security one holds a file offset, not an RVA.
            offset = entry.getInt(0).toLong() and UNSIGNED_INT_MASK,
            size = entry.getInt(INT_SIZE).toLong() and UNSIGNED_INT_MASK,
        )
    }

    private fun ByteArray.le(): ByteBuffer = ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN)
}
