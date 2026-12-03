/*
 * Copyright 2020-2022 JetBrains s.r.o. and respective authors and developers.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

package dev.nucleusframework.desktop.application.dsl

/**
 * Archive compression level for electron-builder output.
 */
public enum class CompressionLevel(
    public val id: String,
) {
    Store("store"),
    Normal("normal"),
    Maximum("maximum"),

    /**
     * Like [Maximum] for every format electron-builder handles natively (`id == "maximum"`),
     * and additionally enables Nucleus's post-processing recompression steps: LZMA (ULMO) for DMG
     * and `xz -9e` for DEB.
     */
    Ultra("maximum"),
}
