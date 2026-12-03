/*
 * Copyright 2020-2022 JetBrains s.r.o. and respective authors and developers.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

package dev.nucleusframework.desktop.application.dsl

/** Publish mode for electron-builder output. */
public enum class PublishMode(
    public val id: String,
) {
    /** Disable auto-update publishing. `latest-*.yml` metadata is still generated locally. */
    Never("never"),

    /** Publish to GitHub/S3 if configured (detects git tag). */
    Auto("onTag"),

    /** Publish on git tag or draft release. */
    OnTagOrDraft("onTagOrDraft"),

    /** Always publish even without git tag. */
    Always("always"),
}
