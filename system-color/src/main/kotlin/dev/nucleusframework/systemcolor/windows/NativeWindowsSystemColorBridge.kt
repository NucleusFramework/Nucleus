package dev.nucleusframework.systemcolor.windows

import androidx.compose.ui.graphics.Color
import dev.nucleusframework.core.runtime.NativeLibraryLoader
import dev.nucleusframework.graalvm.annotations.NativeImageAccess
import dev.nucleusframework.systemcolor.debugln
import java.util.concurrent.ConcurrentHashMap
import java.util.function.Consumer

private const val TAG = "NativeWindowsSystemColorBridge"
private const val RGB_COMPONENTS = 3
private const val COLOR_MAX = 255f
private const val LIBRARY_NAME = "nucleus_systemcolor"
private const val PALETTE_SIZE = 7

@Suppress("TooManyFunctions")
internal object NativeWindowsSystemColorBridge {
    private val accentListeners: MutableSet<Consumer<Color>> = ConcurrentHashMap.newKeySet()
    private val contrastListeners: MutableSet<Consumer<Boolean>> = ConcurrentHashMap.newKeySet()
    private val paletteListeners: MutableSet<Consumer<WindowsAccentPalette>> = ConcurrentHashMap.newKeySet()
    private val loaded = NativeLibraryLoader.load(LIBRARY_NAME, NativeWindowsSystemColorBridge::class.java)

    val isLoaded: Boolean get() = loaded

    @JvmStatic
    external fun nativeGetAccentColor(out: IntArray): Boolean

    /** Fills [out] with AccentDark3..AccentLight3 packed as 0xAARRGGBB. */
    @JvmStatic
    external fun nativeGetAccentPalette(out: IntArray): Boolean

    @JvmStatic
    external fun nativeIsHighContrast(): Boolean

    @JvmStatic
    external fun nativeIsAccentColorSupported(): Boolean

    @JvmStatic
    external fun nativeStartObserving()

    @JvmStatic
    external fun nativeStopObserving()

    fun getAccentColor(): Color? {
        if (!loaded) {
            debugln(TAG) { "Native library not loaded, cannot get accent color" }
            return null
        }
        val rgb = IntArray(RGB_COMPONENTS)
        val success = nativeGetAccentColor(rgb)
        if (!success) {
            debugln(TAG) { "nativeGetAccentColor returned false" }
            return null
        }
        debugln(TAG) { "Accent color: r=${rgb[0]}, g=${rgb[1]}, b=${rgb[2]}" }
        return Color(rgb[0] / COLOR_MAX, rgb[1] / COLOR_MAX, rgb[2] / COLOR_MAX)
    }

    fun getAccentPalette(): WindowsAccentPalette? {
        if (!loaded) {
            debugln(TAG) { "Native library not loaded, cannot get accent palette" }
            return null
        }
        val argb = IntArray(PALETTE_SIZE)
        if (!nativeGetAccentPalette(argb)) {
            debugln(TAG) { "nativeGetAccentPalette returned false" }
            return null
        }
        return argb.toAccentPalette()
    }

    @JvmStatic
    @NativeImageAccess(jni = true)
    fun onAccentPaletteChanged(argb: IntArray) {
        val palette = argb.toAccentPalette()
        debugln(TAG) { "Accent palette changed: $palette" }
        paletteListeners.forEach { it.accept(palette) }
    }

    fun registerPaletteListener(listener: Consumer<WindowsAccentPalette>) {
        paletteListeners.add(listener)
    }

    fun removePaletteListener(listener: Consumer<WindowsAccentPalette>) {
        paletteListeners.remove(listener)
    }

    /** Native order is darkest first: AccentDark3, …, Accent, …, AccentLight3 (0xAARRGGBB each). */
    private fun IntArray.toAccentPalette(): WindowsAccentPalette {
        val colors = iterator()
        // Arguments are evaluated left to right, so each one takes the next shade.
        return WindowsAccentPalette(
            dark3 = Color(colors.next()),
            dark2 = Color(colors.next()),
            dark1 = Color(colors.next()),
            accent = Color(colors.next()),
            light1 = Color(colors.next()),
            light2 = Color(colors.next()),
            light3 = Color(colors.next()),
        )
    }

    @JvmStatic
    @NativeImageAccess(jni = true)
    fun onAccentColorChanged(
        r: Int,
        g: Int,
        b: Int,
    ) {
        val color = Color(r / COLOR_MAX, g / COLOR_MAX, b / COLOR_MAX)
        debugln(TAG) { "Accent color changed: $color" }
        accentListeners.forEach { it.accept(color) }
    }

    @JvmStatic
    @NativeImageAccess(jni = true)
    fun onHighContrastChanged(isHigh: Boolean) {
        debugln(TAG) { "High contrast mode changed: $isHigh" }
        contrastListeners.forEach { it.accept(isHigh) }
    }

    fun registerAccentListener(listener: Consumer<Color>) {
        accentListeners.add(listener)
    }

    fun removeAccentListener(listener: Consumer<Color>) {
        accentListeners.remove(listener)
    }

    fun registerContrastListener(listener: Consumer<Boolean>) {
        contrastListeners.add(listener)
    }

    fun removeContrastListener(listener: Consumer<Boolean>) {
        contrastListeners.remove(listener)
    }
}
