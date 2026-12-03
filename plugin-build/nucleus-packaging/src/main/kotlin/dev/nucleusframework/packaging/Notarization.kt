package dev.nucleusframework.packaging

import dev.nucleusframework.desktop.application.internal.CoreNotarization
import dev.nucleusframework.desktop.application.internal.NotarizationAuth
import dev.nucleusframework.desktop.application.internal.files.resolvePath
import dev.nucleusframework.desktop.application.internal.toNotaryToolArgs
import dev.nucleusframework.internal.utils.findExecutableInPath
import java.io.File

/**
 * Inputs for [NucleusPackaging.notarize], submitting a signed macOS package (`.dmg`, `.pkg`, or
 * `.zip`) to Apple's notarization service (`xcrun notarytool`), stapling non-ZIP artifacts, and
 * refreshing SHA-512/size metadata in adjacent auto-update manifests.
 */
@ExperimentalNucleusPackagingApi
public data class NotarizeRequest(
    /** Signed macOS distributable file (`.dmg`, `.pkg`, or `.zip`) to submit. */
    val packageFile: File,
    /** Optional project root used to resolve a relative `apiKeyFile` path. */
    val projectDir: File? = null,
    /** Target operating system (must be [TargetOs.MacOS]; defaults to current host OS). */
    val targetOs: TargetOs = TargetOs.current(),
)

/** Result of [NucleusPackaging.notarize]. */
@ExperimentalNucleusPackagingApi
public data class NotarizeResult(
    /** The notarized package file. */
    val packageFile: File,
    /** Submission UUID reported by `xcrun notarytool`, if parsed from stdout. */
    val submissionId: String?,
    /** `true` when `xcrun stapler staple` was run (`false` for `.zip` update archives). */
    val stapled: Boolean,
)

@OptIn(ExperimentalNucleusPackagingApi::class)
internal object NotarizationStep {
    fun notarize(
        config: PackagingConfig,
        request: NotarizeRequest,
        services: PackagingServices,
    ): NotarizeResult {
        check(request.targetOs == TargetOs.MacOS) {
            "Apple notarization requires macOS (xcrun notarytool)"
        }
        val packageFile = request.packageFile
        check(packageFile.isFile) {
            "Package file to notarize not found: ${packageFile.absolutePath}"
        }

        val xcrun =
            File("/usr/bin/xcrun").takeIf { it.isFile }
                ?: findExecutableInPath("xcrun")
                ?: error("xcrun not found on PATH; install Xcode Command Line Tools")
        val auth = resolveAuth(config.nativeDistributions.macOS.notarization, request.projectDir)
        val (authArgs, stdin) = auth.toNotaryToolArgs()

        services.logger.lifecycle("Submitting '${packageFile.name}' to Apple notarization service...")
        val submitResult =
            execWithOptionalStdin(
                command =
                    listOf(xcrun.absolutePath, "notarytool", "submit", "--wait") + authArgs +
                        packageFile.absolutePath,
                stdin = stdin,
                services = services,
            )

        val submissionId = CoreNotarization.extractSubmissionId(submitResult.stdout)
        if (submissionId != null) {
            services.logger.lifecycle("Notarization submission ID: $submissionId (file: ${packageFile.name})")
        }

        if (CoreNotarization.isSubmissionInvalid(submitResult.exitCode, submitResult.stdout)) {
            val appleLog = fetchLog(xcrun, submissionId, authArgs, stdin, services)
            error(
                CoreNotarization.failureMessage(
                    packageFileName = packageFile.name,
                    submissionId = submissionId,
                    exitCode = submitResult.exitCode,
                    appleLog = appleLog,
                ).trim(),
            )
        }

        val stapled = staple(xcrun, packageFile, services)
        CoreNotarization.refreshUpdateMetadata(packageFile, services.logger)
        return NotarizeResult(packageFile = packageFile, submissionId = submissionId, stapled = stapled)
    }

    internal fun resolveAuth(
        config: MacOSNotarizationConfig,
        projectDir: File?,
    ): NotarizationAuth {
        val keychainProfile = config.keychainProfile?.takeIf { it.isNotBlank() }
        val keychainPath = config.keychainPath?.takeIf { it.isNotBlank() }
        val apiKeyFile = config.apiKeyFile?.takeIf { it.isNotBlank() }
        val apiKeyId = config.apiKeyId?.takeIf { it.isNotBlank() }
        val apiIssuer = config.apiIssuer?.takeIf { it.isNotBlank() }
        val appleID = config.appleID?.takeIf { it.isNotBlank() }
        val password = config.password?.takeIf { it.isNotBlank() }
        val teamID = config.teamID?.takeIf { it.isNotBlank() }
        return when {
            keychainProfile != null ->
                NotarizationAuth.KeychainProfile(keychainProfile, keychainPath = keychainPath)
            apiKeyFile != null && apiKeyId != null && apiIssuer != null -> {
                val resolvedKey =
                    if (projectDir != null) resolvePath(projectDir, apiKeyFile) else File(apiKeyFile)
                NotarizationAuth.ApiKey(
                    keyPath = resolvedKey.absolutePath,
                    keyId = apiKeyId,
                    issuerId = apiIssuer,
                )
            }
            appleID != null && password != null && teamID != null ->
                NotarizationAuth.AppleId(appleID = appleID, password = password, teamID = teamID)
            else ->
                error(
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
        services: PackagingServices,
    ): String? {
        if (submissionId == null) return null
        val res =
            runCatching {
                execWithOptionalStdin(
                    command = listOf(xcrun.absolutePath, "notarytool", "log", submissionId) + authArgs,
                    stdin = stdin,
                    services = services,
                )
            }.getOrElse { e ->
                services.logger.warn("Could not fetch notarization log: ${e.message}")
                return null
            }
        return res.stdout.trim().takeIf { res.succeeded && it.isNotEmpty() }
    }

    private fun staple(
        xcrun: File,
        packageFile: File,
        services: PackagingServices,
    ): Boolean {
        if (packageFile.extension.equals("zip", ignoreCase = true)) {
            services.logger.lifecycle("Skipping staple for ${packageFile.name} (ZIP auto-update artifact)")
            return false
        }
        services.logger.lifecycle("Stapling notarization ticket onto ${packageFile.name}...")
        val res =
            services.processExecutor.exec(
                command = listOf(xcrun.absolutePath, "stapler", "staple", packageFile.absolutePath),
                workingDir = null,
                environment = emptyMap(),
            )
        if (!res.succeeded) {
            error("xcrun stapler failed with exit code ${res.exitCode}:\n${res.output.trim()}")
        }
        return true
    }

    private fun execWithOptionalStdin(
        command: List<String>,
        stdin: String?,
        services: PackagingServices,
    ): ProcessResult {
        if (stdin == null) {
            return services.processExecutor.exec(command, null, emptyMap())
        }
        val process = ProcessBuilder(command).start()
        process.outputStream.bufferedWriter().use { writer ->
            writer.write(stdin)
            writer.newLine()
            writer.flush()
        }
        var errText = ""
        val errThread =
            Thread {
                errText = process.errorStream.bufferedReader().use { it.readText() }
            }.apply {
                isDaemon = true
                start()
            }
        val outText = process.inputStream.bufferedReader().use { it.readText() }
        val exitCode = process.waitFor()
        errThread.join()
        val combined =
            buildString {
                if (outText.isNotEmpty()) append(outText)
                if (errText.isNotEmpty()) {
                    if (isNotEmpty()) append('\n')
                    append(errText)
                }
            }
        return ProcessResult(exitCode = exitCode, output = combined, stdout = outText, stderr = errText)
    }
}
