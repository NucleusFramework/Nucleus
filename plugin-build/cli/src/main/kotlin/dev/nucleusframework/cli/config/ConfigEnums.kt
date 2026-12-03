package dev.nucleusframework.cli.config

import dev.nucleusframework.cli.core.HostOs
import dev.nucleusframework.cli.core.OsUtils
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Supported package distribution formats (100% parity with Nucleus Gradle plugin). */
@Serializable
enum class TargetFormat(
    val id: String,
    val fixedOs: HostOs?,
) {
    @SerialName("app-image")
    RawAppImage("app-image", null),

    @SerialName("pkg")
    Pkg("pkg", HostOs.MacOS),

    @SerialName("deb")
    Deb("deb", HostOs.Linux),

    @SerialName("rpm")
    Rpm("rpm", HostOs.Linux),

    @SerialName("dmg")
    Dmg("dmg", HostOs.MacOS),

    @SerialName("exe")
    Exe("exe", HostOs.Windows),

    @SerialName("msi")
    Msi("msi", HostOs.Windows),

    @SerialName("nsis")
    Nsis("nsis", HostOs.Windows),

    @SerialName("nsis-web")
    NsisWeb("nsis-web", HostOs.Windows),

    @SerialName("portable")
    Portable("portable", HostOs.Windows),

    @SerialName("appx")
    AppX("appx", HostOs.Windows),

    @SerialName("AppImage")
    AppImage("AppImage", HostOs.Linux),

    @SerialName("pacman")
    Pacman("pacman", HostOs.Linux),

    @SerialName("snap")
    Snap("snap", HostOs.Linux),

    @SerialName("flatpak")
    Flatpak("flatpak", HostOs.Linux),

    @SerialName("zip")
    Zip("zip", null),

    @SerialName("tar.gz")
    Tar("tar.gz", null),

    @SerialName("7z")
    SevenZ("7z", null),
    ;

    /** Effective target OS (host OS for OS-agnostic archive formats). */
    val targetOs: HostOs
        get() = fixedOs ?: OsUtils.currentOs

    /** True when this format can be produced on the current host OS. */
    val isCompatibleWithCurrentOs: Boolean
        get() = targetOs == OsUtils.currentOs

    /** Electron-builder target string passed via CLI / config. */
    val electronBuilderTarget: String
        get() =
            when (this) {
                Exe, Nsis -> "nsis"
                NsisWeb -> "nsis-web"
                Tar -> "tar.gz"
                SevenZ -> "7z"
                RawAppImage -> error("RawAppImage uses jpackage, not electron-builder")
                else -> id
            }

    /** Runtime `nucleus.executable.type` marker value written to launcher `.cfg` or marker file. */
    val executableTypeValue: String
        get() =
            when (this) {
                RawAppImage -> "dev"
                AppImage -> "appimage"
                Tar -> "tar"
                else -> id
            }

    /** Artifact extension listed in update manifests, or null when not auto-updatable. */
    val updateArtifactExtension: String?
        get() =
            when (this) {
                Nsis, Exe, Portable -> "exe"
                Msi -> "msi"
                Dmg -> "dmg"
                AppImage -> "AppImage"
                Deb -> "deb"
                Rpm -> "rpm"
                Zip -> if (targetOs == HostOs.MacOS) "zip" else null
                else -> null
            }

    /** True when this format produces an auto-update manifest (`<channel><os>.yml`). */
    val producesUpdateManifest: Boolean
        get() =
            when (this) {
                Exe, Nsis, NsisWeb, Msi, Portable, Dmg, AppImage, Deb, Rpm -> true
                Zip -> targetOs == HostOs.MacOS
                else -> false
            }

    /** Output sub-directory name matching the Gradle plugin layout. */
    val outputDirName: String
        get() = if (this == RawAppImage) "app" else id

    /** Returns the auto-update YML filename for this format and [channel]. */
    fun updateYmlFilename(channel: ReleaseChannel): String {
        val suffix =
            when (targetOs) {
                HostOs.Windows -> ""
                HostOs.MacOS -> "-mac"
                HostOs.Linux -> "-linux"
            }
        return "${channel.id}$suffix.yml"
    }

    /** Companion lookup helper accepting case-insensitive format aliases. */
    companion object {
        /** Parses a format token such as `deb`, `tar.gz`, `tar`, `appimage`, `dmg`, `nsis`. */
        fun parse(token: String): TargetFormat {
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

/** HotSpot garbage collector choices for JVM distributions. */
@Serializable
enum class GarbageCollector(
    val jvmArgs: List<String>,
) {
    @SerialName("serial")
    Serial(listOf("-XX:+UseSerialGC")),

    @SerialName("parallel")
    Parallel(listOf("-XX:+UseParallelGC")),

    @SerialName("g1")
    G1(listOf("-XX:+UseG1GC")),

    @SerialName("z")
    Z(listOf("-XX:+UseZGC")),

    @SerialName("shenandoah")
    Shenandoah(listOf("-XX:+UseShenandoahGC")),
}

/** Electron-builder archive compression levels. */
@Serializable
enum class CompressionLevel(
    val id: String,
) {
    @SerialName("store")
    Store("store"),

    @SerialName("normal")
    Normal("normal"),

    @SerialName("maximum")
    Maximum("maximum"),
}

/** Auto-update release channel identifier. */
@Serializable
enum class ReleaseChannel(
    val id: String,
) {
    @SerialName("latest")
    Latest("latest"),

    @SerialName("beta")
    Beta("beta"),

    @SerialName("alpha")
    Alpha("alpha"),
}

/** GitHub release visibility type. */
@Serializable
enum class ReleaseType(
    val id: String,
) {
    @SerialName("draft")
    Draft("draft"),

    @SerialName("prerelease")
    Prerelease("prerelease"),

    @SerialName("release")
    Release("release"),
}

/** Electron-builder publish trigger policy. */
@Serializable
enum class PublishMode(
    val id: String,
) {
    @SerialName("never")
    Never("never"),

    @SerialName("onTag")
    OnTag("onTag"),

    @SerialName("onTagOrDraft")
    OnTagOrDraft("onTagOrDraft"),

    @SerialName("always")
    Always("always"),
}

/** Windows Authenticode signing digest algorithms. */
@Serializable
enum class SigningAlgorithm(
    val id: String,
) {
    @SerialName("sha256")
    Sha256("sha256"),

    @SerialName("sha1")
    Sha1("sha1"),
}

/** macOS DMG image formats. */
@Serializable
enum class DmgFormat(
    val id: String,
) {
    @SerialName("UDZO")
    UDZO("UDZO"),

    @SerialName("ULFO")
    ULFO("ULFO"),

    @SerialName("ULMO")
    ULMO("ULMO"),

    @SerialName("UDBZ")
    UDBZ("UDBZ"),

    @SerialName("UDRO")
    UDRO("UDRO"),

    @SerialName("UDRW")
    UDRW("UDRW"),
}

/** macOS DMG window item entry types. */
@Serializable
enum class DmgContentType(
    val id: String,
) {
    @SerialName("file")
    File("file"),

    @SerialName("link")
    Link("link"),

    @SerialName("dir")
    Dir("dir"),
}

/** Linux Snap confinement levels. */
@Serializable
enum class SnapConfinement(
    val id: String,
) {
    @SerialName("strict")
    Strict("strict"),

    @SerialName("classic")
    Classic("classic"),

    @SerialName("devmode")
    Devmode("devmode"),
}

/** Linux Snap release grades. */
@Serializable
enum class SnapGrade(
    val id: String,
) {
    @SerialName("stable")
    Stable("stable"),

    @SerialName("devel")
    Devel("devel"),
}

/** Linux Snap squashfs compression methods. */
@Serializable
enum class SnapCompression(
    val id: String,
) {
    @SerialName("xz")
    Xz("xz"),

    @SerialName("lzo")
    Lzo("lzo"),

    @SerialName("zstd")
    Zstd("zstd"),
}

/** Flathub target architectures. */
@Serializable
enum class FlathubArch(
    val flatpakArch: String,
    val archiveToken: String,
) {
    @SerialName("x86_64")
    X86_64("x86_64", "x64"),

    @SerialName("aarch64")
    Aarch64("aarch64", "arm64"),
}

/** Linux Polkit authorization defaults. */
@Serializable
enum class PolkitAllowance(
    val value: String,
) {
    @SerialName("no")
    No("no"),

    @SerialName("yes")
    Yes("yes"),

    @SerialName("auth_self")
    AuthSelf("auth_self"),

    @SerialName("auth_admin")
    AuthAdmin("auth_admin"),

    @SerialName("auth_self_keep")
    AuthSelfKeep("auth_self_keep"),

    @SerialName("auth_admin_keep")
    AuthAdminKeep("auth_admin_keep"),
}

/** JDK 25+ AOT cache CPU feature compatibility mode. */
@Serializable
enum class AotCacheCompatibility(
    val disableAdapterCaching: Boolean,
) {
    @SerialName("portable")
    Portable(disableAdapterCaching = true),

    @SerialName("native")
    Native(disableAdapterCaching = false),
}

/** GraalVM toolchain distribution vendor. */
@Serializable
enum class GraalvmDistribution(
    val id: String,
) {
    @SerialName("community")
    Community("community"),

    @SerialName("oracle")
    Oracle("oracle"),
}

/** GraalVM release channel. */
@Serializable
enum class GraalvmChannel(
    val id: String,
) {
    @SerialName("innovation")
    Innovation("innovation"),

    @SerialName("lts")
    Lts("lts"),
}

/** GraalVM `-march` target micro-architecture. */
@Serializable
enum class NativeImageMarch(
    val flag: String,
) {
    @SerialName("compatibility")
    Compatibility("-march=compatibility"),

    @SerialName("native")
    Native("-march=native"),

    @SerialName("x86-64-v3")
    X86_64_V3("-march=x86-64-v3"),
}

/** GraalVM native-image optimization level. */
@Serializable
enum class NativeImageOptimization(
    val flag: String,
    val requiresOracle: Boolean = false,
) {
    @SerialName("quick")
    QuickBuild("-Ob"),

    @SerialName("0")
    Level0("-O0"),

    @SerialName("1")
    Level1("-O1"),

    @SerialName("2")
    Level2("-O2"),

    @SerialName("3")
    Level3("-O3", requiresOracle = true),

    @SerialName("size")
    Size("-Os"),
}

/** GraalVM native-image garbage collector. */
@Serializable
enum class NativeImageGarbageCollector(
    val flag: String,
    val requiresOracle: Boolean = false,
) {
    @SerialName("serial")
    Serial("--gc=serial"),

    @SerialName("g1")
    G1("--gc=G1", requiresOracle = true),

    @SerialName("epsilon")
    Epsilon("--gc=epsilon"),
}

/** Exact reachability metadata scoping mode for GraalVM dev runs. */
@Serializable
enum class ExactReachabilityMode {
    @SerialName("off")
    Off,

    @SerialName("appPackages")
    AppPackages,

    @SerialName("packages")
    Packages,
}
