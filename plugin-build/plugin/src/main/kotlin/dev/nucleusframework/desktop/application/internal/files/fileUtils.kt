/*
 * Copyright 2020-2022 JetBrains s.r.o. and respective authors and developers.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

package dev.nucleusframework.desktop.application.internal.files

import dev.nucleusframework.desktop.application.dsl.TargetFormat
import org.gradle.api.tasks.Internal
import java.io.File

@Internal
internal fun findOutputFileOrDir(
    dir: File,
    targetFormat: TargetFormat,
): File =
    when (targetFormat) {
        TargetFormat.RawAppImage -> dir
        else -> dir.walk().first { it.isFile && it.name.endsWith(targetFormat.fileExt) }
    }
