package dev.nucleusframework.youtube

import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext

/** The application's package name. */
@Composable
internal actual fun defaultAppIdentifier(): String = LocalContext.current.packageName
