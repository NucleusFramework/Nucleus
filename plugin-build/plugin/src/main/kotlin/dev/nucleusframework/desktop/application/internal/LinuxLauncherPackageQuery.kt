package dev.nucleusframework.desktop.application.internal

import org.gradle.api.logging.Logger
import java.io.File

/**
 * Stops the jpackage Linux launcher from asking the package manager which package owns it.
 *
 * Before starting the JVM, a jpackage launcher runs `rpm --queryformat %{NAME} -qf <self>`, then
 * `dpkg -S <self>` (and `rpm -ql` / `dpkg -L <pkg>` when one answers), to find `libapplauncher.so`
 * and the `.cfg` in a package that splits the app image across the file system. `dpkg -S` reads
 * the whole dpkg database: about 90 ms on every launch of a Debian or Ubuntu desktop with ~3000
 * packages, installed or not, measured as 95–100 ms of time to first window. Nucleus never splits
 * the image (every format installs `bin/` and `lib/` side by side), so the launcher's own fallback,
 * the app-image layout, is always the right answer.
 *
 * The commands are string literals in `.rodata` of the launcher (`LinuxPackage.c`) and of
 * `libapplauncher.so` (the C++ side, which repeats the lookup on some builds), in one of three
 * shapes depending on the JDK build:
 * - `execvp` argument vectors (JDK 17.0.21, 25, 27, 28): blanking the first byte of the `rpm` and
 *   `dpkg` literals turns them into `""`; `execvp("")` fails with `ENOENT` without running
 *   anything.
 * - `popen` command lines (e.g. Zulu 21.0.11), whole in the launcher, or prefixes the C++ side
 *   appends the path to: the two owner queries are overwritten, at the same length, with the
 *   shell builtin `false`, which ignores its arguments and prints nothing.
 * Either way the lookup reports no owner and the launcher takes the app-image path. A file where
 * the literals are missing or not unique is left untouched.
 */
internal object LinuxLauncherPackageQuery {
    private const val SHELL_REPLACEMENT = "false"
    private const val ELF_MAGIC_BYTE: Byte = 0x7f
    private val ELF_MAGIC = byteArrayOf(ELF_MAGIC_BYTE, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte())

    private class Shape(
        val literals: List<String>,
        val shell: Boolean,
    )

    private val SHAPES =
        listOf(
            Shape(listOf("rpm", "dpkg"), shell = false),
            Shape(listOf("rpm --queryformat '%{NAME}' -qf '%s' 2>/dev/null", "dpkg -S '%s' 2>/dev/null"), shell = true),
            Shape(listOf("rpm --queryformat '%{NAME}' -qf", "dpkg -S"), shell = true),
        )

    /**
     * Patches every jpackage launcher in the `bin/` directory of the Linux app image under
     * [destinationDir] (an ELF file with a `lib/app/<name>.cfg`) and `lib/libapplauncher.so`.
     *
     * @return number of files patched
     */
    fun disableInLinuxAppImage(
        destinationDir: File,
        packageName: String,
        logger: Logger,
    ): Int {
        val appImageDir = PathingJarClasspath.resolveLinuxAppImageDir(destinationDir, packageName) ?: return 0
        val appDir = appImageDir.resolve("lib").resolve("app")
        val launchers =
            appImageDir
                .resolve("bin")
                .listFiles()
                .orEmpty()
                .filter { it.isFile && appDir.resolve("${it.name}.cfg").isFile }
                .sortedBy { it.name }
        val library = appImageDir.resolve("lib").resolve("libapplauncher.so").takeIf { it.isFile }
        var patched = 0
        for (file in launchers + listOfNotNull(library)) {
            val result = patch(file.readBytes())
            if (result == null) {
                logger.info("[launcher] ${file.name}: no package-manager lookup to disable")
                continue
            }
            val executable = file.canExecute()
            file.writeBytes(result)
            file.setExecutable(executable)
            patched++
            logger.info("[launcher] ${file.name}: disabled the rpm/dpkg owner lookup")
        }
        return patched
    }

    /**
     * [binary] with its package-owner queries disabled, or `null` when it is not an ELF file or
     * no shape is found with each literal exactly once (already patched, or another binary).
     */
    internal fun patch(binary: ByteArray): ByteArray? {
        if (binary.size < ELF_MAGIC.size || !binary.copyOfRange(0, ELF_MAGIC.size).contentEquals(ELF_MAGIC)) {
            return null
        }
        for (shape in SHAPES) {
            val offsets = uniqueOffsets(binary, shape.literals) ?: continue
            val result = binary.copyOf()
            offsets.zip(shape.literals).forEach { (offset, literal) ->
                if (shape.shell) {
                    SHELL_REPLACEMENT
                        .padEnd(literal.length)
                        .toByteArray(Charsets.US_ASCII)
                        .copyInto(result, destinationOffset = offset + 1)
                } else {
                    result[offset + 1] = 0
                }
            }
            return result
        }
        return null
    }

    /** Offset of the NUL before each NUL-delimited [literals] entry, or `null` unless each occurs once. */
    private fun uniqueOffsets(
        bytes: ByteArray,
        literals: List<String>,
    ): List<Int>? =
        literals.map { literal ->
            val needle = byteArrayOf(0) + literal.toByteArray(Charsets.US_ASCII) + byteArrayOf(0)
            val first = bytes.indexOf(needle, 0)
            if (first < 0 || bytes.indexOf(needle, first + 1) >= 0) return null
            first
        }

    private fun ByteArray.indexOf(
        needle: ByteArray,
        from: Int,
    ): Int {
        val first = needle[0]
        var i = from
        val last = size - needle.size
        while (i <= last) {
            if (this[i] == first) {
                var j = 1
                while (j < needle.size && this[i + j] == needle[j]) j++
                if (j == needle.size) return i
            }
            i++
        }
        return -1
    }
}
