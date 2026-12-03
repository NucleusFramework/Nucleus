package dev.nucleusframework.cli.toolchains

import dev.nucleusframework.cli.core.CliLogger
import dev.nucleusframework.cli.core.FileUtils
import dev.nucleusframework.cli.core.HostOs
import dev.nucleusframework.cli.core.LogMode
import dev.nucleusframework.cli.core.NucleusCliException
import dev.nucleusframework.cli.core.OsUtils
import dev.nucleusframework.cli.core.ProcessRunner
import dev.nucleusframework.cli.core.ProcessSpec
import java.io.File
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.zip.ZipFile

/**
 * Pure-JDK HTTP downloader and archive extractor shared by all toolchain provisioners.
 */
internal object HttpDownloader {
    private const val HTTP_OK = 200
    private const val CONNECT_TIMEOUT_SECONDS = 30L
    private const val USER_AGENT = "Nucleus-CLI"

    private val client: HttpClient by lazy {
        HttpClient
            .newBuilder()
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(CONNECT_TIMEOUT_SECONDS))
            .build()
    }

    /** Downloads UTF-8 text from [url]. */
    fun fetchText(url: String): String {
        val request =
            HttpRequest
                .newBuilder(URI(url))
                .header("User-Agent", USER_AGENT)
                .GET()
                .build()
        val response = client.send(request, HttpResponse.BodyHandlers.ofString())
        if (response.statusCode() != HTTP_OK) {
            throw NucleusCliException("HTTP ${response.statusCode()} fetching $url")
        }
        return response.body()
    }

    /** Downloads [url] atomically to [destination], optionally verifying its [expectedSha256]. */
    fun downloadFile(
        url: String,
        destination: File,
        logger: CliLogger,
        expectedSha256: String? = null,
    ): File {
        destination.parentFile?.mkdirs()
        val temp = File(destination.parentFile, "${destination.name}.part")
        logger.info("Downloading $url")
        val request =
            HttpRequest
                .newBuilder(URI(url))
                .header("User-Agent", USER_AGENT)
                .GET()
                .build()
        val response = client.send(request, HttpResponse.BodyHandlers.ofFile(temp.toPath()))
        if (response.statusCode() != HTTP_OK) {
            temp.delete()
            throw NucleusCliException("HTTP ${response.statusCode()} downloading $url")
        }
        if (expectedSha256 != null) {
            val actual = FileUtils.sha256Hex(temp)
            if (!actual.equals(expectedSha256, ignoreCase = true)) {
                temp.delete()
                throw NucleusCliException(
                    "SHA-256 mismatch for $url: expected $expectedSha256, got $actual",
                )
            }
        }
        if (destination.exists()) destination.delete()
        if (!temp.renameTo(destination)) {
            temp.copyTo(destination, overwrite = true)
            temp.delete()
        }
        return destination
    }

    /** Extracts a `.zip`, `.tar.gz`, or `.tgz` [archive] into [targetDir]. */
    fun extractArchive(
        archive: File,
        targetDir: File,
        runner: ProcessRunner,
    ) {
        targetDir.mkdirs()
        val name = archive.name.lowercase()
        when {
            name.endsWith(".zip") -> extractZip(archive, targetDir)
            name.endsWith(".tar.gz") || name.endsWith(".tgz") -> {
                val tarExe =
                    OsUtils.findInPath("tar")
                        ?: throw NucleusCliException("Required 'tar' executable not found on PATH to extract $archive")
                runner.run(
                    ProcessSpec(
                        executable = tarExe,
                        args = listOf("-xzf", archive.absolutePath, "-C", targetDir.absolutePath),
                        logMode = LogMode.OnlyWhenVerbose,
                    ),
                )
            }
            else -> throw NucleusCliException("Unsupported archive format: ${archive.name}")
        }
    }

    private fun extractZip(
        archive: File,
        targetDir: File,
    ) {
        val canonicalRoot = targetDir.canonicalPath + File.separator
        ZipFile(archive).use { zip ->
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                extractZipEntry(zip, entries.nextElement(), archive, targetDir, canonicalRoot)
            }
        }
    }

    private fun extractZipEntry(
        zip: ZipFile,
        entry: java.util.zip.ZipEntry,
        archive: File,
        targetDir: File,
        canonicalRoot: String,
    ) {
        val outFile = File(targetDir, entry.name)
        if (!outFile.canonicalPath.startsWith(canonicalRoot)) {
            throw NucleusCliException("Zip slip detected in archive ${archive.name}: ${entry.name}")
        }
        if (entry.isDirectory) {
            outFile.mkdirs()
            return
        }
        outFile.parentFile?.mkdirs()
        zip.getInputStream(entry).use { input ->
            outFile.outputStream().buffered().use { output -> input.copyTo(output) }
        }
        if (OsUtils.currentOs != HostOs.Windows && entry.name.contains("/bin/")) {
            outFile.setExecutable(true)
        }
    }
}
