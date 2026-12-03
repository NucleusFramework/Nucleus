package dev.nucleusframework.packaging

import dev.nucleusframework.internal.utils.Arch
import dev.nucleusframework.internal.utils.currentArch

/** Target desktop CPU architecture for Nucleus packaging steps. */
@ExperimentalNucleusPackagingApi
public enum class TargetArch(
    /** Canonical lowercase identifier (`"x64"`, `"arm64"`). */
    public val id: String,
) {
    /** 64-bit x86 (`amd64` / `x86_64`). */
    X64("x64"),

    /** 64-bit ARM (`aarch64` / `arm64`). */
    Arm64("arm64"),
    ;

    /** Companion utilities for host architecture detection. */
    public companion object {
        /** Detects the current host CPU architecture from JVM system properties. */
        public fun current(): TargetArch = currentArch.toTargetArch()
    }
}

@OptIn(ExperimentalNucleusPackagingApi::class)
internal fun TargetArch.toInternalArch(): Arch =
    when (this) {
        TargetArch.X64 -> Arch.X64
        TargetArch.Arm64 -> Arch.Arm64
    }

@OptIn(ExperimentalNucleusPackagingApi::class)
internal fun Arch.toTargetArch(): TargetArch =
    when (this) {
        Arch.X64 -> TargetArch.X64
        Arch.Arm64 -> TargetArch.Arm64
    }
