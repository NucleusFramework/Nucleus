package dev.nucleusframework.cli.pipeline

import dev.nucleusframework.packaging.MacOSNotarizationConfig
import dev.nucleusframework.cli.core.CliLogger
import dev.nucleusframework.cli.core.LogMode
import dev.nucleusframework.cli.core.NucleusCliException
import dev.nucleusframework.cli.core.ProcessRunner
import dev.nucleusframework.cli.core.ProcessSpec
import dev.nucleusframework.cli.core.cliFail
import dev.nucleusframework.desktop.application.internal.CoreNotarization
import dev.nucleusframework.desktop.application.internal.NotarizationAuth
import dev.nucleusframework.desktop.application.internal.files.resolvePath
import dev.nucleusframework.desktop.application.internal.toNotaryToolArgs
import dev.nucleusframework.desktop.application.internal.toNotaryToolCredentialValues
import dev.nucleusframework.internal.utils.OS
import dev.nucleusframework.internal.utils.currentOS
import dev.nucleusframework.internal.utils.findExecutableInPath
import java.io.File

/**
 * macOS Apple notarization engine delegating credential formatting, submission-ID parsing,
 * failure reporting, and update YML checksum refresh to `:core`'s [CoreNotarization].
 */
internal object NotarizationEngine {
    /** Notarizes [packageFile] using [config], staples non-ZIP packages, and refreshes adjacent update YMLs. */
    fun notarize(
        packageFile: File,
        config: MacOSNotarizationConfig,
        baseDir: File,
        logger: CliLogger,
        runner: ProcessRunner,
    ) {
        if (currentOS != OS.MacOS) {
            cliFail("Apple notarization requires macOS (xcrun notarytool)")
        }
        if (!packageFile.isFile) {
            cliFail("Package file to notarize not found: ${packageFile.absolutePath}")
        }

        val xcrun =
            File("/usr/bin/xcrun").takeIf { it.isFile }
                ?: findExecutableInPath("xcrun")
                ?: cliFail("xcrun not found on PATH; install Xcode Command Line Tools")
        val auth = resolveAuth(config, baseDir)
        val (authArgs, stdin) = auth.toNotaryToolArgs()
        val sensitive = auth.toNotaryToolCredentialValues()

        logger.lifecycle("Submitting '${packageFile.name}' to Apple notarization service...")
        val submitResult =
            runner.run(
                ProcessSpec(
                    executable = xcrun,
                    args = listOf("notarytool", "submit", "--wait") + authArgs + packageFile.absolutePath,
                    stdin = stdin,
                    checkExitCode = false,
                    logMode = LogMode.OnlyWhenVerbose,
                    sensitiveArgs = sensitive,
                ),
            )

        val submissionId = CoreNotarization.extractSubmissionId(submitResult.stdout)
        submissionId?.let { logger.lifecycle("Notarization submission ID: $it") }

        if (CoreNotarization.isSubmissionInvalid(submitResult.exitCode, submitResult.stdout)) {
            val appleLog = fetchLog(xcrun, submissionId, authArgs, stdin, sensitive, runner)
            cliFail(
                CoreNotarization.failureMessage(
                    packageFileName = packageFile.name,
                    submissionId = submissionId,
                    exitCode = submitResult.exitCode,
                    appleLog = appleLog,
                ).trim(),
            )
        }

        staple(xcrun, packageFile, logger, runner)
        CoreNotarization.refreshUpdateMetadata(packageFile, logger)
    }

    private fun resolveAuth(
        config: MacOSNotarizationConfig,
        baseDir: File,
    ): NotarizationAuth {
        val keychainProfile = config.keychainProfile?.takeIf { it.isNotBlank() }
        val apiKeyFile = config.apiKeyFile?.takeIf { it.isNotBlank() }
        val apiKeyId = config.apiKeyId?.takeIf { it.isNotBlank() }
        val apiIssuer = config.apiIssuer?.takeIf { it.isNotBlank() }
        val appleID = config.appleID?.takeIf { it.isNotBlank() }
        val password = config.password?.takeIf { it.isNotBlank() }
        val teamID = config.teamID?.takeIf { it.isNotBlank() }
        return when {
            keychainProfile != null ->
                NotarizationAuth.KeychainProfile(keychainProfile, keychainPath = null)
            apiKeyFile != null && apiKeyId != null && apiIssuer != null ->
                NotarizationAuth.ApiKey(
                    keyPath = resolvePath(baseDir, apiKeyFile).absolutePath,
                    keyId = apiKeyId,
                    issuerId = apiIssuer,
                )
            appleID != null && password != null && teamID != null ->
                NotarizationAuth.AppleId(
                    appleID = appleID,
                    password = password,
                    teamID = teamID,
                )
            else ->
                throw NucleusCliException(
                    "macOS notarization credentials are incomplete. Configure either keychainProfile, " +
                        "apiKeyFile+apiKeyId+apiIssuer, or appleID+password+teamID.",
                )
        }
    }

    private fun fetchLog(
        xcrun: File,
        submissionId: String?,
        authArgs: List<String>,
        stdin: String?,
        sensitiveArgs: Set<String>,
        runner: ProcessRunner,
    ): String? {
        if (submissionId == null) return null
        val res =
            runner.run(
                ProcessSpec(
                    executable = xcrun,
                    args = listOf("notarytool", "log", submissionId) + authArgs,
                    stdin = stdin,
                    checkExitCode = false,
                    logMode = LogMode.Never,
                    sensitiveArgs = sensitiveArgs,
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
}
