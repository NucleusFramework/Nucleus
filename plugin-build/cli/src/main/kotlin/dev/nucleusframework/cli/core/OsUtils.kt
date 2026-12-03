package dev.nucleusframework.cli.core

import java.io.File
import java.util.Locale

/** Supported desktop operating systems for Nucleus packaging. */
enum class HostOs(
    val id: String,
) {
    Linux("linux"),
    MacOS("macos"),
    Windows("windows"),
    ;

    /** Standard executable suffix on this OS (`.exe` on Windows, empty elsewhere). */
    val executableExtension: String
        get() = if (this == Windows) ".exe" else ""

    /** Shared library extension on this OS. */
    val sharedLibExtension: String
        get() =
            when (this) {
                Linux -> "so"
                MacOS -> "dylib"
                Windows -> "dll"
            }
}

/** Supported CPU architectures for Nucleus packaging. */
enum class HostArch(
    val id: String,
) {
    X64("x64"),
    Arm64("arm64"),
    ;

    /** Flatpak architecture identifier (`x86_64` or `aarch64`). */
    val flatpakArch: String
        get() = if (this == Arm64) "aarch64" else "x86_64"
}

/** Host OS/architecture detection and PATH executable lookup helpers. */
object OsUtils {
    /** Detected operating system of the current host JVM. */
    val currentOs: HostOs by lazy {
        val name = System.getProperty("os.name").lowercase(Locale.ROOT)
        when {
            name.contains("mac") || name.contains("darwin") -> HostOs.MacOS
            name.contains("win") -> HostOs.Windows
            else -> HostOs.Linux
        }
    }

    /** Detected CPU architecture of the current host JVM. */
    val currentArch: HostArch by lazy {
        val arch = System.getProperty("os.arch").lowercase(Locale.ROOT)
        when {
            arch == "aarch64" || arch == "arm64" -> HostArch.Arm64
            else -> HostArch.X64
        }
    }

    /** Returns the `nucleus/native/<dir>` platform directory name for [os] and [arch]. */
    fun nucleusNativeDir(
        os: HostOs = currentOs,
        arch: HostArch = currentArch,
    ): String {
        val osPrefix =
            when (os) {
                HostOs.Windows -> "win32"
                HostOs.MacOS -> "darwin"
                HostOs.Linux -> "linux"
            }
        val archSuffix = if (arch == HostArch.Arm64) "aarch64" else "x64"
        return "$osPrefix-$archSuffix"
    }

    /** Resolves a JVM tool binary (e.g., `jlink`, `jpackage`, `java`) inside [javaHome]. */
    fun jvmTool(
        javaHome: File,
        toolName: String,
    ): File {
        val ext = currentOs.executableExtension
        return javaHome.resolve("bin/$toolName$ext")
    }

    /** Locates an executable named [name] on the system `PATH`, or returns null if absent. */
    fun findInPath(name: String): File? {
        val pathEnv = System.getenv("PATH").orEmpty()
        val candidates =
            if (currentOs == HostOs.Windows && !name.contains('.')) {
                listOf("$name.exe", "$name.cmd", "$name.bat", name)
            } else {
                listOf(name)
            }
        for (dir in pathEnv.split(File.pathSeparatorChar)) {
            if (dir.isBlank()) continue
            for (candidate in candidates) {
                val file = File(dir, candidate)
                if (file.isFile && (currentOs == HostOs.Windows || file.canExecute())) {
                    return file
                }
            }
        }
        return null
    }
}
