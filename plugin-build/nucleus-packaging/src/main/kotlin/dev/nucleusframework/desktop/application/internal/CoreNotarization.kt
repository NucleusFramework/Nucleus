package dev.nucleusframework.desktop.application.internal

import dev.nucleusframework.packaging.NucleusLogger
import java.io.File

/** Validated authentication mode for Apple `xcrun notarytool`. */
public sealed class NotarizationAuth {
    /** Apple ID + app-specific password (passed via stdin) + team ID. */
    public data class AppleId(
        val appleID: String,
        val password: String,
        val teamID: String,
    ) : NotarizationAuth()

    /** Keychain profile stored via `xcrun notarytool store-credentials`. */
    public data class KeychainProfile(
        val profileName: String,
        val keychainPath: String?,
    ) : NotarizationAuth()

    /** App Store Connect API `.p8` key file + key ID + issuer UUID. */
    public data class ApiKey(
        val keyPath: String,
        val keyId: String,
        val issuerId: String,
    ) : NotarizationAuth()
}

/**
 * Builds the `notarytool` authentication arguments and an optional stdin payload
 * (the Apple ID password is fed via stdin to keep it off the command line).
 */
public fun NotarizationAuth.toNotaryToolArgs(): Pair<List<String>, String?> =
    when (this) {
        is NotarizationAuth.AppleId ->
            listOf("--apple-id", appleID, "--team-id", teamID) to password
        is NotarizationAuth.KeychainProfile ->
            buildList {
                add("--keychain-profile")
                add(profileName)
                keychainPath?.let {
                    add("--keychain")
                    add(it)
                }
            } to null
        is NotarizationAuth.ApiKey ->
            listOf(
                "--key", keyPath,
                "--key-id", keyId,
                "--issuer", issuerId,
            ) to null
    }

/** Every credential value of [toNotaryToolArgs], masked when a failed command line is reported. */
public fun NotarizationAuth.toNotaryToolCredentialValues(): Set<String> =
    when (this) {
        is NotarizationAuth.AppleId -> setOf(appleID, password, teamID)
        is NotarizationAuth.KeychainProfile -> setOfNotNull(profileName, keychainPath)
        is NotarizationAuth.ApiKey -> setOf(keyPath, keyId, issuerId)
    }

/**
 * Shared Apple notarization helpers (`notarytool` output parsing, failure formatting, and
 * auto-update YML checksum/size refresh) used by both `:plugin` and `:cli`.
 */
public object CoreNotarization {
    private val SUBMISSION_ID_REGEX = Regex("""^\s*id:\s*([0-9a-fA-F-]+)\s*$""", RegexOption.MULTILINE)

    /** Extracts the notarization submission UUID from `xcrun notarytool submit` stdout, or null. */
    public fun extractSubmissionId(stdout: String): String? =
        SUBMISSION_ID_REGEX.find(stdout)?.groupValues?.get(1)

    /** Returns `true` when `notarytool submit` exited non-zero or reported `status: Invalid`. */
    public fun isSubmissionInvalid(
        exitCode: Int,
        stdout: String,
    ): Boolean = exitCode != 0 || stdout.contains("status: Invalid")

    /** Builds a consistent diagnostic failure message including submission ID and Apple log if present. */
    public fun failureMessage(
        packageFileName: String,
        submissionId: String?,
        exitCode: Int,
        appleLog: String?,
    ): String =
        buildString {
            appendLine("Notarization failed for '$packageFileName'")
            if (submissionId != null) {
                appendLine("Submission ID: $submissionId")
            }
            appendLine("Exit code: $exitCode")
            if (appleLog != null) {
                appendLine("Apple notarization log:")
                appendLine(appleLog)
            } else if (submissionId != null) {
                appendLine("To fetch the log manually run:")
                appendLine("  xcrun notarytool log $submissionId <the credentials this build notarizes with>")
            }
        }

    /** Recomputes size and SHA-512 in adjacent `*.yml` / `*.yaml` update manifests mentioning [packageFile]. */
    public fun refreshUpdateMetadata(
        packageFile: File,
        logger: NucleusLogger,
    ) {
        val dir = packageFile.parentFile ?: return
        val fileName = packageFile.name
        val newSize = packageFile.length()
        val newHash = UpdateYmlChecksums.sha512Base64(packageFile)

        val ymlFiles = dir.listFiles { f -> f.isFile && (f.extension == "yml" || f.extension == "yaml") } ?: return
        for (ymlFile in ymlFiles) {
            val content = ymlFile.readText()
            if (!content.contains(fileName)) continue

            val updated = UpdateYmlChecksums.updateYamlEntry(content, fileName, newHash, newSize)
            if (updated != content) {
                ymlFile.writeText(updated)
                logger.lifecycle("Updated checksums in ${ymlFile.name} for $fileName")
            }
        }
    }
}
