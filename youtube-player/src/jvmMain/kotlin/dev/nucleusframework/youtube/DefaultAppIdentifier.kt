package dev.nucleusframework.youtube

import androidx.compose.runtime.Composable
import dev.nucleusframework.core.runtime.NucleusApp

/** The plugin's `packageName`. */
@Composable
internal actual fun defaultAppIdentifier(): String = NucleusApp.appId
