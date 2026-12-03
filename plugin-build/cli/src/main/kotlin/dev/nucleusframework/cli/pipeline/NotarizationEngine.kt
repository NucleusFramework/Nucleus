package dev.nucleusframework.cli.pipeline

import dev.nucleusframework.cli.config.MacOSNotarizationConfig
import dev.nucleusframework.cli.core.CliLogger
import dev.nucleusframework.cli.core.FileUtils
import dev.nucleusframework.cli.core.HostOs
import dev.nucleusframework.cli.core.LogMode
import dev.nucleusframework.cli.core.NucleusCliException
import dev.nucleusframework.cli.core.OsUtils
import dev.nucleusframework.cli.core.ProcessRunner
import dev.nucleusframework.cli.core.ProcessSpec
import java.io.File

/**
 * macOS Apple notarization engine (`xcrun notarytool submit --wait`, error log retrieval,
 * `xcrun stapler staple`, and `latest-mac*.yml` checksum/size refresh).
 */
internal object NotarizationEngine {
    private val SUBMISSION_ID_REGEX = Regex("""^\s*id:\s*([0-9a-fA-F-]+)\s*$""", RegexOption.MULTILINE)

    /** Notarizes [packageFile] using [config], staples non-ZIP packages, and refreshes adjacent update YMLs. */
    fun notarize(
        packageFile: File,
        config: MacOSNotarizationConfig,
        baseDir: File,
        logger: CliLogger,
        runner: ProcessRunner,
    ) {
        if (OsUtils.currentOs != HostOs.MacOS) {
            dev.nucleusframework.cli.core.cliFail("Apple notarization requires macOS (xcrun notarytool)")
        }
        if (!packageFile.isFile) {
            dev.nucleusframework.cli.core.cliFail("Package file to notarize not found: ${packageFile.absolutePath}")
        }

        val xcrun =
            File("/usr/bin/xcrun").takeIf { it.isFile }
                ?: OsUtils.findInPath("xcrun")
                ?: dev.nucleusframework.cli.core.cliFail("xcrun not found on PATH; install Xcode Command Line Tools")
        val authArgs = buildAuthArgs(config, baseDir)

        logger.lifecycle("Submitting '${packageFile.name}' to Apple notarization service...")
        val submitResult =
            runner.run(
                ProcessSpec(
                    executable = xcrun,
                    args = listOf("notarytool", "submit", "--wait") + authArgs + packageFile.absolutePath,
                    checkExitCode = false,
                    logMode = LogMode.OnlyWhenVerbose,
                ),
            )

        val submissionId = SUBMISSION_ID_REGEX.find(submitResult.stdout)?.groupValues?.get(1)
        submissionId?.let { logger.lifecycle("Notarization submission ID: $it") }

        if (submitResult.exitCode != 0 || submitResult.stdout.contains("status: Invalid")) {
            val appleLog = fetchLog(xcrun, submissionId, authArgs, runner)
            val msg =
                buildString {
                    appendLine("Notarization failed for '${packageFile.name}' (exit ${submitResult.exitCode})")
                    submissionId?.let { appendLine("Submission ID: $it") }
                    if (appleLog != null) {
                        appendLine("Apple notarization log:")
                        appendLine(appleLog)
                    } else if (submitResult.stderr.isNotBlank()) {
                        appendLine(submitResult.stderr.trim())
                    }
                }
            dev.nucleusframework.cli.core.cliFail(msg.trim())
        }

        staple(xcrun, packageFile, logger, runner)
        refreshMetadata(packageFile, logger)
    }

    private fun buildAuthArgs(
        config: MacOSNotarizationConfig,
        baseDir: File,
    ): List<String> =
        when {
            !config.keychainProfile.isNullOrBlank() ->
                listOf("--keychain-profile", config.keychainProfile)
            !config.apiKeyFile.isNullOrBlank() && !config.apiKeyId.isNullOrBlank() -> {
                val keyFile = FileUtils.resolvePath(baseDir, config.apiKeyFile)
                buildList {
                    add("--key")
                    add(keyFile.absolutePath)
                    add("--key-id")
                    add(config.apiKeyId)
                    config.apiIssuer?.takeIf { it.isNotBlank() }?.let {
                        add("--issuer")
                        add(it)
                    }
                }
            }
            !config.appleID.isNullOrBlank() && !config.password.isNullOrBlank() && !config.teamID.isNullOrBlank() ->
                listOf(
                    "--apple-id",
                    config.appleID,
                    "--password",
                    config.password,
                    "--team-id",
                    config.teamID,
                )
            else ->
                throw NucleusCliException(
                    "macOS notarization credentials are incomplete. Configure either keychainProfile, " +
                        "apiKeyFile+apiKeyId (+apiIssuer), or appleID+password+teamID.",
                )
        }

    private fun fetchLog(
        xcrun: File,
        submissionId: String?,
        authArgs: List<String>,
        runner: ProcessRunner,
    ): String? {
        if (submissionId == null) return null
        val res =
            runner.run(
                ProcessSpec(
                    executable = xcrun,
                    args = listOf("notarytool", "log", submissionId) + authArgs,
                    checkExitCode = false,
                    logMode = LogMode.Never,
                ),
            )
        return res.stdout.trim().takeIf { res.exitCode == 0 && it.isNotEmpty() }
    }

    private fun staple(
        xcrun: File,
        packageFile: File,
        logger: CliLogger,
        runner: ProcessRunner,
    ) {
        if (packageFile.extension.equals("zip", ignoreCase = true)) {
            logger.lifecycle("Skipping staple for ${packageFile.name} (ZIP auto-update artifact)")
            return
        }
        logger.lifecycle("Stapling notarization ticket onto ${packageFile.name}...")
        runner.run(
            ProcessSpec(
                executable = xcrun,
                args = listOf("stapler", "staple", packageFile.absolutePath),
                logMode = LogMode.OnlyWhenVerbose,
            ),
        )
    }

    private fun refreshMetadata(
        packageFile: File,
        logger: CliLogger,
    ) {
        val dir = packageFile.parentFile ?: return
        val newHash = FileUtils.sha512Base64(packageFile)
        val newSize = packageFile.length()
        val ymlFiles = dir.listFiles { f -> f.isFile && (f.extension == "yml" || f.extension == "yaml") } ?: return
        for (yml in ymlFiles) {
            val content = yml.readText()
            if (!content.contains(packageFile.name)) continue
            val updated = UpdateFeedEngine.updateYamlEntry(content, packageFile.name, newHash, newSize)
            if (updated != content) {
                yml.writeText(updated)
                logger.lifecycle("Refreshed checksum in ${yml.name} for ${packageFile.name}")
            }
        }
    }
}
