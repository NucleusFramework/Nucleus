package dev.nucleusframework.cli.pipeline

import dev.nucleusframework.cli.core.CliLogger
import dev.nucleusframework.cli.core.HostArch
import dev.nucleusframework.cli.core.HostOs
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Strips native libraries (`.so`, `.dll`, `.dylib`, `.jnilib`) compiled for non-target OSes or
 * CPU architectures from dependency JARs using real ELF, PE, and Mach-O binary headers (parity
 * with `NativeLibArchDetector` + `CleanNativeLibsTransform`).
 */
internal object CleanNativeLibsProcessor {
    private val nativeExtensions = setOf("so", "dll", "dylib", "jnilib")
    private const val HEADER_READ_SIZE = 512

    /** Processes [jars] into [outputDir], stripping foreign binaries for [targetOs]/[targetArch]. */
    fun process(
        jars: List<File>,
        targetOs: HostOs,
        targetArch: HostArch,
        outputDir: File,
        logger: CliLogger,
    ): List<File> {
        outputDir.mkdirs()
        var strippedTotal = 0
        val out =
            jars.map { jar ->
                val toRemove = collectForeignEntries(jar, targetOs, targetArch)
                if (toRemove.isEmpty()) {
                    jar
                } else {
                    strippedTotal += toRemove.size
                    val cleaned = outputDir.resolve(jar.name)
                    copyJarWithout(jar, cleaned, toRemove)
                    cleaned
                }
            }
        if (strippedTotal > 0) {
            logger.info("Stripped $strippedTotal foreign native library entries across ${jars.size} JARs")
        }
        return out
    }

    /** Returns true when [entryName] refers to a native shared library file. */
    fun isNativeLibEntry(entryName: String): Boolean {
        val lower = entryName.lowercase(Locale.ROOT)
        val ext = lower.substringAfterLast('.', "")
        if (ext in nativeExtensions) return true
        return lower.contains(".so.")
    }

    private fun collectForeignEntries(
        jar: File,
        targetOs: HostOs,
        targetArch: HostArch,
    ): Set<String> {
        val remove = mutableSetOf<String>()
        ZipInputStream(BufferedInputStream(jar.inputStream())).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                if (!entry.isDirectory && isNativeLibEntry(entry.name)) {
                    val header = readHeader(zis)
                    val (detectedOs, detectedArch) = detectBinaryPlatform(entry.name, header)
                    val osMismatch = detectedOs != null && detectedOs != targetOs
                    val archMismatch = detectedArch != null && detectedArch != targetArch
                    if (osMismatch || archMismatch) {
                        remove += entry.name
                    }
                }
                entry = zis.nextEntry
            }
        }
        return remove
    }

    internal fun detectBinaryPlatform(
        entryName: String,
        header: ByteArray,
    ): Pair<HostOs?, HostArch?> =
        detectElf(header)
            ?: detectPe(header)
            ?: detectMachO(header)
            ?: detectByEntryName(entryName)

    private fun detectElf(header: ByteArray): Pair<HostOs?, HostArch?>? {
        val isElf =
            header.size >= ELF_MIN_HEADER &&
                header[0] == ELF_MAGIC_0 &&
                header[1] == 'E'.code.toByte() &&
                header[2] == 'L'.code.toByte() &&
                header[ELF_MAGIC_3_INDEX] == 'F'.code.toByte()
        if (!isElf) return null
        val machine = readLeUInt16(header, ELF_MACHINE_OFFSET)
        val arch =
            when (machine) {
                ELF_MACHINE_X86_64 -> HostArch.X64
                ELF_MACHINE_AARCH64 -> HostArch.Arm64
                else -> null
            }
        return HostOs.Linux to arch
    }

    private fun detectPe(header: ByteArray): Pair<HostOs?, HostArch?>? {
        if (header.size < PE_MIN_HEADER || header[0] != 'M'.code.toByte() || header[1] != 'Z'.code.toByte()) {
            return null
        }
        val peOffset = readLeInt(header, PE_POINTER_OFFSET)
        val hasPeSig =
            peOffset >= 0 &&
                peOffset + PE_MACHINE_END <= header.size &&
                header[peOffset] == 'P'.code.toByte() &&
                header[peOffset + 1] == 'E'.code.toByte()
        val arch =
            if (hasPeSig) {
                when (readLeUInt16(header, peOffset + PE_MACHINE_OFFSET)) {
                    PE_MACHINE_X64 -> HostArch.X64
                    PE_MACHINE_ARM64 -> HostArch.Arm64
                    else -> null
                }
            } else {
                null
            }
        return HostOs.Windows to arch
    }

    private fun detectMachO(header: ByteArray): Pair<HostOs?, HostArch?>? {
        if (header.size < MACHO_MIN_HEADER) return null
        val magic = readBeInt(header, 0)
        return when (magic) {
            MACHO_64_LE -> {
                val arch =
                    when (readLeInt(header, MACHO_CPUTYPE_OFFSET)) {
                        MACHO_CPU_X64 -> HostArch.X64
                        MACHO_CPU_ARM64 -> HostArch.Arm64
                        else -> null
                    }
                HostOs.MacOS to arch
            }
            MACHO_FAT_BE, MACHO_FAT_LE -> HostOs.MacOS to null
            else -> null
        }
    }

    private fun detectByEntryName(entryName: String): Pair<HostOs?, HostArch?> {
        val lower = entryName.lowercase(Locale.ROOT)
        val os =
            when {
                lower.endsWith(".dll") -> HostOs.Windows
                lower.endsWith(".dylib") || lower.endsWith(".jnilib") -> HostOs.MacOS
                lower.endsWith(".so") || lower.contains(".so.") -> HostOs.Linux
                else -> null
            }
        val arch =
            when {
                lower.contains("aarch64") || lower.contains("arm64") -> HostArch.Arm64
                lower.contains("x86_64") || lower.contains("amd64") || lower.contains("x64") -> HostArch.X64
                else -> null
            }
        return os to arch
    }

    private fun readHeader(zis: ZipInputStream): ByteArray {
        val buf = ByteArray(HEADER_READ_SIZE)
        var total = 0
        while (total < buf.size) {
            val n = zis.read(buf, total, buf.size - total)
            if (n < 0) break
            total += n
        }
        return if (total == buf.size) buf else buf.copyOf(total)
    }

    private fun copyJarWithout(
        source: File,
        target: File,
        entriesToRemove: Set<String>,
    ) {
        ZipInputStream(BufferedInputStream(source.inputStream())).use { zis ->
            ZipOutputStream(BufferedOutputStream(FileOutputStream(target))).use { zos ->
                copyFilteredEntries(zis, zos, entriesToRemove)
            }
        }
    }

    private fun copyFilteredEntries(
        zis: ZipInputStream,
        zos: ZipOutputStream,
        entriesToRemove: Set<String>,
    ) {
        var entry = zis.nextEntry
        while (entry != null) {
            if (entry.isDirectory || entry.name !in entriesToRemove) {
                zos.putNextEntry(ZipEntry(entry.name).apply { time = entry.time })
                if (!entry.isDirectory) zis.copyTo(zos)
                zos.closeEntry()
            }
            entry = zis.nextEntry
        }
    }

    private const val ELF_MIN_HEADER = 20
    private const val ELF_MAGIC_0: Byte = 0x7F
    private const val ELF_MAGIC_3_INDEX = 3
    private const val ELF_MACHINE_OFFSET = 18
    private const val ELF_MACHINE_X86_64 = 62
    private const val ELF_MACHINE_AARCH64 = 183
    private const val PE_MIN_HEADER = 64
    private const val PE_POINTER_OFFSET = 0x3C
    private const val PE_MACHINE_OFFSET = 4
    private const val PE_MACHINE_END = 6
    private const val PE_MACHINE_X64 = 0x8664
    private const val PE_MACHINE_ARM64 = 0xAA64
    private const val MACHO_MIN_HEADER = 8
    private const val MACHO_CPUTYPE_OFFSET = 4
    private const val MACHO_64_LE = 0xCFFAEDFE.toInt()
    private const val MACHO_FAT_BE = 0xCAFEBABE.toInt()
    private const val MACHO_FAT_LE = 0xBEBAFECA.toInt()
    private const val MACHO_CPU_X64 = 0x01000007
    private const val MACHO_CPU_ARM64 = 0x0100000C
}

private const val BYTE_MASK = 0xFF
private const val SHIFT_1_BYTE = 8
private const val SHIFT_2_BYTES = 16
private const val SHIFT_3_BYTES = 24
private const val OFFSET_3 = 3

private fun readLeUInt16(
    b: ByteArray,
    offset: Int,
): Int = (b[offset].toInt() and BYTE_MASK) or ((b[offset + 1].toInt() and BYTE_MASK) shl SHIFT_1_BYTE)

private fun readLeInt(
    b: ByteArray,
    offset: Int,
): Int =
    (b[offset].toInt() and BYTE_MASK) or
        ((b[offset + 1].toInt() and BYTE_MASK) shl SHIFT_1_BYTE) or
        ((b[offset + 2].toInt() and BYTE_MASK) shl SHIFT_2_BYTES) or
        ((b[offset + OFFSET_3].toInt() and BYTE_MASK) shl SHIFT_3_BYTES)

private fun readBeInt(
    b: ByteArray,
    offset: Int,
): Int =
    ((b[offset].toInt() and BYTE_MASK) shl SHIFT_3_BYTES) or
        ((b[offset + 1].toInt() and BYTE_MASK) shl SHIFT_2_BYTES) or
        ((b[offset + 2].toInt() and BYTE_MASK) shl SHIFT_1_BYTE) or
        (b[offset + OFFSET_3].toInt() and BYTE_MASK)
