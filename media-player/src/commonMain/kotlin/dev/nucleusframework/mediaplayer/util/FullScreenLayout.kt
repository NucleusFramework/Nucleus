package dev.nucleusframework.mediaplayer.util

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

@Composable
internal fun FullScreenLayout(
    modifier: Modifier = Modifier,
    onDismissRequest: () -> Unit = {},
    content: @Composable () -> Unit,
) {
    Dialog(
        onDismissRequest = onDismissRequest,
        properties =
            DialogProperties(
                usePlatformDefaultWidth = false,
                // Esc (web, iOS keyboards) and Back (Android) leave fullscreen, like Esc on the desktop.
                dismissOnBackPress = true,
                dismissOnClickOutside = false,
            ),
    ) {
        Box(modifier = modifier.fillMaxSize().background(Color.Black)) {
            content()
        }
    }
}
