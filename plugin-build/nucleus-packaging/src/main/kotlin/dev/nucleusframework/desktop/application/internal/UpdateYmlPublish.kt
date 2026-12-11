/*
 * Copyright 2020-2022 JetBrains s.r.o. and respective authors and developers.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

package dev.nucleusframework.desktop.application.internal

import dev.nucleusframework.packaging.InternalNucleusPackagingApi
import java.io.File

/**
 * Pure helpers for merging and publishing per-format electron-builder auto-update manifests.
 */
@InternalNucleusPackagingApi
public object UpdateYmlPublish {
    /** Environment variable that overrides the publish mode (matches electron-builder's `--publish`). */
    @InternalNucleusPackagingApi
    public const val PUBLISH_MODE_ENV: String = "NUCLEUS_PUBLISH_MODE"

    private val CI_TAG_ENV_VARS =
        listOf(
            "TRAVIS_TAG",
            "APPVEYOR_REPO_TAG_NAME",
            "CIRCLE_TAG",
            "BITRISE_GIT_TAG",
            "CI_COMMIT_TAG",
            "CI_BUILD_TAG",
        )

    /** A merged manifest plus the filename it should be written/uploaded under. */
    internal data class MergedManifest(
        val fileName: String,
        val content: String,
    )

    /**
     * Resolves the electron-builder publish mode: `never` when no provider is enabled,
     * otherwise env var > property/flag > DSL/config value.
     */
    @InternalNucleusPackagingApi
    public fun resolvePublishFlag(
        anyProviderEnabled: Boolean,
        envValue: String?,
        propValue: String?,
        dslValue: String,
    ): String {
        if (!anyProviderEnabled) return "never"
        if (!envValue.isNullOrBlank()) return envValue
        if (!propValue.isNullOrBlank()) return propValue
        return dslValue
    }

    /**
     * Whether Nucleus should upload the merged manifest given [publishFlag] and [ciEnv].
     */
    @InternalNucleusPackagingApi
    public fun shouldPublish(
        publishFlag: String,
        ciEnv: Map<String, String?>,
    ): Boolean =
        when (publishFlag) {
            "always" -> true
            "never" -> false
            else -> hasCiTag(ciEnv)
        }

    /** Detects whether [ciEnv] indicates the build was triggered by a git tag. */
    internal fun hasCiTag(ciEnv: Map<String, String?>): Boolean {
        if (CI_TAG_ENV_VARS.any { !ciEnv[it].isNullOrBlank() }) return true
        val githubRef = ciEnv["GITHUB_REF"]
        return githubRef != null && githubRef.startsWith("refs/tags/")
    }

    /** Builds the S3 object key for [fileName] under the optional [pathPrefix]. */
    internal fun s3Key(
        pathPrefix: String?,
        fileName: String,
    ): String {
        val prefix = pathPrefix?.trim()?.trim('/').orEmpty()
        return if (prefix.isEmpty()) fileName else "$prefix/$fileName"
    }

    /** Deletes the update manifests in [outputDir], so a new packaging run cannot inherit stale ones. */
    internal fun deleteManifests(outputDir: File) {
        outputDir.listFiles()?.filter { it.isFile && UPDATE_YML_NAME.matches(it.name) }?.forEach(File::delete)
    }

    /**
     * Discovers per-format `<channel><osSuffix>.yml` manifests across [outputDirs] and merges
     * those sharing a filename into a single manifest each.
     */
    internal fun discoverAndMerge(outputDirs: List<File>): List<MergedManifest> {
        val byName = LinkedHashMap<String, MutableList<String>>()
        for (dir in outputDirs) {
            val ymls = dir.listFiles()?.filter { it.isFile && UPDATE_YML_NAME.matches(it.name) }.orEmpty()
            for (yml in ymls.sortedBy { it.name }) {
                byName.getOrPut(yml.name) { mutableListOf() }.add(yml.readText())
            }
        }
        return byName.map { (name, contents) ->
            val content = if (contents.size == 1) contents.single() else UpdateYmlMerger.merge(contents)
            MergedManifest(name, content)
        }
    }

    private val UPDATE_YML_NAME = Regex("""^(latest|beta|alpha)(-mac|-linux)?\.yml$""")
}
