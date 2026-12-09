package dev.nucleusframework.darkmodedetector.windows

import dev.nucleusframework.core.runtime.NativeLibraryLoader
import dev.nucleusframework.darkmodedetector.debugln
import dev.nucleusframework.graalvm.annotations.NativeImageAccess
import java.util.concurrent.ConcurrentHashMap
import java.util.function.Consumer

private const val TAG = "NativeWindowsBridge"
private const val LIBRARY_NAME = "nucleus_windows_theme"

internal object NativeWindowsBridge {
    private val listeners: MutableSet<Consumer<Boolean>> = ConcurrentHashMap.newKeySet()
    private val loaded = NativeLibraryLoader.load(LIBRARY_NAME, NativeWindowsBridge::class.java)

    val isLoaded: Boolean get() = loaded

    @JvmStatic
    external fun nativeIsDark(): Boolean

    @JvmStatic
    external fun nativeStartObserving()

    @JvmStatic
    external fun nativeStopObserving()

    @JvmStatic
    @NativeImageAccess(jni = true)
    fun onThemeChanged(isDark: Boolean) {
        debugln(TAG) { "Theme change detected via JNI. Dark mode: $isDark" }
        listeners.forEach { it.accept(isDark) }
    }

    fun registerListener(listener: Consumer<Boolean>) {
        listeners.add(listener)
    }

    fun removeListener(listener: Consumer<Boolean>) {
        listeners.remove(listener)
    }
}
