package dev.nucleusframework.packaging

import dev.nucleusframework.internal.utils.OS
import dev.nucleusframework.internal.utils.currentOS

/** Target desktop operating system for Nucleus packaging steps. */
@ExperimentalNucleusPackagingApi
public enum class TargetOs(
    /** Canonical lowercase identifier (`"linux"`, `"windows"`, `"macos"`). */
    public val id: String,
) {
    /** Linux desktop target. */
    Linux("linux"),

    /** Windows desktop target. */
    Windows("windows"),

    /** macOS desktop target. */
    MacOS("macos"),
    ;

    /** Companion utilities for host OS detection. */
    public companion object {
        /** Detects the current host operating system from JVM system properties. */
        public fun current(): TargetOs = currentOS.toTargetOs()
    }
}

@OptIn(ExperimentalNucleusPackagingApi::class)
internal fun TargetOs.toInternalOs(): OS =
    when (this) {
        TargetOs.Linux -> OS.Linux
        TargetOs.Windows -> OS.Windows
        TargetOs.MacOS -> OS.MacOS
    }

@OptIn(ExperimentalNucleusPackagingApi::class)
internal fun OS.toTargetOs(): TargetOs =
    when (this) {
        OS.Linux -> TargetOs.Linux
        OS.Windows -> TargetOs.Windows
        OS.MacOS -> TargetOs.MacOS
    }
