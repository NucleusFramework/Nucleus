package dev.nucleusframework.launcher.windows

import dev.nucleusframework.core.runtime.NativeLibraryLoader
import dev.nucleusframework.graalvm.annotations.NativeImageAccess

private const val LIBRARY_NAME = "nucleus_launcher_windows"

@NativeImageAccess(jni = true)
internal object NativeWindowsTaskbarBridge {
    private val loaded = NativeLibraryLoader.load(LIBRARY_NAME, NativeWindowsTaskbarBridge::class.java)

    val isLoaded: Boolean get() = loaded

    // ---- HWND extraction (AWT interop) ----

    // `Any`, not `java.awt.Window`: the reflection metadata of this JNI class makes every member
    // queryable, and a `Window` here kept AWT in native images built without java.desktop
    // (docs/internals/no-java-desktop.md). The native side reads it as a `jobject` either way.
    @JvmStatic
    external fun nativeGetHwnd(window: Any): Long

    // ---- Overlay Icon ----

    @JvmStatic
    external fun nativeSetOverlayIcon(
        hwnd: Long,
        iconType: Int,
        iconPath: String,
        iconIndex: Int,
        description: String,
    ): String?

    @JvmStatic
    external fun nativeClearOverlayIcon(hwnd: Long): String?

    // ---- Thumbnail Toolbar ----

    @Suppress("LongParameterList")
    @JvmStatic
    external fun nativeThumbBarSetButtons(
        hwnd: Long,
        ids: IntArray,
        tooltips: Array<String>,
        flags: IntArray,
        iconTypes: IntArray,
        iconPaths: Array<String>,
        iconIndices: IntArray,
        callback: Any?,
    ): String?

    @JvmStatic
    external fun nativeThumbBarUpdateButtons(
        hwnd: Long,
        ids: IntArray,
        tooltips: Array<String>,
        flags: IntArray,
        iconTypes: IntArray,
        iconPaths: Array<String>,
        iconIndices: IntArray,
    ): String?

    @JvmStatic
    external fun nativeThumbBarUnregister(hwnd: Long): String?
}
