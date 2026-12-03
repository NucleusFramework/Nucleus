/*
 * Copyright 2020-2022 JetBrains s.r.o. and respective authors and developers.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

@file:Suppress("MatchingDeclarationName")

package dev.nucleusframework.desktop.application.dsl

/** Snap package confinement level. */
enum class SnapConfinement(
    val id: String,
) {
    Strict("strict"),
    Classic("classic"),
    Devmode("devmode"),
}

/** Snap package quality grade. */
enum class SnapGrade(
    val id: String,
) {
    Stable("stable"),
    Devel("devel"),
}

/** Snap package compression algorithm. */
enum class SnapCompression(
    val id: String,
) {
    Xz("xz"),
    Lzo("lzo"),
    Zstd("zstd"),
}
