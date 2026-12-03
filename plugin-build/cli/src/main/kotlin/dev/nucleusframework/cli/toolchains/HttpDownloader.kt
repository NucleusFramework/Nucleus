package dev.nucleusframework.cli.toolchains

import dev.nucleusframework.cli.core.CliLogger
import dev.nucleusframework.cli.core.CoreBridge
import dev.nucleusframework.cli.core.ProcessRunner
import dev.nucleusframework.desktop.application.internal.ToolchainDownloads
import java.io.File

/**
 * Thin CLI facade over `:core`'s [ToolchainDownloads] for HTTP downloads and archive extraction.
 */
internal object HttpDownloader {
    private val defaultHeaders = mapOf("User-Agent" to "Nucleus-CLI")

    /** Downloads UTF-8 text from [url]. */
    fun fetchText(url: String): String = ToolchainDownloads.fetchText(url, defaultHeaders)

    /** Downloads [url] atomically to [destination], optionally verifying its [expectedSha256]. */
    fun downloadFile(
        url: String,
        destination: File,
        logger: CliLogger,
        expectedSha256: String? = null,
    ): File {
        logger.info("Downloading $url")
        return ToolchainDownloads.downloadAtomically(
            url = url,
            dest = destination,
            expectedSha256 = expectedSha256,
            headers = defaultHeaders,
        )
    }

    /** Extracts a `.zip`, `.tar.gz`, or `.tgz` [archive] into [targetDir]. */
    fun extractArchive(
        archive: File,
        targetDir: File,
        runner: ProcessRunner,
    ) = ToolchainDownloads.extract(archive, targetDir, CoreBridge.asCoreExec(runner))
}
