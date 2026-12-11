package dev.nucleusframework.desktop.application.internal

import dev.nucleusframework.internal.utils.MacUtils
import dev.nucleusframework.packaging.NucleusLogger
import dev.nucleusframework.packaging.ProcessExecutor
import java.io.File

// Lowest actool (Xcode 26) able to compile Liquid Glass `.icon` assets.
private const val MIN_ACTOOL_MAJOR_VERSION = 26.0

internal class MacAssetsTool(
    private val processExecutor: ProcessExecutor,
    private val logger: NucleusLogger,
) {
    fun compileAssets(
        iconDir: File,
        workingDir: File,
        minimumSystemVersion: String?,
    ): File {
        val toolVersion = checkAssetsToolVersion(workingDir)
        logger.info("compile mac assets is starting, supported actool version:$toolVersion")

        val result =
            processExecutor.exec(
                command =
                    listOf(
                        MacUtils.xcrun.absolutePath,
                        "actool",
                        iconDir.absolutePath,
                        "--compile",
                        workingDir.absolutePath,
                        "--app-icon",
                        iconDir.name.removeSuffix(".icon"),
                        "--enable-on-demand-resources",
                        "NO",
                        "--development-region",
                        "en",
                        "--target-device",
                        "mac",
                        "--platform",
                        "macosx",
                        "--enable-icon-stack-fallback-generation=disabled",
                        "--include-all-app-icons",
                        "--minimum-deployment-target",
                        minimumSystemVersion ?: "10.13",
                        "--output-partial-info-plist",
                        "/dev/null",
                    ),
                workingDir = null,
                environment = emptyMap(),
            )

        if (!result.succeeded) {
            error("Could not compile the layered icons directory into Assets.car.")
        }
        if (!assetsFile(workingDir).exists()) {
            error("Could not find Assets.car in the working directory.")
        }
        return workingDir.resolve("Assets.car")
    }

    fun assetsFile(workingDir: File): File = workingDir.resolve("Assets.car")

    private fun checkAssetsToolVersion(workingDir: File): String {
        val result =
            processExecutor.exec(
                command = listOf(MacUtils.xcrun.absolutePath, "actool", "--version"),
                workingDir = null,
                environment = emptyMap(),
            )
        val outputContent = result.stdout

        if (!result.succeeded) {
            error(
                "Could not get actool version: Command `xcrun actool -version` exited with code " +
                    "${result.exitCode}\nStdOut: $outputContent\n",
            )
        }

        val versionString = extractShortBundleVersion(workingDir, outputContent)
        if (versionString.isBlank()) {
            error(
                "Could not extract short-bundle-version from actool output: '$outputContent'. " +
                    "Assuming it meets requirements.",
            )
        }

        val majorVersion =
            versionString
                .split(".")
                .firstOrNull()
                ?.toIntOrNull()
                ?: error(
                    "Could not get actool major version from version string '$versionString' . " +
                        "Output was: '$outputContent'. Assuming it meets requirements.",
                )

        if (majorVersion < MIN_ACTOOL_MAJOR_VERSION) {
            error(
                "Unsupported actool version: $versionString. " +
                    "Version $MIN_ACTOOL_MAJOR_VERSION or higher is required. " +
                    "Please update your Xcode Command Line Tools.",
            )
        }
        return versionString
    }

    @Suppress("TooGenericExceptionCaught")
    private fun extractShortBundleVersion(
        workingDir: File,
        actoolVersionOutput: String,
    ): String {
        workingDir.mkdirs()
        val tempPlist = workingDir.resolve("actool-version.plist")
        return try {
            tempPlist.writeText(actoolVersionOutput)
            val result =
                processExecutor.exec(
                    command =
                        listOf(
                            MacUtils.plutil.absolutePath,
                            "-extract",
                            "com\\.apple\\.actool\\.version.short-bundle-version",
                            "raw",
                            "-expect",
                            "string",
                            "-o",
                            "-",
                            tempPlist.absolutePath,
                        ),
                    workingDir = null,
                    environment = emptyMap(),
                )
            if (!result.succeeded) {
                error("Could not check actool version. Error: ${result.output.trim()}")
            }
            result.stdout.trim()
        } catch (e: Exception) {
            error("Could not check actool version. Error: ${e.message}")
        } finally {
            tempPlist.delete()
        }
    }
}
