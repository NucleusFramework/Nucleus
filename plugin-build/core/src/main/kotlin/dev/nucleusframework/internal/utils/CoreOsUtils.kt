/*
 * Copyright 2020-2023 JetBrains s.r.o. and respective authors and developers.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

@file:Suppress("MatchingDeclarationName")

package dev.nucleusframework.internal.utils

import dev.nucleusframework.desktop.application.internal.files.checkExistingFile
import java.io.File

/** Minimum Java runtime feature version supported by Nucleus packaging. */
const val MIN_JAVA_RUNTIME_VERSION = 17

/** Supported desktop operating systems. */
enum class OS(
    val id: String,
) {
    Linux("linux"),
    Windows("windows"),
    MacOS("macos"),
}

/** Supported desktop CPU architectures. */
enum class Arch(
    val id: String,
) {
    X64("x64"),
    Arm64("arm64"),
}

/** A desktop build/distribution target combining [os] and [arch]. */
data class Target(
    val os: OS,
    val arch: Arch,
) {
    val id: String
        get() = "${os.id}-${arch.id}"
}

/** Host [Target] detected from JVM system properties. */
val currentTarget: Target by lazy {
    Target(currentOS, currentArch)
}

/** Host [Arch] detected from `os.arch`. */
val currentArch: Arch by lazy {
    parseArch(System.getProperty("os.arch"))
}

/**
 * Detects the architecture of the JDK at the given [javaHome] path
 * by reading its `release` file (`OS_ARCH` property).
 * Falls back to [currentArch] if the release file cannot be parsed.
 */
fun jdkArch(javaHome: File): Arch {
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
val currentOS: OS by lazy {
    val os = System.getProperty("os.name")
    when {
        os.equals("Mac OS X", ignoreCase = true) -> OS.MacOS
        os.startsWith("Win", ignoreCase = true) -> OS.Windows
        os.startsWith("Linux", ignoreCase = true) -> OS.Linux
        else -> error("Unknown OS name: $os")
    }
}

/** Appends `.exe` on Windows, otherwise returns [nameWithoutExtension] unchanged. */
fun executableName(nameWithoutExtension: String): String =
    if (currentOS == OS.Windows) "$nameWithoutExtension.exe" else nameWithoutExtension

/** Returns the absolute path to the `java` binary inside [javaHome]. */
fun javaExecutable(javaHome: String): String =
    File(javaHome)
        .resolve("bin/${executableName("java")}")
        .absolutePath

/** Standard macOS CLI tools under `/usr/bin/`. */
object MacUtils {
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
object UnixUtils {
    val git: File by lazy {
        File("/usr/bin/git").checkExistingFile()
    }
}

/** Resolves a JDK tool binary (`jpackage`, `jlink`, `jdeps`, `java`) inside [javaHome]. */
fun jvmToolFile(
    toolName: String,
    javaHome: File,
): File {
    val jtool = javaHome.resolve("bin/${executableName(toolName)}")
    check(jtool.isFile) {
        "Invalid JDK: $jtool is not a file! \n" +
            "Ensure JAVA_HOME or buildSettings.javaHome is set to JDK $MIN_JAVA_RUNTIME_VERSION or newer"
    }
    return jtool
}
