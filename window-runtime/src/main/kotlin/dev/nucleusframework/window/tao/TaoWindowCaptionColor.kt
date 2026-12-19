package dev.nucleusframework.window.tao

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.isSpecified
import androidx.compose.ui.graphics.toArgb
import dev.nucleusframework.core.runtime.Platform
import dev.nucleusframework.window.tao.ffi.NativeTaoBridge
import dev.nucleusframework.window.tao.ffi.NativeTaoWindowsDecoBridge

/**
 * Sets the caption (title bar) colour of a window that keeps the platform's
 * own frame ([TaoWindow.hasSystemDecorations], #841). [Color.Unspecified]
 * gives the caption back to the system, which on Windows follows the accent
 * colour when the user shows it on title bars.
 *
 * Windows 11 only: Windows 10 and the other platforms ignore the call. The
 * alpha channel is ignored, and a window with a system backdrop keeps its
 * caption. The text colour is not set here; Windows picks light or dark text
 * from the window's dark-mode flag, so choose a caption that suits it.
 */
public fun TaoWindow.setCaptionColor(color: Color) {
    if (Platform.Current != Platform.Windows || !hasSystemDecorations) return
    if (!NativeTaoWindowsDecoBridge.isLoaded) return
    val hwnd = NativeTaoBridge.nativeHwndHandle(handle)
    if (hwnd == 0L) return
    val argb = if (color.isSpecified) color.toArgb() else 0
    NativeTaoWindowsDecoBridge.nativeSetCaptionColor(hwnd, argb, color.isSpecified)
}
