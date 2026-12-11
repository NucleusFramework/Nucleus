/*
 * Copyright 2020-2022 JetBrains s.r.o. and respective authors and developers.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

package dev.nucleusframework.desktop.application.dsl

import dev.nucleusframework.internal.utils.OS
import dev.nucleusframework.internal.utils.currentOS
import dev.nucleusframework.packaging.InternalNucleusPackagingApi

/** The tool that produces a [TargetFormat]. */
public enum class PackagingBackend {
    /** App-image creation only (jpackage). */
    JPACKAGE,

    /** Full packaging via electron-builder --prepackaged. */
    ELECTRON_BUILDER,
}

/** A package format the application can be distributed as, the OS it is built on and the [backend] building it. */
public enum class TargetFormat(
    public val id: String,
    @property:InternalNucleusPackagingApi
    public val targetOS: OS,
    public val backend: PackagingBackend,
) {
    // --- Formats using jpackage (app-image only) ---
    RawAppImage("app-image", currentOS, PackagingBackend.JPACKAGE),

    // --- Existing formats migrated to electron-builder ---
    Pkg("pkg", OS.MacOS, PackagingBackend.ELECTRON_BUILDER),
    Deb("deb", OS.Linux, PackagingBackend.ELECTRON_BUILDER),
    Rpm("rpm", OS.Linux, PackagingBackend.ELECTRON_BUILDER),
    Dmg("dmg", OS.MacOS, PackagingBackend.ELECTRON_BUILDER),
    Exe("exe", OS.Windows, PackagingBackend.ELECTRON_BUILDER),
    Msi("msi", OS.Windows, PackagingBackend.ELECTRON_BUILDER),

    // --- New formats (electron-builder only) ---
    Nsis("nsis", OS.Windows, PackagingBackend.ELECTRON_BUILDER),
    NsisWeb("nsis-web", OS.Windows, PackagingBackend.ELECTRON_BUILDER),
    Portable("portable", OS.Windows, PackagingBackend.ELECTRON_BUILDER),
    AppX("appx", OS.Windows, PackagingBackend.ELECTRON_BUILDER),
    AppImage("AppImage", OS.Linux, PackagingBackend.ELECTRON_BUILDER),
    Pacman("pacman", OS.Linux, PackagingBackend.ELECTRON_BUILDER),
    Snap("snap", OS.Linux, PackagingBackend.ELECTRON_BUILDER),
    Flatpak("flatpak", OS.Linux, PackagingBackend.ELECTRON_BUILDER),
    Zip("zip", currentOS, PackagingBackend.ELECTRON_BUILDER),
    Tar("tar.gz", currentOS, PackagingBackend.ELECTRON_BUILDER),
    SevenZ("7z", currentOS, PackagingBackend.ELECTRON_BUILDER),
    ;

    public val isCompatibleWithCurrentOS: Boolean by lazy { isCompatibleWith(currentOS) }

    /**
     * Whether this format was always built through the sandboxed pipeline. PKG no longer is: it
     * depends on `macOS { pkg { appStore } }`, which this property cannot see.
     */
    @Deprecated(
        "A PKG is a store format only when macOS { pkg { appStore = true } }, so the answer is no " +
            "longer a property of the format alone. Branch on the DSL instead.",
        level = DeprecationLevel.ERROR,
    )
    public val isStoreFormat: Boolean
        get() = this == Pkg || this == AppX || this == Flatpak

    /**
     * Whether this format supports auto-update but electron-builder does not generate latest-*.yml for it.
     * electron-builder natively generates yml for: NSIS, NSIS-Web, DMG, AppImage, DEB, RPM.
     * This property is true only for formats that need Nucleus to generate it: MSI and Portable.
     */
    public val needsPluginUpdateYml: Boolean
        get() = this == Msi || this == Portable

    /**
     * The extension of the artifact listed in this format's update manifest, for the formats whose
     * manifest Nucleus writes itself when electron-builder did not. `null` for formats without a
     * self-contained artifact to list (NSIS-Web's packages live on its publish host).
     */
    public val updateArtifactExtension: String?
        get() =
            when (this) {
                Nsis, Exe, Portable -> "exe"
                Msi -> "msi"
                Dmg -> "dmg"
                AppImage -> "AppImage"
                Deb -> "deb"
                Rpm -> "rpm"
                Zip -> if (targetOS == OS.MacOS) "zip" else null
                else -> null
            }

    /**
     * Whether this format publishes a per-channel auto-update manifest (`<channel><osSuffix>.yml`),
     * generated either by electron-builder or by Nucleus ([needsPluginUpdateYml]).
     */
    public val producesUpdateManifest: Boolean
        get() =
            when (this) {
                Exe, Nsis, NsisWeb, Msi, Portable, Dmg, AppImage, Deb, Rpm -> true
                // electron-builder treats ZIP as auto-updatable only on macOS (Squirrel.Mac).
                Zip -> targetOS == OS.MacOS
                else -> false
            }

    /** Returns the auto-update YML filename for this format and channel. */
    public fun updateYmlFilename(channel: ReleaseChannel): String {
        val prefix = channel.id
        val suffix =
            when (targetOS) {
                OS.Windows -> ""
                OS.MacOS -> "-mac"
                OS.Linux -> "-linux"
            }
        return "$prefix$suffix.yml"
    }

    /** Returns true when this format targets [os]. */
    @InternalNucleusPackagingApi
    public fun isCompatibleWith(os: OS): Boolean = os == targetOS

    public val outputDirName: String
        get() = if (this == RawAppImage) "app" else id

    public val fileExt: String
        get() {
            check(this != RawAppImage) { "$this cannot have a file extension" }
            return ".$id"
        }

    /**
     * The electron-builder target name used in CLI arguments.
     * Maps this format to the target identifier expected by electron-builder.
     */
    public val electronBuilderTarget: String
        get() =
            when (this) {
                Exe, Nsis -> "nsis"
                NsisWeb -> "nsis-web"
                Tar -> "tar.gz"
                SevenZ -> "7z"
                RawAppImage -> error("RawAppImage uses jpackage, not electron-builder")
                else -> id
            }

    /** Companion parser for CLI flags and config tokens. */
    public companion object {
        /** Parses a format token such as `deb`, `tar.gz`, `tar`, `appimage`, `dmg`, `nsis`. */
        public fun parse(token: String): TargetFormat {
            val normalized = token.trim().lowercase()
            return when (normalized) {
                "rawappimage", "app-image", "appimage-raw" -> RawAppImage
                "tar", "tar.gz", "targz" -> Tar
                "7z", "sevenz" -> SevenZ
                "nsis-web", "nsisweb" -> NsisWeb
                else ->
                    entries.firstOrNull {
                        it.id.equals(normalized, ignoreCase = true) ||
                            it.name.equals(normalized, ignoreCase = true)
                    } ?: error("Unknown target format '$token'. Valid: ${entries.joinToString { it.id }}")
            }
        }
    }
}
