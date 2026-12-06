package dev.nucleusframework.taonativetest

import java.awt.Color
import java.awt.Font
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import javax.sound.sampled.AudioSystem

/**
 * Loads every JDK library the plugin ships next to a GUI native image, then renders text and
 * enumerates audio mixers through them. Loading binds each library to the `libjava` / `libjvm`
 * next to it (native-image's shims): a symbol they lack fails the load here instead of in an
 * app. dyld binds at load time; on Linux CI runs this with `LD_BIND_NOW=1` for the same effect.
 *
 * Returns the number of failed checks.
 */
internal fun runAwtNativeChecks(): Int {
    val os = System.getProperty("os.name")
    val libraries =
        when {
            os.startsWith("Mac") -> listOf("awt", "awt_lwawt", "osxapp", "freetype") + COMMON_AWT_LIBRARIES
            os.startsWith("Windows") -> listOf("awt", "freetype") + COMMON_AWT_LIBRARIES + "javaaccessbridge"
            // The Linux JDK ships no libfreetype: libfontmanager links the system libfreetype.so.6.
            else -> listOf("awt", "awt_xawt") + COMMON_AWT_LIBRARIES
        }
    val checks =
        libraries.map { name -> "load $name" to { System.loadLibrary(name) } } +
            listOf(
                "fontmanager + freetype: text rendering" to ::checkTextRendering,
                "jsound: mixer enumeration" to ::checkSound,
            )

    var failures = 0
    for ((name, check) in checks) {
        try {
            check()
            println("  [ OK ] $name")
        } catch (t: Throwable) {
            failures++
            println("  [FAIL] $name")
            t.printStackTrace(System.out)
        }
    }
    return failures
}

private val COMMON_AWT_LIBRARIES =
    listOf("fontmanager", "javajpeg", "lcms", "mlib_image", "jsound", "splashscreen", "jawt")

private fun checkTextRendering() {
    val image = BufferedImage(200, 40, BufferedImage.TYPE_INT_ARGB)
    val g = image.createGraphics()
    try {
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
        g.font = Font(Font.DIALOG, Font.PLAIN, 16)
        g.color = Color.BLACK
        g.drawString("Nucleus", 4, 24)
        val width = g.fontMetrics.stringWidth("Nucleus")
        check(width > 0) { "stringWidth returned $width" }
    } finally {
        g.dispose()
    }
    val painted = (0 until image.width).any { x -> (0 until image.height).any { y -> image.getRGB(x, y) ushr 24 != 0 } }
    check(painted) { "drawString painted nothing" }
}

private fun checkSound() {
    // An empty list is fine (CI runners have no audio device); loading libjsound is what matters.
    AudioSystem.getMixerInfo()
}
