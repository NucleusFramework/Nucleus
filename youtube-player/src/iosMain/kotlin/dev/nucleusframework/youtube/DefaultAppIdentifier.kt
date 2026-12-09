package dev.nucleusframework.youtube

import androidx.compose.runtime.Composable
import platform.Foundation.NSBundle

/** The application's bundle identifier. */
@Composable
internal actual fun defaultAppIdentifier(): String = NSBundle.mainBundle.bundleIdentifier ?: "nucleus-app"
