@file:Suppress("MatchingDeclarationName")

package dev.nucleusframework.desktop.application.dsl

import java.io.Serializable

/** A Flathub architecture: its Flatpak name and the `{arch}` of an archive URL template. */
public enum class FlathubArch(
    public val flatpakArch: String,
    public val archiveArch: String,
) {
    X86_64("x86_64", "x64"),
    AARCH64("aarch64", "arm64"),
}

/** A store screenshot entry for Flathub AppStream metainfo. */
public data class FlathubScreenshot(
    val url: String,
    val caption: String?,
) : Serializable {
    /** Serialization constants. */
    public companion object {
        private const val serialVersionUID: Long = 1L
    }
}
