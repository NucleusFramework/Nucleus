/*
 * Copyright 2020-2026 JetBrains s.r.o. and respective authors and developers.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

package dev.nucleusframework.desktop.application.internal

import dev.nucleusframework.packaging.InternalNucleusPackagingApi
import java.io.InputStream
import java.security.MessageDigest

/**
 * Shared constants and helpers for the sandbox native-lib redirect pipeline
 * (issue #317): marker generation, sha256 hex hashing, manifest/shim naming.
 *
 * The runtime shim (`dev.nucleusframework.sandbox.NucleusSandboxLoader`) mirrors
 * the sha256-hex scheme and the manifest filename — keep them in sync.
 */
@InternalNucleusPackagingApi
public object SandboxMarkers {
    /** Magic header written at the start of every marker file (first line). */
    internal const val MAGIC: String = "NUCLEUS-SANDBOX-MARKER"

    /** Bundled manifest filename, placed next to the extracted native libs in the app resources. */
    public const val MANIFEST_FILENAME: String = "nucleus-sandbox-manifest.properties"

    /** System property pointing at the sandbox native-lib redirect manifest file. */
    internal const val MANIFEST_PATH_PROPERTY: String = "nucleus.sandbox.manifest"

    /** System property pointing at the extracted sandbox native libraries directory. */
    internal const val LIBS_PATH_PROPERTY: String = "nucleus.sandbox.libs"

    /** Fixed name of the injected shim JAR on the app classpath. */
    public const val SHIM_JAR_NAME: String = "nucleus-sandbox-shim.jar"

    /** Plugin resource path of the embedded shim JAR. */
    internal const val SHIM_RESOURCE_PATH: String = "/nucleus/sandbox/nucleus-sandbox-shim.jar"

    /** ASM owner of the runtime shim class that rewritten call sites route through. */
    internal const val SHIM_OWNER: String = "dev/nucleusframework/sandbox/NucleusSandboxLoader"

    /** Descriptor of the rewritten `load(String)` call. */
    internal const val LOAD_DESC: String = "(Ljava/lang/String;)V"

    /** JVM flags directing JDK and JNA native loaders to [resourcesPath] in sandboxed packages. */
    public fun sandboxingJvmArgs(resourcesPath: String): List<String> =
        listOf(
            "-Djava.library.path=$resourcesPath",
            "-Djna.nounpack=true",
            "-Djna.nosys=true",
            "-Djna.boot.library.path=$resourcesPath",
            "-Djna.library.path=$resourcesPath",
        )

    private const val BYTE_MASK = 0xFF
    private const val FIRST_TWO_DIGIT_HEX = 0x10

    /**
     * Builds the deterministic marker bytes that replace a native-lib entry inside a rewritten JAR.
     *
     * The marker is keyed on the (stable) mangled jar name and the entry path so it is unique per
     * (jar, entry) and reproducible across builds (the mangled name embeds the jar's md5 content
     * hash). At runtime the third-party loader extracts these exact bytes to a temp file and calls
     * `System.load`; the shim hashes that file and looks the hash up in the manifest.
     */
    internal fun markerBytes(
        jarMangledName: String,
        entryPath: String,
    ): ByteArray = "$MAGIC\njar=$jarMangledName\nentry=$entryPath\n".toByteArray(Charsets.UTF_8)

    /** Lowercase hex sha256, matching `NucleusSandboxLoader.sha256Hex`. */
    internal fun sha256Hex(bytes: ByteArray): String = toHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    /** Lowercase hex sha256 of the rest of [input], which is read to its end but not closed. */
    internal fun sha256Hex(input: InputStream): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            md.update(buffer, 0, read)
        }
        return toHex(md.digest())
    }

    private fun toHex(digest: ByteArray): String =
        buildString(digest.size * 2) {
            for (b in digest) {
                val v = b.toInt() and BYTE_MASK
                if (v < FIRST_TWO_DIGIT_HEX) append('0')
                append(Integer.toHexString(v))
            }
        }

    /** Flattened bundled filename for a native-lib entry path (matches `AbstractExtractNativeLibsTask`). */
    internal fun bundledLibName(entryPath: String): String = entryPath.substringAfterLast('/')
}
