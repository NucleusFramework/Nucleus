/*
 * Copyright 2020-2022 JetBrains s.r.o. and respective authors and developers.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

@file:Suppress("MatchingDeclarationName")

package dev.nucleusframework.desktop.application.dsl

/** Snap package confinement level. */
public enum class SnapConfinement(
    public val id: String,
) {
    Strict("strict"),
    Classic("classic"),
    Devmode("devmode"),
}

/** Snap package quality grade. */
public enum class SnapGrade(
    public val id: String,
) {
    Stable("stable"),
    Devel("devel"),
}

/** Snap package compression algorithm. */
public enum class SnapCompression(
    public val id: String,
) {
    Xz("xz"),
    Lzo("lzo"),
    Zstd("zstd"),
}
