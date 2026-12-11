package dev.nucleusframework.desktop.application.internal

import dev.nucleusframework.internal.utils.currentArch
import dev.nucleusframework.packaging.InternalNucleusPackagingApi
import dev.nucleusframework.packaging.NucleusLogger
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Locates the MSVC C/C++ runtime redistributable of the newest Visual Studio install
 * (`VC\Redist\MSVC\<version>\<arch>\Microsoft.VC14x.CRT`) and bundles it into Windows app images.
 */
@InternalNucleusPackagingApi
public object MsvcRedistLocator {
    /**
     * Full C++ runtime DLL list (~1.4 MB) needed by JNI libraries loaded at runtime.
     */
    @InternalNucleusPackagingApi
    public val CPP_RUNTIME_DLLS: List<String> =
        listOf(
            "vcruntime140.dll",
            "vcruntime140_1.dll",
            "msvcp140.dll",
            "msvcp140_1.dll",
            "msvcp140_2.dll",
            "concrt140.dll",
        )

    private val crtDirRegex = Regex("""Microsoft\.VC14\d\.CRT""")

    /** Locates the newest MSVC CRT directory for [architecture] (`x64` or `arm64`). */
    internal fun locateCrtDir(architecture: String): File? {
        System.getenv("VCToolsRedistDir")?.let { redist ->
            findCrtDir(File(redist, architecture))?.let { return it }
        }
        val visualStudioRoots =
            listOfNotNull(System.getenv("ProgramFiles"), System.getenv("ProgramFiles(x86)"))
                .map { File(it, "Microsoft Visual Studio") }
        return locateCrtDir(visualStudioRoots, architecture)
    }

    /**
     * Completes the C++ runtime of the jpackage app image(s) under [destinationDir] with [dlls]
     * from [crtDir], keeping newer JDK-shipped DLLs when appropriate.
     */
    internal fun bundleIntoAppImage(
        destinationDir: File,
        dlls: List<String>,
        logger: NucleusLogger,
        crtDir: File? = if (dlls.isEmpty()) null else locateCrtDir(currentArch.id),
    ) {
        if (dlls.isEmpty()) return
        if (crtDir == null) {
            logger.warn(
                "[windows] MSVC redistributable not found (no Visual Studio with the C++ tools): " +
                    "the app may fail to load native libraries on machines without the Visual C++ " +
                    "Redistributable. Set nativeDistributions.windows.bundleCRuntime = false to silence this.",
            )
            return
        }
        val missing = dlls.filterNot { dll -> File(crtDir, dll).isFile }
        if (missing.isNotEmpty()) {
            logger.warn("[windows] C runtime DLLs not found in $crtDir: ${missing.joinToString()}")
        }
        val appImageRoots =
            destinationDir
                .walkTopDown()
                .maxDepth(2)
                .filter { dir -> dir.isDirectory && File(dir, "runtime/bin").isDirectory }
                .filter { dir -> dir.children().any { it.extension.equals("exe", ignoreCase = true) } }
                .toList()
        for (root in appImageRoots) {
            val runtimeBin = File(root, "runtime/bin")
            val (jdkShipped, notShipped) = (dlls - missing.toSet()).partition { File(runtimeBin, it).isFile }
            val redistVersion = peFileVersion(File(crtDir, REFERENCE_DLL))
            val jdkVersion = peFileVersion(File(runtimeBin, REFERENCE_DLL))
            if (jdkVersion != null && redistVersion != null && compareVersions(jdkVersion, redistVersion) > 0) {
                logger.warn(
                    "[windows] The JDK's C++ runtime (${jdkVersion.joinToString(".")}) is newer than the MSVC " +
                        "redistributable (${redistVersion.joinToString(".")}, $crtDir): keeping the JDK's and adding " +
                        "${notShipped.joinToString()} from the older redistributable. " +
                        "Update Visual Studio to align them.",
                )
            } else {
                jdkShipped.forEach { File(crtDir, it).copyTo(File(runtimeBin, it), overwrite = true) }
            }
            notShipped.forEach { File(crtDir, it).copyTo(File(root, it), overwrite = true) }
            logger.info("Bundled the MSVC C/C++ runtime from $crtDir into $root")
        }
    }

    /**
     * Reads the file version of a PE file from its `VS_FIXEDFILEINFO`, e.g. `[14, 42, 34438, 0]`,
     * or `null` when absent.
     */
    internal fun peFileVersion(file: File): List<Int>? {
        if (!file.isFile) return null
        val bytes = file.readBytes()
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        for (offset in 0..bytes.size - FIXED_FILE_INFO_VERSION_END) {
            if (buffer.getInt(offset) == FIXED_FILE_INFO_SIGNATURE) {
                val ms = buffer.getInt(offset + FILE_VERSION_MS_OFFSET)
                val ls = buffer.getInt(offset + FILE_VERSION_LS_OFFSET)
                return listOf(ms ushr WORD_BITS, ms and WORD_MASK, ls ushr WORD_BITS, ls and WORD_MASK)
            }
        }
        return null
    }

    /** Searches `<root>\<year>\<edition>\VC\Redist\MSVC\<version>`, newest version first. */
    internal fun locateCrtDir(
        visualStudioRoots: List<File>,
        architecture: String,
    ): File? =
        visualStudioRoots
            .asSequence()
            .flatMap { it.children() }
            .flatMap { it.children() }
            .flatMap { File(it, "VC/Redist/MSVC").children() }
            .filter { it.name.first().isDigit() }
            .sortedWith { left, right -> compareVersions(parseVersion(right.name), parseVersion(left.name)) }
            .mapNotNull { findCrtDir(File(it, architecture)) }
            .firstOrNull()

    private const val REFERENCE_DLL = "msvcp140.dll"
    private const val FIXED_FILE_INFO_SIGNATURE = 0xFEEF04BD.toInt()
    private const val FIXED_FILE_INFO_VERSION_END = 16
    private const val FILE_VERSION_MS_OFFSET = 8
    private const val FILE_VERSION_LS_OFFSET = 12
    private const val WORD_BITS = 16
    private const val WORD_MASK = 0xFFFF

    private fun findCrtDir(archDir: File): File? =
        archDir.children().firstOrNull { it.isDirectory && crtDirRegex.matches(it.name) }

    private fun File.children(): Sequence<File> = listFiles()?.asSequence().orEmpty()

    private fun parseVersion(version: String): List<Int> = version.split('.').mapNotNull { it.toIntOrNull() }

    private fun compareVersions(
        left: List<Int>,
        right: List<Int>,
    ): Int {
        for (index in 0 until maxOf(left.size, right.size)) {
            val leftValue = left.getOrElse(index) { 0 }
            val rightValue = right.getOrElse(index) { 0 }
            if (leftValue != rightValue) return leftValue.compareTo(rightValue)
        }
        return 0
    }
}
