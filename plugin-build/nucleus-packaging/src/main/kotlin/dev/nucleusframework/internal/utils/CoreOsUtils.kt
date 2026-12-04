/*
 * Copyright 2020-2023 JetBrains s.r.o. and respective authors and developers.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

@file:Suppress("MatchingDeclarationName")

package dev.nucleusframework.internal.utils

import dev.nucleusframework.desktop.application.internal.files.checkExistingFile
import dev.nucleusframework.packaging.InternalNucleusPackagingApi
import java.io.File

/** Minimum Java runtime feature version supported by Nucleus packaging. */
internal const val MIN_JAVA_RUNTIME_VERSION: Int = 17

/** Supported desktop operating systems. */
@InternalNucleusPackagingApi
public enum class OS(
    public val id: String,
) {
    Linux("linux"),
    Windows("windows"),
    MacOS("macos"),
}

/** Supported desktop CPU architectures. */
@InternalNucleusPackagingApi
public enum class Arch(
    public val id: String,
) {
    X64("x64"),
    Arm64("arm64"),
}

/** A desktop build/distribution target combining [os] and [arch]. */
@InternalNucleusPackagingApi
public data class Target(
    public val os: OS,
    public val arch: Arch,
) {
    public val id: String
        get() = "${os.id}-${arch.id}"
}

/** Host [Target] detected from JVM system properties. */
@InternalNucleusPackagingApi
public val currentTarget: Target by lazy {
    Target(currentOS, currentArch)
}

/** Host [Arch] detected from `os.arch`. */
@InternalNucleusPackagingApi
public val currentArch: Arch by lazy {
    parseArch(System.getProperty("os.arch"))
}

/**
 * Detects the architecture of the JDK at the given [javaHome] path
 * by reading its `release` file (`OS_ARCH` property).
 * Falls back to [currentArch] if the release file cannot be parsed.
 */
@InternalNucleusPackagingApi
public fun jdkArch(javaHome: File): Arch {
    val releaseFile = javaHome.resolve("release")
    if (releaseFile.isFile) {
        val osArch =
            releaseFile
                .readLines()
                .firstOrNull { it.startsWith("OS_ARCH=") }
                ?.substringAfter("OS_ARCH=")
                ?.trim('"')
        if (osArch != null) return parseArch(osArch)
    }
    return currentArch
}

private fun parseArch(osArch: String): Arch =
    when (osArch) {
        "x86_64", "amd64" -> Arch.X64
        "aarch64" -> Arch.Arm64
        else -> error("Unsupported OS arch: $osArch")
    }

/** Host [OS] detected from `os.name`. */
@InternalNucleusPackagingApi
public val currentOS: OS by lazy {
    val os = System.getProperty("os.name")
    when {
        os.equals("Mac OS X", ignoreCase = true) -> OS.MacOS
        os.startsWith("Win", ignoreCase = true) -> OS.Windows
        os.startsWith("Linux", ignoreCase = true) -> OS.Linux
        else -> error("Unknown OS name: $os")
    }
}

/** Standard executable filename suffix for this OS (`.exe` on Windows, empty elsewhere). */
internal val OS.executableExtension: String
    get() = if (this == OS.Windows) ".exe" else ""

/** Standard shared library file extension for this OS (without leading dot). */
internal val OS.sharedLibExtension: String
    get() =
        when (this) {
            OS.Linux -> "so"
            OS.MacOS -> "dylib"
            OS.Windows -> "dll"
        }

/** Flatpak architecture identifier (`x86_64` or `aarch64`). */
internal val Arch.flatpakArch: String
    get() = if (this == Arch.Arm64) "aarch64" else "x86_64"

/** Appends `.exe` on Windows, otherwise returns [nameWithoutExtension] unchanged. */
@InternalNucleusPackagingApi
public fun executableName(nameWithoutExtension: String): String =
    if (currentOS == OS.Windows) "$nameWithoutExtension.exe" else nameWithoutExtension

/** Returns the absolute path to the `java` binary inside [javaHome]. */
@InternalNucleusPackagingApi
public fun javaExecutable(javaHome: String): String =
    File(javaHome)
        .resolve("bin/${executableName("java")}")
        .absolutePath

/** Standard macOS CLI tools under `/usr/bin/`. */
internal object MacUtils {
    val codesign: File by lazy {
        File("/usr/bin/codesign").checkExistingFile()
    }

    val security: File by lazy {
        File("/usr/bin/security").checkExistingFile()
    }

    val xcrun: File by lazy {
        File("/usr/bin/xcrun").checkExistingFile()
    }

    val xcodeBuild: File by lazy {
        File("/usr/bin/xcodebuild").checkExistingFile()
    }

    val make: File by lazy {
        File("/usr/bin/make").checkExistingFile()
    }

    val open: File by lazy {
        File("/usr/bin/open").checkExistingFile()
    }

    val plutil: File by lazy {
        File("/usr/bin/plutil").checkExistingFile()
    }
}

/** Standard Unix CLI tools under `/usr/bin/`. */
internal object UnixUtils {
    val git: File by lazy {
        File("/usr/bin/git").checkExistingFile()
    }
}

/** Resolves the path to a JDK tool binary inside [javaHome] without throwing if absent. */
@InternalNucleusPackagingApi
public fun jvmToolPath(
    toolName: String,
    javaHome: File,
): File = javaHome.resolve("bin/${executableName(toolName)}")

/** Resolves a JDK tool binary (`jpackage`, `jlink`, `jdeps`, `java`) inside [javaHome]. */
internal fun jvmToolFile(
    toolName: String,
    javaHome: File,
): File {
    val jtool = jvmToolPath(toolName, javaHome)
    check(jtool.isFile) {
        "Invalid JDK: $jtool is not a file! \n" +
            "Ensure JAVA_HOME or buildSettings.javaHome is set to JDK $MIN_JAVA_RUNTIME_VERSION or newer"
    }
    return jtool
}

/** Locates an executable named [name] on the system `PATH`, or returns null if absent. */
@InternalNucleusPackagingApi
public fun findExecutableInPath(name: String): File? {
    val pathEnv = System.getenv("PATH").orEmpty()
    val candidates =
        if (currentOS == OS.Windows && !name.contains('.')) {
            listOf("$name.exe", "$name.cmd", "$name.bat", name)
        } else {
            listOf(name)
        }
    for (dir in pathEnv.split(File.pathSeparatorChar)) {
        if (dir.isBlank()) continue
        for (candidate in candidates) {
            val file = File(dir, candidate)
            if (file.isFile && (currentOS == OS.Windows || file.canExecute())) {
                return file
            }
        }
    }
    return null
}
