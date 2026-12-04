/*
 * Copyright 2020-2021 JetBrains s.r.o. and respective authors and developers.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

package dev.nucleusframework.desktop.application.internal.files

import dev.nucleusframework.desktop.application.internal.MacSigner
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

// First JDK whose jpackage signs non-jar dylibs itself.
private const val JDK_SIGNING_DYLIBS = 17

internal class MacJarSignFileCopyingProcessor(
    private val signer: MacSigner,
    private val tempDir: File,
    private val jvmRuntimeVersion: Int,
) : FileCopyingProcessor {
    override fun copy(
        source: File,
        target: File,
    ) {
        if (source.isJarFile) {
            // Only re-zip when native libs are present so pure JARs remain byte-identical across builds.
            if (source.containsNativeLibToSign()) {
                signNativeLibsInJar(source, target)
            } else {
                SimpleFileCopyingProcessor.copy(source, target)
            }
        } else {
            SimpleFileCopyingProcessor.copy(source, target)
            if (source.name.isDylibPath) {
                signLooseNativeLib(source, target)
            }
        }
    }

    private fun signLooseNativeLib(
        source: File,
        target: File,
    ) {
        when {
            jvmRuntimeVersion < JDK_SIGNING_DYLIBS -> signer.sign(target)
            jvmRuntimeVersion == JDK_SIGNING_DYLIBS -> {
                if (source.name.endsWith(".jnilib")) signer.sign(target) else signer.unsign(target)
            }
            else -> {
                if (source.name.endsWith(".jnilib")) signer.sign(target)
            }
        }
    }

    /** Reads the central directory only: cheap next to re-deflating the whole archive. */
    private fun File.containsNativeLibToSign(): Boolean =
        ZipFile(this).use { jar ->
            jar.entries().iterator().asSequence().any { !it.isDirectory && it.name.isDylibPath }
        }

    private fun signNativeLibsInJar(
        source: File,
        target: File,
    ) {
        if (target.exists()) target.delete()
        transformJar(source, target) { entry, zin, zout ->
            if (entry.name.isDylibPath) {
                signDylibEntry(entry, zin, zout)
            } else {
                copyZipEntry(entry, zin, zout)
            }
        }
    }

    private fun signDylibEntry(
        sourceEntry: ZipEntry,
        zin: ZipInputStream,
        zout: ZipOutputStream,
    ) {
        tempDir.mkdirs()
        val unpackedDylibFile = tempDir.resolve(sourceEntry.name.substringAfterLast("/"))
        try {
            zin.copyTo(unpackedDylibFile)
            signer.sign(unpackedDylibFile)
            unpackedDylibFile.inputStream().buffered().use {
                copyZipEntry(sourceEntry, from = it, to = zout)
            }
        } finally {
            unpackedDylibFile.delete()
        }
    }
}

internal val String.isDylibPath: Boolean
    get() = endsWith(".dylib") || endsWith(".jnilib")
