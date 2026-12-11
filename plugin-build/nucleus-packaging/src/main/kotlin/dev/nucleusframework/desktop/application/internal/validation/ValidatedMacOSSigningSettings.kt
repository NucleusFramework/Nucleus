/*
 * Copyright 2020-2021 JetBrains s.r.o. and respective authors and developers.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

package dev.nucleusframework.desktop.application.internal.validation

import dev.nucleusframework.internal.utils.OS
import dev.nucleusframework.internal.utils.currentOS
import dev.nucleusframework.packaging.ExperimentalNucleusPackagingApi
import dev.nucleusframework.packaging.MacOSSigningConfig
import java.io.File

private const val ERR_PREFIX = "Signing settings error:"
private const val BUNDLE_ID_ERR_PREFIX = "macOS settings error:"
private const val BUNDLE_ID_FORMAT =
    "bundleID may only contain alphanumeric characters (A-Z, a-z, 0-9), hyphen (-) and period (.) characters"
private val BUNDLE_ID_REGEX = Regex("[A-Za-z0-9-.]+")
private val TEAM_ID_REGEX = Regex("\\(([A-Z0-9]+)\\)\\s*$")

private val APPLE_CERTIFICATE_PREFIXES =
    listOf(
        "Developer ID Application: ",
        "3rd Party Mac Developer Application: ",
        "Developer ID Installer: ",
        "3rd Party Mac Developer Installer: ",
    )

/** Validated macOS code signing settings ready for `codesign` and `jpackage`. */
internal data class ValidatedMacOSSigningSettings(
    val bundleID: String,
    val identity: String,
    val keychain: File?,
    val prefix: String,
    private val appStore: Boolean,
) {
    /** Full certificate common name including its Apple certificate-type prefix. */
    val fullDeveloperID: String
        get() {
            val developerIdPrefix = "Developer ID Application: "
            val thirdPartyMacDeveloperPrefix = "3rd Party Mac Developer Application: "
            return when {
                identity.startsWith(developerIdPrefix) -> identity
                identity.startsWith(thirdPartyMacDeveloperPrefix) -> identity
                else -> (if (!appStore) developerIdPrefix else thirdPartyMacDeveloperPrefix) + identity
            }
        }

    /** Identity with all known certificate-type prefixes stripped. */
    val bareIdentityName: String
        get() = identity.stripAppleCertificatePrefix()

    /** Team ID extracted from the identity string, e.g. `"NAME (XXXXXXX)"` -> `"XXXXXXX"`. */
    val teamID: String?
        get() = TEAM_ID_REGEX.find(identity.trim())?.groupValues?.get(1)
}

/** Validates [bundleID] for macOS packaging and returns it unchanged. */
internal fun validateMacBundleId(bundleID: String?): String {
    check(!bundleID.isNullOrEmpty()) {
        """|$BUNDLE_ID_ERR_PREFIX bundleID is empty or null. To specify:
           |  * Use 'nativeDistributions.macOS.bundleID' DSL property;
           |  * $BUNDLE_ID_FORMAT;
           |  * Use reverse DNS notation (e.g. "com.mycompany.myapp");
           |
        """.trimMargin()
    }
    check(BUNDLE_ID_REGEX.matches(bundleID)) { "$BUNDLE_ID_ERR_PREFIX $BUNDLE_ID_FORMAT" }
    return bundleID
}

/**
 * Validates [signing] together with [bundleID] and [appStore], resolving any relative keychain
 * path against [keychainSearchDirs].
 */
@OptIn(ExperimentalNucleusPackagingApi::class)
internal fun validateMacOSSigningSettings(
    signing: MacOSSigningConfig,
    bundleID: String?,
    appStore: Boolean,
    keychainSearchDirs: List<File> = emptyList(),
    targetOs: OS = currentOS,
): ValidatedMacOSSigningSettings {
    check(targetOs == OS.MacOS) { "$ERR_PREFIX macOS was expected, actual OS is $targetOs" }

    val validatedBundleID = validateMacBundleId(bundleID)
    val signPrefix =
        signing.prefix?.takeIf { it.isNotBlank() }
            ?: (validatedBundleID.substringBeforeLast(".") + ".").takeIf { validatedBundleID.contains('.') }
            ?: error(
                """|$ERR_PREFIX Could not infer signing prefix. To specify:
                   |  * Set bundleID to reverse DNS notation (e.g. "com.mycompany.myapp");
                   |  * Use 'compose.desktop.mac.signing.prefix' Gradle property;
                   |  * Use 'nativeDistributions.macOS.signing.prefix' DSL property;
                """.trimMargin(),
            )
    val signIdentity =
        signing.identity?.takeIf { it.isNotBlank() }
            ?: error(
                """|$ERR_PREFIX signing identity is null or empty. To specify:
                   |  * Use 'compose.desktop.mac.signing.identity' Gradle property;
                   |  * Use 'nativeDistributions.macOS.signing.identity' DSL property;
                """.trimMargin(),
            )
    val keychainPath = signing.keychain?.takeIf { it.isNotBlank() }
    val keychainFile =
        if (keychainPath != null) {
            val candidates =
                buildList {
                    val raw = File(keychainPath)
                    if (raw.isAbsolute) add(raw)
                    keychainSearchDirs.forEach { dir -> add(dir.resolve(keychainPath)) }
                    add(raw)
                }
            checkNotNull(candidates.firstOrNull { it.exists() }) {
                "$ERR_PREFIX could not find the specified keychain: $keychainPath"
            }
        } else {
            null
        }

    return ValidatedMacOSSigningSettings(
        bundleID = validatedBundleID,
        identity = signIdentity,
        keychain = keychainFile,
        prefix = signPrefix,
        appStore = appStore,
    )
}

/**
 * Strips a known certificate-type prefix (`"Developer ID Application: "`,
 * `"3rd Party Mac Developer Installer: "`, ...) from a signing identity, leaving the bare
 * `"NAME (TEAMID)"` qualifier.
 */
internal fun String.stripAppleCertificatePrefix(): String =
    APPLE_CERTIFICATE_PREFIXES.firstOrNull { startsWith(it) }?.let { removePrefix(it) } ?: this
