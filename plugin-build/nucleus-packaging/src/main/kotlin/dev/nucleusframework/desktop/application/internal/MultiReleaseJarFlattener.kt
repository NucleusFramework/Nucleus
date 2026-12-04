package dev.nucleusframework.desktop.application.internal

import dev.nucleusframework.desktop.application.internal.files.withNewEntry
import dev.nucleusframework.desktop.application.internal.files.withTimeOf
import java.io.File
import java.util.jar.Attributes
import java.util.jar.JarEntry
import java.util.jar.JarFile
import java.util.jar.Manifest
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * Outcome of preparing an input JAR for ProGuard with respect to JEP 238 multi-release layers.
 */
internal sealed interface MultiReleaseFlattenResult {
    /** Not a multi-release JAR, or no effective versioned entries apply for the target JDK. */
    data object NotApplicable : MultiReleaseFlattenResult

    /** Unsigned multi-release JAR flattened into [output] for the target runtime feature version. */
    data class Flattened(
        val output: File,
    ) : MultiReleaseFlattenResult

    /**
     * Multi-release JAR carrying JAR signature files (`.SF`, `.RSA`, `.DSA`, `.EC` under
     * `META-INF/`). Rewriting it into `-injars` would invalidate its signature, so the original
     * JAR must be copied unchanged to the output directory while [libraryView] is passed as
     * `-libraryjars` so ProGuard still resolves its versioned classes for the target JDK.
     */
    data class SignedMultiRelease(
        val libraryView: File,
    ) : MultiReleaseFlattenResult
}

/**
 * Parses the JDK feature version from a JDK installation's `release` file
 * (`JAVA_VERSION="25.0.5.1"` -> `25`, `JAVA_VERSION="1.8.0_402"` -> `8`).
 * Returns `null` when the file is missing or unparsable.
 */
internal fun jdkFeatureVersion(javaHome: File): Int? {
    val release = javaHome.resolve("release")
    if (!release.isFile) return null
    val raw =
        release
            .readLines()
            .firstOrNull { it.startsWith("JAVA_VERSION=") }
            ?.substringAfter("JAVA_VERSION=")
            ?.trim()
            ?.trim('"')
            ?: return null
    val featureText =
        if (raw.startsWith("1.")) {
            raw.removePrefix("1.").takeWhile { it.isDigit() }
        } else {
            raw.takeWhile { it.isDigit() }
        }
    return featureText.toIntOrNull()
}

/**
 * Flattens multi-release JARs into the plain JAR view that a target JDK runtime sees, so ProGuard
 * shrinks the classes the bundled runtime actually loads instead of dropping `META-INF/versions/`
 * via its built-in exclusion filter (Guardsquare/proguard#100).
 *
 * Delegates all version resolution to the JDK's own [JarFile.versionedStream] rather than
 * re-implementing JEP 238 rules (for example, JDK 9+ also resolves a `META-INF/versions/8` layer,
 * whereas JDK 8 reads base entries only). A versioned `module-info.class` is never promoted to the
 * JAR root because packaged applications run from the class path.
 */
internal object MultiReleaseJarFlattener {
    private const val META_INF_PREFIX = "META-INF/"
    private const val VERSIONS_PREFIX = "META-INF/versions/"
    private val NON_PROMOTABLE_LAYER_ENTRIES = setOf("module-info.class", "OSGI-INF/MANIFEST.MF")
    private val JAR_SIGNATURE_EXTENSIONS = listOf(".SF", ".RSA", ".DSA", ".EC")

    /**
     * Inspects [inputJar] for [targetJavaVersion] and writes a flattened JAR to [outputFile] when
     * the JAR is multi-release and has at least one effective runtime versioned entry (excluding
     * `module-info.class` and `OSGI-INF/MANIFEST.MF`) for that runtime version.
     */
    fun prepareForProguard(
        inputJar: File,
        outputFile: File,
        targetJavaVersion: Int,
    ): MultiReleaseFlattenResult {
        if (!inputJar.isFile) return MultiReleaseFlattenResult.NotApplicable
        val version = jarRuntimeVersion(targetJavaVersion)
        JarFile(inputJar, false, ZipFile.OPEN_READ, version).use { jar ->
            if (!jar.isMultiRelease) return MultiReleaseFlattenResult.NotApplicable
            val hasEffectiveVersionedEntries =
                jar.versionedStream().anyMatch { entry ->
                    !entry.isDirectory &&
                        entry.name !in NON_PROMOTABLE_LAYER_ENTRIES &&
                        entry.realName != entry.name
                }
            if (!hasEffectiveVersionedEntries) return MultiReleaseFlattenResult.NotApplicable

            val signed = jar.stream().anyMatch { !it.isDirectory && it.name.isJarSignatureFile() }
            writeFlattened(jar, outputFile, stripSignatures = signed)
            return if (signed) {
                MultiReleaseFlattenResult.SignedMultiRelease(outputFile)
            } else {
                MultiReleaseFlattenResult.Flattened(outputFile)
            }
        }
    }

    /**
     * Rewrites [inputJar] into [outputFile] containing the exact entry view seen by a JVM of
     * [targetJavaVersion], without `META-INF/versions/` or the `Multi-Release` manifest attribute,
     * and without promoting a layer's `module-info.class` or `OSGI-INF/MANIFEST.MF` to the root.
     */
    fun flatten(
        inputJar: File,
        outputFile: File,
        targetJavaVersion: Int,
        stripSignatures: Boolean = false,
    ) {
        val version = jarRuntimeVersion(targetJavaVersion)
        JarFile(inputJar, false, ZipFile.OPEN_READ, version).use { jar ->
            writeFlattened(jar, outputFile, stripSignatures = stripSignatures)
        }
    }

    private fun writeFlattened(
        jar: JarFile,
        outputFile: File,
        stripSignatures: Boolean,
    ) {
        outputFile.parentFile?.mkdirs()
        val baseNonPromotableEntries: Map<String, JarEntry> =
            jar
                .stream()
                .filter { it.name in NON_PROMOTABLE_LAYER_ENTRIES }
                .iterator()
                .asSequence()
                .associateBy { it.name }

        val writtenEntries = HashSet<String>()
        ZipOutputStream(outputFile.outputStream().buffered()).use { out ->
            writeFlattenedManifest(jar, out, stripSignatures, writtenEntries)

            for (entry in jar.versionedStream().iterator().asSequence()) {
                val effectiveEntry =
                    resolveOutputEntry(entry, baseNonPromotableEntries, stripSignatures) ?: continue
                if (writtenEntries.add(effectiveEntry.name)) {
                    writeEntry(jar, effectiveEntry, out)
                }
            }
        }
    }

    private fun resolveOutputEntry(
        entry: JarEntry,
        baseNonPromotableEntries: Map<String, JarEntry>,
        stripSignatures: Boolean,
    ): JarEntry? =
        when {
            entry.name.startsWith(VERSIONS_PREFIX) -> null
            entry.name.equals(JarFile.MANIFEST_NAME, ignoreCase = true) -> null
            stripSignatures && !entry.isDirectory && entry.name.isJarSignatureFile() -> null
            entry.name in NON_PROMOTABLE_LAYER_ENTRIES && entry.realName != entry.name ->
                baseNonPromotableEntries[entry.name]
            else -> entry
        }

    private fun writeEntry(
        jar: JarFile,
        entry: JarEntry,
        out: ZipOutputStream,
    ) {
        val outEntry = ZipEntry(entry.name).withTimeOf(entry)
        out.withNewEntry(outEntry) {
            if (!entry.isDirectory) {
                jar.getInputStream(entry).use { input ->
                    input.copyTo(out)
                }
            }
        }
    }

    private fun writeFlattenedManifest(
        jar: JarFile,
        out: ZipOutputStream,
        stripSignatures: Boolean,
        writtenEntries: MutableSet<String>,
    ) {
        val originalManifest = jar.manifest ?: return
        val manifest = Manifest(originalManifest)
        manifest.mainAttributes.remove(Attributes.Name.MULTI_RELEASE)
        if (manifest.mainAttributes.getValue(Attributes.Name.MANIFEST_VERSION) == null) {
            manifest.mainAttributes[Attributes.Name.MANIFEST_VERSION] = "1.0"
        }
        if (stripSignatures) {
            manifest.entries.clear()
        }
        val manifestEntry = jar.getJarEntry(JarFile.MANIFEST_NAME)
        val outManifestEntry =
            ZipEntry(JarFile.MANIFEST_NAME).apply {
                if (manifestEntry != null) withTimeOf(manifestEntry)
            }
        out.withNewEntry(outManifestEntry) {
            manifest.write(out)
        }
        writtenEntries += JarFile.MANIFEST_NAME
    }

    private fun String.isJarSignatureFile(): Boolean {
        if (!startsWith(META_INF_PREFIX, ignoreCase = true) || indexOf('/', META_INF_PREFIX.length) >= 0) {
            return false
        }
        return JAR_SIGNATURE_EXTENSIONS.any { endsWith(it, ignoreCase = true) }
    }
}
