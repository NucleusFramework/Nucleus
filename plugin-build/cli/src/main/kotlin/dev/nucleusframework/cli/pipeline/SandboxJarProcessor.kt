package dev.nucleusframework.cli.pipeline

import dev.nucleusframework.cli.core.CliLogger
import dev.nucleusframework.desktop.application.internal.SandboxJarRewriter
import dev.nucleusframework.desktop.application.internal.SandboxMarkers
import dev.nucleusframework.desktop.application.internal.files.cleanDir
import dev.nucleusframework.desktop.application.internal.files.mangledName
import java.io.File
import java.util.Properties

/** Result of rewriting JARs for sandboxed store distributions (Mac App Store PKG / Flatpak). */
data class SandboxStripResult(
    val rewrittenJars: List<File>,
    val mainJar: File,
    val extractedNativesDir: File,
    val manifestFile: File,
)

/**
 * Strips native libraries from dependency JARs for sandboxed distributions by delegating to
 * `:core`'s [SandboxJarRewriter] and [SandboxMarkers].
 */
internal object SandboxJarProcessor {
    /** Processes [jars] for a sandboxed build under [workDir]. */
    fun process(
        jars: List<File>,
        mainJar: File,
        keepNativeLibsInJar: List<String>,
        workDir: File,
        logger: CliLogger,
    ): SandboxStripResult {
        val jarsOutDir = cleanDir(workDir.resolve("sandbox-jars"))
        val nativesDir = cleanDir(workDir.resolve("sandbox-natives"))
        val manifest = Properties()
        var markedCount = 0
        var rewrittenClasses = 0

        val outJars = mutableListOf<File>()
        var resolvedMainJar = mainJar

        for (jar in jars) {
            val mangled = jar.mangledName()
            val destJar = jarsOutDir.resolve(mangled)
            val keepVerbatim = keepNativeLibsInJar.any { pattern -> jar.name.contains(pattern) }

            val result =
                SandboxJarRewriter.rewriteJar(
                    inputJar = jar,
                    outputFile = destJar,
                    jarMangledName = mangled,
                    keepReal = keepVerbatim,
                    logger = logger,
                    extractNativesDir = nativesDir,
                    stripSignatures = true,
                )
            for ((sha, bundledName) in result.manifest) {
                manifest.setProperty(sha, bundledName)
            }
            markedCount += result.markedLibs
            rewrittenClasses += result.rewrittenClasses

            outJars += destJar
            if (jar.canonicalFile == mainJar.canonicalFile) {
                resolvedMainJar = destJar
            }
        }

        val shimJar = SandboxJarRewriter.injectShimJar(jarsOutDir)
        outJars += shimJar

        val manifestFile = nativesDir.resolve(SandboxMarkers.MANIFEST_FILENAME)
        manifestFile.outputStream().buffered().use { manifest.store(it, null) }

        logger.info(
            "Sandbox JAR processing: $markedCount native entries redirected, " +
                "$rewrittenClasses classes rewritten, injected ${SandboxMarkers.SHIM_JAR_NAME}",
        )
        return SandboxStripResult(
            rewrittenJars = outJars,
            mainJar = resolvedMainJar,
            extractedNativesDir = nativesDir,
            manifestFile = manifestFile,
        )
    }
}
