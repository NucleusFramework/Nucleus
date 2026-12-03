package dev.nucleusframework.cli.core

import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale

/** Shared filesystem, hashing, and filename sanitization helpers for Nucleus CLI stages. */
internal object FileUtils {
    private const val HASH_BUFFER_SIZE = 8192

    /** Deletes [file] recursively, clearing read-only bits first (required on Windows). */
    fun deleteRecursivelySafe(file: File) {
        if (!file.exists() && !Files.isSymbolicLink(file.toPath())) return
        if (file.isDirectory && !Files.isSymbolicLink(file.toPath())) {
            file.listFiles()?.forEach { deleteRecursivelySafe(it) }
        }
        file.setWritable(true)
        Files.deleteIfExists(file.toPath())
    }

    /** Clears and recreates [dir]. */
    fun cleanDir(dir: File): File {
        deleteRecursivelySafe(dir)
        dir.mkdirs()
        return dir
    }

    /** Copies a directory tree preserving executable flags and symlinks. */
    fun copyTree(
        source: File,
        target: File,
    ) {
        val srcRoot = source.toPath()
        val dstRoot = target.toPath()
        Files.walk(srcRoot).use { stream ->
            stream.forEach { src ->
                val rel = srcRoot.relativize(src)
                val dst = dstRoot.resolve(rel)
                when {
                    Files.isSymbolicLink(src) -> {
                        dst.parent?.let { Files.createDirectories(it) }
                        Files.deleteIfExists(dst)
                        Files.createSymbolicLink(dst, Files.readSymbolicLink(src))
                    }
                    Files.isDirectory(src) -> Files.createDirectories(dst)
                    else -> {
                        dst.parent?.let { Files.createDirectories(it) }
                        Files.copy(
                            src,
                            dst,
                            StandardCopyOption.REPLACE_EXISTING,
                            StandardCopyOption.COPY_ATTRIBUTES,
                        )
                    }
                }
            }
        }
    }

    /** Returns a lowercase hex SHA-256 hash of [file]. */
    fun sha256Hex(file: File): String = file.inputStream().buffered().use { sha256Hex(it) }

    /** Returns a lowercase hex SHA-256 hash of [bytes]. */
    fun sha256Hex(bytes: ByteArray): String = toHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    /** Returns a lowercase hex SHA-256 hash of all remaining bytes in [input]. */
    fun sha256Hex(input: InputStream): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(HASH_BUFFER_SIZE)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            md.update(buf, 0, n)
        }
        return toHex(md.digest())
    }

    /** Returns a Base64-encoded SHA-512 digest of [file] (electron-builder update YML format). */
    fun sha512Base64(file: File): String {
        val md = MessageDigest.getInstance("SHA-512")
        file.inputStream().buffered().use { input ->
            val buf = ByteArray(HASH_BUFFER_SIZE)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return Base64.getEncoder().encodeToString(md.digest())
    }

    /** Returns a stable content-hashed JAR filename matching the plugin's `mangledName()`. */
    fun mangledJarName(jar: File): String {
        val hash = sha256Hex(jar).take(MANGLED_HASH_LEN)
        return "${jar.nameWithoutExtension}-$hash.${jar.extension}"
    }

    /** Sanitizes a product or executable name for safe filesystem paths. */
    fun sanitizeFileName(name: String): String =
        name.trim().replace(Regex("[^A-Za-z0-9._-]+"), "-").trim('-').ifEmpty { "app" }

    /** Normalizes a filesystem path to forward slashes for ZIP entries and config files. */
    fun normalizeSlashes(path: String): String = path.replace('\\', '/')

    /** Resolves [path] against [baseDir] unless it is already absolute. */
    fun resolvePath(
        baseDir: File,
        path: String,
    ): File {
        val file = File(path)
        return if (file.isAbsolute) file else baseDir.resolve(path).normalize()
    }

    private const val MANGLED_HASH_LEN = 12
}

private const val HEX_BYTE_MASK = 0xFF
private const val HEX_TWO_DIGIT_THRESHOLD = 0x10

private fun toHex(bytes: ByteArray): String =
    buildString(bytes.size * 2) {
        for (b in bytes) {
            val v = b.toInt() and HEX_BYTE_MASK
            if (v < HEX_TWO_DIGIT_THRESHOLD) append('0')
            append(Integer.toHexString(v).lowercase(Locale.ROOT))
        }
    }
