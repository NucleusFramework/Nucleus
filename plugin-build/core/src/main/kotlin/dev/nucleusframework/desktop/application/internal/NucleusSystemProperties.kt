/*
 * Copyright 2020-2021 JetBrains s.r.o. and respective authors and developers.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

package dev.nucleusframework.desktop.application.internal

/** System property pointing at the packaged application's resources directory. */
const val APP_RESOURCES_DIR = "compose.application.resources.dir"

/** System property pointing at Skiko's native library directory. */
const val SKIKO_LIBRARY_PATH = "skiko.library.path"

/** System property toggling Compose Swing global configuration. */
const val CONFIGURE_SWING_GLOBALS = "compose.application.configure.swing.globals"

/** System property reporting the packaged executable format to `nucleus.core-runtime`. */
const val APP_EXECUTABLE_TYPE = "nucleus.executable.type"

/** System property reporting the application id to `nucleus.core-runtime`. */
const val APP_ID = "nucleus.app.id"
