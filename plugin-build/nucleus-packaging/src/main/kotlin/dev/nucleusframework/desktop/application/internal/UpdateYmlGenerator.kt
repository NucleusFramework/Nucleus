/*
 * Copyright 2020-2022 JetBrains s.r.o. and respective authors and developers.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

package dev.nucleusframework.desktop.application.internal

import dev.nucleusframework.packaging.NucleusLogger
import java.io.File
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Generates electron-builder-compatible auto-update metadata (`latest-*.yml`)
 * for target formats where electron-builder does not produce them natively
 * (e.g. MSI, Portable, AppImage, DEB, RPM, DMG).
 */
public object UpdateYmlGenerator {
    private val SKIP_EXTENSIONS = setOf("yml", "yaml", "blockmap", "json", "sig", "asc", "nsh", "tpl")

    /**
     * Generates the auto-update YML file if it does not already exist.
     *
     * @param artifactExtension when set, only files with this extension are listed.
     */
    public fun generateIfMissing(
        outputDir: File,
        ymlFilename: String,
        version: String,
        logger: NucleusLogger,
        artifactExtension: String? = null,
    ) {
        val ymlFile = File(outputDir, ymlFilename)
        if (ymlFile.exists()) {
            logger.info("Auto-update metadata already exists: ${ymlFile.name}, skipping generation")
            return
        }

        val candidates =
            outputDir
                .listFiles { f ->
                    f.isFile &&
                        !f.name.startsWith(".") &&
                        f.extension.lowercase(Locale.ROOT) !in SKIP_EXTENSIONS &&
                        (artifactExtension == null || f.extension.equals(artifactExtension, ignoreCase = true))
                }?.sortedBy { it.name }
                .orEmpty()
        val installerFiles = currentArtifacts(candidates, version)

        if (installerFiles.isEmpty()) {
            logger.warn("No installer files found in ${outputDir.absolutePath}, skipping update YML generation")
            return
        }

        val releaseDate =
            DateTimeFormatter
                .ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'")
                .withZone(ZoneOffset.UTC)
                .format(Instant.now())

        val firstFile = installerFiles.first()
        val firstHash = UpdateYmlChecksums.sha512Base64(firstFile)
        val filesEntries =
            buildString {
                for (file in installerFiles) {
                    val hash = if (file == firstFile) firstHash else UpdateYmlChecksums.sha512Base64(file)
                    appendLine("  - url: ${file.name}")
                    appendLine("    sha512: $hash")
                    appendLine("    size: ${file.length()}")
                    val blockmap = File(outputDir, "${file.name}.blockmap")
                    if (blockmap.exists()) {
                        appendLine("    blockMapSize: ${blockmap.length()}")
                    }
                }
            }

        val content =
            buildString {
                appendLine("version: $version")
                appendLine("files:")
                append(filesEntries)
                appendLine("path: ${firstFile.name}")
                appendLine("sha512: $firstHash")
                appendLine("releaseDate: '$releaseDate'")
            }

        ymlFile.writeText(content)
        logger.lifecycle("Generated auto-update metadata: ${ymlFile.name}")
    }

    /**
     * Selects the artifacts belonging to [version] among [candidates], or the newest candidate
     * when filenames carry no version token.
     */
    public fun currentArtifacts(
        candidates: List<File>,
        version: String,
    ): List<File> {
        val versioned =
            candidates.filter {
                VERSION_BOUNDARY.replace("{v}", Regex.escape(version)).toRegex().containsMatchIn(it.name)
            }
        if (versioned.isNotEmpty()) return versioned
        return listOfNotNull(candidates.maxByOrNull { it.lastModified() })
    }

    /** [version] as a whole component of a file name: `1.1.0` must not match in `11.1.0` or `1.1.0.1`. */
    private const val VERSION_BOUNDARY = """(?<![\w.]){v}(?![\w]|\.\d)"""
}
