@file:Suppress("DEPRECATION")

package dev.nucleusframework.window.tao.clipboard

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.ClipboardManager
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalClipboardManager
import dev.nucleusframework.window.tao.ffi.NativeTaoLinuxClipboardBridge
import dev.nucleusframework.window.tao.ffi.NativeTaoMacOsClipboardBridge
import dev.nucleusframework.window.tao.ffi.NativeTaoWindowsClipboardBridge

/**
 * Routes Compose's clipboard through the platform's own clipboard for the
 * duration of [content], instead of Compose's AWT one:
 *
 * - **Linux**: the GTK selection, so copy / paste follows the GDK backend the
 *   Tao window actually runs on instead of AWT's X11-only clipboard (issue
 *   #582), never starts the AWT toolkit, and carries HTML and RTF too;
 * - **Windows**: the Win32 clipboard, opened for [windowsOwnerHwnd], so copy /
 *   paste never starts the AWT toolkit and carries HTML and RTF too;
 * - **macOS**: the general NSPasteboard, likewise without the toolkit, with
 *   HTML and RTF too.
 *
 * A no-op — composition-local-wise — when the native helper is unavailable
 * (missing library, headless process, GTK never initialised): the locals are
 * left on their AWT-backed defaults, which is exactly the fallback we want.
 *
 * The inherited values are read *outside* the provider and become the
 * implementations' fallback, so nothing has to reconstruct Compose's AWT
 * clipboard (its classes are internal) and a parent that provided its own
 * clipboard still wins for everything the native one cannot serve.
 *
 * `LocalClipboardManager` is deprecated upstream but still provided: legacy
 * call sites would otherwise keep using AWT's clipboard while everything else
 * uses the native one.
 */
@Composable
internal fun ProvideTaoClipboard(
    windowsOwnerHwnd: () -> Long = { 0L },
    content: @Composable () -> Unit,
) {
    val awtClipboard = LocalClipboard.current
    val awtClipboardManager = LocalClipboardManager.current
    val clipboards =
        remember(awtClipboard, awtClipboardManager) {
            nativeClipboards(awtClipboard, awtClipboardManager, windowsOwnerHwnd)
        }
    if (clipboards == null) {
        content()
        return
    }
    CompositionLocalProvider(
        LocalClipboard provides clipboards.first,
        LocalClipboardManager provides clipboards.second,
        content = content,
    )
}

private fun nativeClipboards(
    awtClipboard: Clipboard,
    awtClipboardManager: ClipboardManager,
    windowsOwnerHwnd: () -> Long,
): Pair<Clipboard, ClipboardManager>? =
    when {
        NativeTaoWindowsClipboardBridge.isAvailable -> {
            val native = TaoWindowsAwtClipboard(windowsOwnerHwnd)
            TaoNativeClipboard(native, fallback = awtClipboard) to
                TaoNativeClipboardManager(native, fallback = awtClipboardManager)
        }
        NativeTaoMacOsClipboardBridge.isAvailable -> {
            val native = TaoMacOsAwtClipboard()
            TaoNativeClipboard(native, fallback = awtClipboard) to
                TaoNativeClipboardManager(native, fallback = awtClipboardManager)
        }
        NativeTaoLinuxClipboardBridge.isAvailable -> {
            val native = TaoLinuxAwtClipboard()
            TaoNativeClipboard(native, fallback = awtClipboard) to
                TaoNativeClipboardManager(native, fallback = awtClipboardManager)
        }
        else -> null
    }
