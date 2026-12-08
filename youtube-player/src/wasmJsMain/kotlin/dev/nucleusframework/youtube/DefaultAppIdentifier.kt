package dev.nucleusframework.youtube

import androidx.compose.runtime.Composable
import kotlinx.browser.window

/**
 * The host serving the app. On the web the player page is an iframe of the app's own page, whose
 * address YouTube sees as the Referer whatever the base URL.
 */
@Composable
internal actual fun defaultAppIdentifier(): String = window.location.hostname
