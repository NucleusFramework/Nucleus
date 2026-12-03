package dev.nucleusframework.desktop.application.internal

import dev.nucleusframework.desktop.application.dsl.FlathubArch
import dev.nucleusframework.packaging.NucleusLogger
import java.io.File
import java.io.InputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.Locale

/**
 * Shared Flathub repository generator validating a [FlathubSpec], inspecting/hashing either a
 * local archive or remote release URLs, writing `<appId>.yml` and optional `flathub.json`, and
 * removing legacy sidecar files.
 */
public object CoreFlathubGenerator {
    private const val HTTP_OK = 200
    private val LEGACY_FILES = listOf(".desktop", ".metainfo.xml", ".png", ".mime.xml")

    /**
     * Generates the Flathub repository files into [outputDir] without wiping existing directory
     * contents (such as a `.git` clone of `github.com/flathub/<appId>`).
     */
    @Suppress("LongParameterList")
    public fun generate(
        spec: FlathubSpec,
        outputDir: File,
        localArchive: File?,
        archiveUrlTemplate: String?,
        hostArch: FlathubArch,
        logger: NucleusLogger,
    ): File {
        val problems = FlathubChecks.problems(spec)
        if (problems.isNotEmpty()) {
            error(
                "linux { flathub { } } is not ready for Flathub:\n" +
                    problems.joinToString("\n") { "  - $it" },
            )
        }

        outputDir.mkdirs()
        val sources = resolveSources(spec, outputDir, localArchive, archiveUrlTemplate, hostArch, logger)
        outputDir.resolve(spec.manifestFile).writeText(FlathubRepository.manifest(spec, sources))
        writeOrDelete(outputDir.resolve("flathub.json"), FlathubRepository.flathubJson(spec))

        LEGACY_FILES.map { outputDir.resolve(spec.appId + it) }.filter(File::isFile).forEach {
            it.delete()
            logger.lifecycle("Removed ${it.name}: it ships inside the archive now")
        }
        logger.lifecycle("Flathub repository of ${spec.appId} ${spec.version}: ${outputDir.absolutePath}")
        return outputDir
    }

    private fun resolveSources(
        spec: FlathubSpec,
        outputDir: File,
        localArchive: File?,
        archiveUrlTemplate: String?,
        hostArch: FlathubArch,
        logger: NucleusLogger,
    ): List<FlathubSource> {
        if (localArchive != null) {
            check(localArchive.isFile) { "Local Flathub archive not found: ${localArchive.absolutePath}" }
            val arch = spec.arches.firstOrNull { it == hostArch } ?: spec.arches.first()
            val destArchive = outputDir.resolve(localArchive.name)
            if (localArchive.canonicalFile != destArchive.canonicalFile) {
                localArchive.copyTo(destArchive, overwrite = true)
            }
            val sha256 = localArchive.inputStream().buffered().use { inspectAndHash(it, spec, localArchive.path) }
            return listOf(FlathubSource(arch, localArchive.name, isUrl = false, sha256 = sha256))
        }

        val template =
            archiveUrlTemplate?.takeIf { it.isNotBlank() }
                ?: error("linux.flathub.archiveUrl is required (or pass localArchive)")
        val client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build()
        return spec.arches.map { arch ->
            val url = FlathubRepository.archiveUrl(template, spec.archiveVersion, arch)
            logger.lifecycle("Hashing $url")
            val request = HttpRequest.newBuilder(URI(url)).build()
            val response = client.send(request, HttpResponse.BodyHandlers.ofInputStream())
            if (response.statusCode() != HTTP_OK) {
                response.body().close()
                error("$url answered ${response.statusCode()}: publish the release first")
            }
            val sha256 = response.body().use { inspectAndHash(it, spec, url) }
            FlathubSource(arch, url, isUrl = true, sha256 = sha256)
        }
    }

    private fun inspectAndHash(
        input: InputStream,
        spec: FlathubSpec,
        location: String,
    ): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val entries = DigestInputStream(input, digest).use(FlathubArchive::entries).toSet()
        val expected =
            listOfNotNull(
                spec.desktopPath,
                spec.metainfoPath,
                spec.iconPath,
                spec.mimePath.takeIf { spec.mimeTypes.isNotEmpty() },
            )
        val missing = expected.filterNot(entries::contains)
        if (missing.isNotEmpty()) {
            error(
                "$location lacks ${missing.joinToString()}: the Flathub manifest installs the app's metadata " +
                    "from the archive. Package the tar.gz with linux.flathub.enabled = true first.",
            )
        }
        return digest.digest().joinToString("") { "%02x".format(Locale.ROOT, it) }
    }

    private fun writeOrDelete(
        file: File,
        content: String?,
    ) {
        if (content != null) file.writeText(content) else file.delete()
    }
}
