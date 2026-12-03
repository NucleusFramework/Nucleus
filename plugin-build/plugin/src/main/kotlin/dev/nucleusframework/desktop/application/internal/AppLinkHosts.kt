package dev.nucleusframework.desktop.application.internal

import org.gradle.api.GradleException

/** The hosts of `nativeDistributions { appLinks(…) }`, shared by the AppX and macOS packaging. */
internal object AppLinkHosts {
    /** The hosts, lowercased and deduplicated; fails with [GradleException] on invalid host names. */
    fun normalize(declared: List<String>): List<String> =
        try {
            AppLinkHostValidator.normalize(declared)
        } catch (e: IllegalArgumentException) {
            throw GradleException(e.message ?: "Invalid appLinks host", e)
        }
}
