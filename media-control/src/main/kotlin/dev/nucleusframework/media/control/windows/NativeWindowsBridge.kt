package dev.nucleusframework.media.control.windows

import dev.nucleusframework.core.runtime.NativeLibraryLoader
import dev.nucleusframework.graalvm.annotations.NativeImageAccess

private const val LIBRARY_NAME = "nucleus_media_control_windows"

internal object NativeWindowsBridge {
    private val loaded = NativeLibraryLoader.load(LIBRARY_NAME, NativeWindowsBridge::class.java)
    val isLoaded: Boolean get() = loaded

    @Volatile
    private var userCallback: ((String) -> Unit)? = null

    fun attach(callback: (String) -> Unit): Boolean {
        userCallback = callback
        if (!isLoaded) return false
        return nativeStartListening()
    }

    fun detach() {
        if (isLoaded) {
            nativeStopListening()
        }
        userCallback = null
    }

    // ---- Native methods ------------------------------------------------

    @JvmStatic
    @NativeImageAccess(jni = true)
    external fun nativeConfigure(
        dbusName: String,
        displayName: String,
    )

    @JvmStatic
    @NativeImageAccess(jni = true)
    external fun nativeSetMetadata(
        title: String?,
        artist: String?,
        album: String?,
        coverUrl: String?,
        durationMs: Long,
    )

    @JvmStatic
    @NativeImageAccess(jni = true)
    external fun nativeSetPlaybackState(
        status: Int,
        positionMs: Long,
    )

    @JvmStatic
    @NativeImageAccess(jni = true)
    external fun nativeSetVolume(volume: Double)

    @JvmStatic
    @NativeImageAccess(jni = true)
    external fun nativeStartListening(): Boolean

    @JvmStatic
    @NativeImageAccess(jni = true)
    external fun nativeStopListening()

    // ---- Callback from native -------------------------------------------
    // Invoked on a native thread. The caller is responsible for dispatching
    // to the UI thread if needed.

    @JvmStatic
    @NativeImageAccess(jni = true)
    fun onMediaControlEvent(eventJson: String) {
        userCallback?.invoke(eventJson)
    }
}
