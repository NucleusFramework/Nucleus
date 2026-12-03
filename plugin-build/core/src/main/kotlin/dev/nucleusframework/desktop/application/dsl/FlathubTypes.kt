@file:Suppress("MatchingDeclarationName")

package dev.nucleusframework.desktop.application.dsl

import java.io.Serializable

/** A Flathub architecture: its Flatpak name and the `{arch}` of an archive URL template. */
enum class FlathubArch(
    val flatpakArch: String,
    val archiveArch: String,
) {
    X86_64("x86_64", "x64"),
    AARCH64("aarch64", "arm64"),
}

/** A store screenshot entry for Flathub AppStream metainfo. */
data class FlathubScreenshot(
    val url: String,
    val caption: String?,
) : Serializable {
    /** Serialization constants. */
    companion object {
        private const val serialVersionUID: Long = 1L
    }
}
