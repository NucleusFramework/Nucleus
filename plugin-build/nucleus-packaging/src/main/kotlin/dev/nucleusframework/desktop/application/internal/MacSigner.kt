/*
 * Copyright 2020-2021 JetBrains s.r.o. and respective authors and developers.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

package dev.nucleusframework.desktop.application.internal

import dev.nucleusframework.desktop.application.internal.validation.ValidatedMacOSSigningSettings
import dev.nucleusframework.internal.utils.Arch
import dev.nucleusframework.internal.utils.MacUtils
import dev.nucleusframework.internal.utils.currentArch
import dev.nucleusframework.packaging.ExperimentalNucleusPackagingApi
import dev.nucleusframework.packaging.ProcessExecutor
import java.io.File
import java.util.regex.Pattern
import kotlin.io.path.isExecutable

private const val HEX_DIGITS_PER_BYTE = 2
private const val HEX_RADIX = 16

/** Signs and unsigns macOS Mach-O binaries, dylibs, and bundles via `codesign`. */
@OptIn(ExperimentalNucleusPackagingApi::class)
internal abstract class MacSigner(
    protected val processExecutor: ProcessExecutor,
) {
    /**
     * Signs [file]. If [entitlements] is provided, executables are signed with entitlements; set
     * [forceEntitlements] to `true` to apply [entitlements] regardless of file type.
     */
    abstract fun sign(
        file: File,
        entitlements: File? = null,
        forceEntitlements: Boolean = false,
    )

    /** Removes any existing code signature from [file]. */
    fun unsign(file: File) {
        runCodesign(listOf("-vvvv", "--remove-signature", file.absolutePath))
    }

    /** Validated signing configuration, or `null` for ad-hoc/no-certificate signing. */
    abstract val settings: ValidatedMacOSSigningSettings?

    protected fun runCodesign(args: List<String>) {
        val result = processExecutor.exec(listOf(MacUtils.codesign.absolutePath) + args, null, emptyMap())
        if (!result.succeeded) {
            error("codesign failed (exit=${result.exitCode}): ${result.output.trim()}")
        }
    }
}

/** Ad-hoc macOS signer (unsigns on Intel, ad-hoc signs with `-` on Apple Silicon). */
@OptIn(ExperimentalNucleusPackagingApi::class)
internal class NoCertificateSigner(
    processExecutor: ProcessExecutor,
    private val arch: Arch = currentArch,
) : MacSigner(processExecutor) {
    override fun sign(
        file: File,
        entitlements: File?,
        forceEntitlements: Boolean,
    ) {
        unsign(file)
        if (arch == Arch.Arm64) {
            // Apple Silicon requires binaries to be signed; ad-hoc signatures suffice locally.
            val args =
                buildList {
                    addAll(listOf("-vvvv", "--sign", "-", "--options", "runtime", "--force"))
                    if (entitlements != null) {
                        add("--entitlements")
                        add(entitlements.absolutePath)
                    }
                    add(file.absolutePath)
                }
            runCodesign(args)
        }
    }

    override val settings: ValidatedMacOSSigningSettings?
        get() = null
}

/** Certificate-backed macOS signer resolving a Developer ID or Mac App Store identity. */
@OptIn(ExperimentalNucleusPackagingApi::class)
internal class MacSignerImpl(
    override val settings: ValidatedMacOSSigningSettings,
    processExecutor: ProcessExecutor,
) : MacSigner(processExecutor) {
    private var signKeyValue: String? = null

    override fun sign(
        file: File,
        entitlements: File?,
        forceEntitlements: Boolean,
    ) {
        val signKey = signKeyValue ?: resolveSigningKey().also { signKeyValue = it }
        unsign(file)
        val effectiveEntitlements = entitlements?.takeIf { forceEntitlements || file.toPath().isExecutable() }
        val args =
            buildList {
                addAll(listOf("-vvvv", "--timestamp", "--options", "runtime", "--force"))
                addAll(listOf("--prefix", settings.prefix))
                addAll(listOf("--sign", signKey))
                settings.keychain?.let {
                    add("--keychain")
                    add(it.absolutePath)
                }
                effectiveEntitlements?.let {
                    add("--entitlements")
                    add(it.absolutePath)
                }
                add(file.absolutePath)
            }
        runCodesign(args)
    }

    private fun resolveSigningKey(): String {
        val cmd =
            listOfNotNull(
                MacUtils.security.absolutePath,
                "find-certificate",
                "-a",
                "-c",
                settings.fullDeveloperID,
                settings.keychain?.absolutePath,
            )
        val result = processExecutor.exec(cmd, null, emptyMap())
        if (!result.succeeded) {
            error("security find-certificate failed (exit=${result.exitCode}): ${result.output.trim()}")
        }
        return matchCertificates(result.stdout)
    }

    private fun matchCertificates(certificates: String): String {
        val regex = Pattern.compile("\"alis\"<blob>=(0x[0-9A-F]+)?\\s*\"([^\"]+)\"")
        val m = regex.matcher(certificates)
        if (!m.find()) {
            val keychainPath = settings.keychain?.absolutePath
            error(
                "Could not find certificate for '${settings.identity}'" +
                    " in keychain [${keychainPath.orEmpty()}]",
            )
        }
        val hexEncoded = m.group(1)
        return if (hexEncoded.isNullOrBlank()) {
            val result = m.group(2)
            if (m.find()) {
                error(
                    "Multiple matching certificates are found for '${settings.fullDeveloperID}'. " +
                        "Please specify keychain containing unique matching certificate.",
                )
            }
            result
        } else {
            hexEncoded
                .removePrefix("0x")
                .chunked(HEX_DIGITS_PER_BYTE)
                .map { it.toInt(HEX_RADIX).toByte() }
                .toByteArray()
                .toString(Charsets.UTF_8)
        }
    }
}
