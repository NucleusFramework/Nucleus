/*
 * Copyright 2020-2026 JetBrains s.r.o. and respective authors and developers.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

package dev.nucleusframework.desktop.application.internal

import dev.nucleusframework.packaging.NucleusLogger
import dev.nucleusframework.desktop.application.internal.files.withTimeOf
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Rewrites a single dependency JAR for the sandbox pipeline (issue #317):
 * - native-lib entries -> deterministic markers at the same path (and optionally extracted to disk);
 * - `.class` entries -> [SandboxBytecodeRewriter] rewrites `System.load`/`Runtime.load` call sites;
 * - other entries preserved (STORED entries keep their size/crc).
 *
 * Returns the `sha256(marker) -> bundledLibName` and `sha256(original lib) -> bundledLibName`
 * pairs to merge into the manifest.
 */
public object SandboxJarRewriter {
    /** Result of rewriting a single JAR. */
    public data class RewriteResult(
        /** `sha256(marker or original lib) -> bundledLibName` entries to merge into the manifest. */
        val manifest: Map<String, String>,
        /** Number of native-lib entries replaced with markers. */
        val markedLibs: Int,
        /** Number of `.class` entries whose `System.load`/`Runtime.load` call sites changed. */
        val rewrittenClasses: Int,
    )

    /**
     * Rewrites [inputJar] into [outputFile].
     *
     * @param inputJar the original dependency JAR
     * @param outputFile destination rewritten JAR
     * @param jarMangledName the mangled (content-hashed) name used as the marker's `jar=` tag
     * @param keepReal if true, copy the JAR verbatim (escape hatch) and return zeroed counts
     * @param logger optional, for lifecycle logs
     * @param extractNativesDir optional directory where original native-lib bytes are also written
     * @param stripSignatures if true, drops JAR signature files (SF/DSA/RSA under META-INF) from rewritten JARs
     */
    @Suppress("LongParameterList")
    public fun rewriteJar(
        inputJar: File,
        outputFile: File,
        jarMangledName: String,
        keepReal: Boolean,
        logger: NucleusLogger? = null,
        extractNativesDir: File? = null,
        stripSignatures: Boolean = false,
    ): RewriteResult {
        if (keepReal) {
            inputJar.copyTo(outputFile, overwrite = true)
            return RewriteResult(emptyMap(), 0, 0)
        }

        return ZipInputStream(BufferedInputStream(inputJar.inputStream())).use { zis ->
            ZipOutputStream(BufferedOutputStream(FileOutputStream(outputFile))).use { zos ->
                rewriteEntries(zis, zos, inputJar.name, jarMangledName, logger, extractNativesDir, stripSignatures)
            }
        }
    }

    @Suppress("LongParameterList")
    private fun rewriteEntries(
        zis: ZipInputStream,
        zos: ZipOutputStream,
        inputJarName: String,
        jarMangledName: String,
        logger: NucleusLogger?,
        extractNativesDir: File?,
        stripSignatures: Boolean,
    ): RewriteResult {
        val manifest = LinkedHashMap<String, String>()
        var markedLibs = 0
        var rewrittenClasses = 0
        var entry = zis.nextEntry
        while (entry != null) {
            val isSig =
                stripSignatures &&
                    entry.name.startsWith("META-INF/") &&
                    (entry.name.endsWith(".SF") || entry.name.endsWith(".DSA") || entry.name.endsWith(".RSA"))
            when {
                isSig -> Unit
                entry.isDirectory -> copyVerbatim(entry, zis, zos)
                NativeLibArchDetector.isNativeLib(entry.name) -> {
                    val marker = SandboxMarkers.markerBytes(jarMangledName, entry.name)
                    val bundledName = SandboxMarkers.bundledLibName(entry.name)
                    manifest[SandboxMarkers.sha256Hex(marker)] = bundledName
                    val originalSha =
                        if (extractNativesDir != null) {
                            val originalBytes = zis.readBytes()
                            extractNativesDir.mkdirs()
                            extractNativesDir.resolve(bundledName).writeBytes(originalBytes)
                            SandboxMarkers.sha256Hex(originalBytes)
                        } else {
                            SandboxMarkers.sha256Hex(zis)
                        }
                    manifest[originalSha] = bundledName
                    markedLibs++
                    zos.putNextEntry(ZipEntry(entry.name).withTimeOf(entry))
                    zos.write(marker)
                    zos.closeEntry()
                    logger?.lifecycle("Sandboxing: marked '${entry.name}' from $inputJarName")
                }
                entry.name.endsWith(".class") && entry.name != "module-info.class" -> {
                    val original = zis.readBytes()
                    val rewritten = SandboxBytecodeRewriter.rewriteSystemLoadCalls(original)
                    if (rewritten !== original) rewrittenClasses++
                    zos.putNextEntry(ZipEntry(entry.name).withTimeOf(entry))
                    zos.write(rewritten)
                    zos.closeEntry()
                }
                else -> copyVerbatim(entry, zis, zos)
            }
            entry = zis.nextEntry
        }
        return RewriteResult(manifest, markedLibs, rewrittenClasses)
    }

    private fun copyVerbatim(
        entry: ZipEntry,
        zis: ZipInputStream,
        zos: ZipOutputStream,
    ) {
        zos.putNextEntry(
            ZipEntry(entry.name).apply {
                time = entry.time
                if (entry.method == ZipEntry.STORED) {
                    method = ZipEntry.STORED
                    size = entry.size
                    compressedSize = entry.compressedSize
                    crc = entry.crc
                }
            },
        )
        if (!entry.isDirectory) {
            zis.copyTo(zos)
        }
        zos.closeEntry()
    }

    /** Copies the embedded shim JAR resource into [outDir] under its fixed name. */
    public fun injectShimJar(outDir: File): File {
        val resource =
            javaClass.getResourceAsStream(SandboxMarkers.SHIM_RESOURCE_PATH)
                ?: error(
                    "Sandbox shim JAR not found on the classpath at " +
                        "${SandboxMarkers.SHIM_RESOURCE_PATH}. The build must embed it as a resource.",
                )
        val dest = outDir.resolve(SandboxMarkers.SHIM_JAR_NAME)
        resource.use { input ->
            dest.outputStream().buffered().use { output ->
                input.copyTo(output)
            }
        }
        return dest
    }

    /** True if [file] (a JAR) contains any native-lib entries. */
    public fun hasNativeLibs(file: File): Boolean {
        ZipInputStream(BufferedInputStream(file.inputStream())).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                if (!entry.isDirectory && NativeLibArchDetector.isNativeLib(entry.name)) return true
                entry = zis.nextEntry
            }
        }
        return false
    }

    /** Number of native-lib entries in [file] (a JAR). */
    public fun countNativeLibs(file: File): Int {
        var count = 0
        ZipInputStream(BufferedInputStream(file.inputStream())).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                if (!entry.isDirectory && NativeLibArchDetector.isNativeLib(entry.name)) count++
                entry = zis.nextEntry
            }
        }
        return count
    }
}
