/*
 * Copyright 2020-2022 JetBrains s.r.o. and respective authors and developers.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

@file:Suppress("MatchingDeclarationName")

package dev.nucleusframework.desktop.application.dsl

/** DMG image format passed to hdiutil / electron-builder. */
public enum class DmgFormat(
    public val id: String,
) {
    /** UDIF read/write image */
    UDRW("UDRW"),

    /** UDIF read-only image */
    UDRO("UDRO"),

    /** UDIF ADC-compressed image */
    UDCO("UDCO"),

    /** UDIF zlib-compressed image */
    UDZO("UDZO"),

    /** UDIF bzip2-compressed image */
    UDBZ("UDBZ"),

    /** UDIF lzfse-compressed image */
    ULFO("ULFO"),

    /** UDIF lzma-compressed image (macOS 10.15+) */
    ULMO("ULMO"),
}

/** Type of content entry in DMG layout. */
public enum class DmgContentType(
    public val id: String,
) {
    Link("link"),
    File("file"),
    Dir("dir"),
}
