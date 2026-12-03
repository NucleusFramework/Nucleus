/*
 * Copyright 2020-2023 JetBrains s.r.o. and respective authors and developers.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

package dev.nucleusframework.internal.utils

import org.gradle.api.provider.Provider
import java.io.File

internal fun jvmToolFile(
    toolName: String,
    javaHome: Provider<String>,
): File = jvmToolFile(toolName, File(javaHome.get()))
