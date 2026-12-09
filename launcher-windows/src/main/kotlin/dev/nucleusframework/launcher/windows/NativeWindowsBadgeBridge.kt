package dev.nucleusframework.launcher.windows

import dev.nucleusframework.core.runtime.NativeLibraryLoader
import dev.nucleusframework.graalvm.annotations.NativeImageAccess

private const val LIBRARY_NAME = "nucleus_launcher_windows"

@NativeImageAccess(jni = true)
internal object NativeWindowsBadgeBridge {
    private val loaded = NativeLibraryLoader.load(LIBRARY_NAME, NativeWindowsBadgeBridge::class.java)

    val isLoaded: Boolean get() = loaded

    @JvmStatic
    external fun nativeInitialize(
        aumid: String,
        isAppx: Boolean,
    ): String?

    @JvmStatic
    external fun nativeSetBadgeNumber(value: Int): String?

    @JvmStatic
    external fun nativeSetBadgeGlyph(glyph: String): String?

    @JvmStatic
    external fun nativeClearBadge(): String?

    @JvmStatic
    external fun nativeUninitialize()
}
