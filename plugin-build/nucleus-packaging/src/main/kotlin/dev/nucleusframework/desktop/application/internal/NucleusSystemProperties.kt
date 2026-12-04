/*
 * Copyright 2020-2021 JetBrains s.r.o. and respective authors and developers.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

package dev.nucleusframework.desktop.application.internal

import dev.nucleusframework.internal.utils.OS
import dev.nucleusframework.internal.utils.currentOS
import dev.nucleusframework.packaging.InternalNucleusPackagingApi

/** System property pointing at the packaged application's resources directory. */
internal const val APP_RESOURCES_DIR: String = "compose.application.resources.dir"

/** System property pointing at Skiko's native library directory. */
internal const val SKIKO_LIBRARY_PATH: String = "skiko.library.path"

/** System property toggling Compose Swing global configuration. */
internal const val CONFIGURE_SWING_GLOBALS: String = "compose.application.configure.swing.globals"

/** System property reporting the packaged executable format to `nucleus.core-runtime`. */
@InternalNucleusPackagingApi
public const val APP_EXECUTABLE_TYPE: String = "nucleus.executable.type"

/** System property reporting the application id to `nucleus.core-runtime`. */
@InternalNucleusPackagingApi
public const val APP_ID: String = "nucleus.app.id"

/**
 * Default JVM arguments for Compose Desktop / Nucleus applications (Swing globals, optional
 * `--enable-native-access=ALL-UNNAMED` when not already specified in [existingArgs], and macOS
 * `sun.awt`/`sun.lwawt` module opens required by decorated windows).
 */
@InternalNucleusPackagingApi
public fun defaultDesktopJvmArgs(
    includeNativeAccess: Boolean = true,
    existingArgs: Collection<String> = emptyList(),
    targetOS: OS = currentOS,
): List<String> =
    buildList {
        add("-D$CONFIGURE_SWING_GLOBALS=true")
        if (includeNativeAccess && existingArgs.none { it.startsWith("--enable-native-access=") }) {
            add("--enable-native-access=ALL-UNNAMED")
        }
        if (targetOS == OS.MacOS) {
            add("--add-opens=java.desktop/sun.awt=ALL-UNNAMED")
            add("--add-opens=java.desktop/sun.lwawt=ALL-UNNAMED")
            add("--add-opens=java.desktop/sun.lwawt.macosx=ALL-UNNAMED")
        }
    }
