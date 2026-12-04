package dev.nucleusframework.desktop.application.internal

import dev.nucleusframework.internal.utils.OS
import dev.nucleusframework.packaging.InternalNucleusPackagingApi

/**
 * [version] in a form `jpackage` accepts on [os].
 *
 * `jpackage` on Windows and macOS takes numeric components only and rejects SemVer pre-release and
 * build metadata (`2.3.5-beta.7` fails with "invalid component [5-beta.7]"), so the suffix is
 * dropped there. `jpackage` on Linux accepts it, so the version passes through unchanged.
 */
@InternalNucleusPackagingApi
public fun jpackageAppVersion(
    version: String,
    os: OS,
): String =
    when (os) {
        OS.Linux -> version
        OS.Windows, OS.MacOS -> version.withoutSemVerSuffix()
    }

/** The `MAJOR.MINOR.PATCH` release part of a SemVer version, without pre-release or build metadata. */
@InternalNucleusPackagingApi
public fun String.withoutSemVerSuffix(): String = substringBefore('-').substringBefore('+')
