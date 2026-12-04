/*
 * Copyright 2020-2021 JetBrains s.r.o. and respective authors and developers.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

package dev.nucleusframework.desktop.application.internal

import dev.nucleusframework.desktop.application.dsl.JvmApplicationDistributions
import dev.nucleusframework.desktop.application.dsl.TargetFormat
import dev.nucleusframework.internal.utils.OS
import org.gradle.api.provider.Provider

/**
 * The version [targetFormat] is packaged with: the format's own version, then the OS's, then
 * `nativeDistributions.packageVersion`, then `project.version`, then `1.0.0`.
 *
 * Every caller that stamps a version into an artifact goes through this, so they all agree.
 */
internal fun JvmApplicationContext.packageVersionFor(targetFormat: TargetFormat): Provider<String> =
    configuredPackageVersionFor(targetFormat).orElse("1.0.0")

/**
 * [packageVersionFor] without the `1.0.0` default: absent when neither the DSL nor `project.version`
 * sets one. `nucleus-app.properties` uses it so an unconfigured app reports no version at all, which
 * is what keeps an unpackaged run in the updater's dev mode.
 */
internal fun JvmApplicationContext.configuredPackageVersionFor(targetFormat: TargetFormat): Provider<String> =
    project.provider {
        app.nativeDistributions.packageVersionFor(targetFormat)
            ?: project.version.toString().takeIf { it != "unspecified" }
    }

/** The version jpackage stamps into the app image; see [jpackageAppVersion]. */
internal fun JvmApplicationContext.jpackageVersionFor(targetFormat: TargetFormat): Provider<String> =
    packageVersionFor(targetFormat).map { jpackageAppVersion(it, targetFormat.targetOS) }

@Suppress("CyclomaticComplexMethod") // Exhaustive when on TargetFormat enum
private fun JvmApplicationDistributions.packageVersionFor(targetFormat: TargetFormat): String? {
    val formatSpecificVersion: String? =
        when (targetFormat) {
            TargetFormat.RawAppImage -> null
            TargetFormat.Deb -> linux.debPackageVersion
            TargetFormat.Rpm -> linux.rpmPackageVersion
            TargetFormat.Pacman -> linux.pacmanPackageVersion
            TargetFormat.Dmg -> macOS.dmgPackageVersion
            TargetFormat.Pkg -> macOS.pkgPackageVersion
            TargetFormat.Exe -> windows.exePackageVersion
            TargetFormat.Msi -> windows.msiPackageVersion
            TargetFormat.Nsis, TargetFormat.NsisWeb, TargetFormat.Portable,
            TargetFormat.AppX,
            -> windows.exePackageVersion
            TargetFormat.AppImage, TargetFormat.Snap, TargetFormat.Flatpak -> linux.debPackageVersion
            TargetFormat.Zip, TargetFormat.Tar, TargetFormat.SevenZ -> null
        }
    val osSpecificVersion: String? =
        when (targetFormat.targetOS) {
            OS.Linux -> linux.packageVersion
            OS.MacOS -> macOS.packageVersion
            OS.Windows -> windows.packageVersion
        }
    return formatSpecificVersion
        ?: osSpecificVersion
        ?: packageVersion
}

internal fun JvmApplicationContext.packageBuildVersionFor(targetFormat: TargetFormat): Provider<String> =
    project.provider {
        app.nativeDistributions.packageBuildVersionFor(targetFormat)
            // Fall back to the version jpackage stamps as CFBundleShortVersionString:
            // CFBundleVersion must be numeric too.
            ?: jpackageVersionFor(targetFormat).get()
    }

private fun JvmApplicationDistributions.packageBuildVersionFor(targetFormat: TargetFormat): String? {
    if (targetFormat.targetOS != OS.MacOS) return null

    val formatSpecificVersion: String? =
        when (targetFormat) {
            TargetFormat.Dmg -> macOS.dmgPackageBuildVersion
            TargetFormat.Pkg -> macOS.pkgPackageBuildVersion
            else -> null
        }
    val osSpecificVersion: String? = macOS.packageBuildVersion
    return formatSpecificVersion
        ?: osSpecificVersion
}
