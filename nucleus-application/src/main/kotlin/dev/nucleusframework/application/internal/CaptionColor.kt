package dev.nucleusframework.application.internal

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.graphics.Color
import dev.nucleusframework.window.tao.TaoDecoratedWindowScope
import dev.nucleusframework.window.tao.setCaptionColor

// Not a LaunchedEffect: that runs after show(), so the first frame would have the system colour.
@Composable
internal fun TaoDecoratedWindowScope.ApplyCaptionColor(captionColor: Color) {
    DisposableEffect(window, captionColor) {
        window.setCaptionColor(captionColor)
        onDispose {}
    }
}
