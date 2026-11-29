package dev.nucleusframework.window.tao.deco

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.nucleusframework.core.runtime.Platform
import dev.nucleusframework.window.WindowControlType
import org.jetbrains.skia.Font
import org.jetbrains.skia.FontEdging
import org.jetbrains.skia.FontMgr
import org.jetbrains.skia.FontStyle
import org.jetbrains.skia.Paint
import org.jetbrains.skia.Typeface
import java.util.logging.Level
import java.util.logging.Logger
import kotlin.math.roundToInt

/**
 * The glyphs Windows itself draws its caption buttons with (#973): Segoe
 * Fluent Icons on Windows 11, Segoe MDL2 Assets on Windows 10 — both fonts
 * ship with the OS and share the codepoints below. When neither is installed
 * (Server Core, a stripped image), [typeface] is `null` and the caller falls
 * back to the vector artwork.
 */
internal object WindowsCaptionGlyphs {
    private val logger = Logger.getLogger(WindowsCaptionGlyphs::class.java.name)

    private val FAMILIES = listOf("Segoe Fluent Icons", "Segoe MDL2 Assets")

    private const val CHROME_MINIMIZE = 0xE921
    private const val CHROME_MAXIMIZE = 0xE922
    private const val CHROME_RESTORE = 0xE923
    private const val CHROME_CLOSE = 0xE8BB
    private const val BACK_TO_WINDOW = 0xE73F

    /** WinUI's caption button glyph size, in effective pixels. */
    val GlyphSize = 10.dp

    // WinUI `TextFillColorPrimary` (active) and `TextFillColorDisabled`
    // (inactive window), light / dark.
    private const val ACTIVE_LIGHT = 0xE4000000
    private const val ACTIVE_DARK = 0xFFFFFFFF
    private const val INACTIVE_LIGHT = 0x5C000000
    private const val INACTIVE_DARK = 0x5DFFFFFF

    val typeface: Typeface? by lazy {
        if (Platform.Current != Platform.Windows) return@lazy null
        runCatching {
            FAMILIES.firstNotNullOfOrNull { family ->
                // Skia's DirectWrite manager answers a missing family with a
                // fallback face, so check the glyphs are really there.
                FontMgr.default.matchFamilyStyle(family, FontStyle.NORMAL)?.takeIf { face ->
                    face.familyName.equals(family, ignoreCase = true) &&
                        face.getUTF32Glyph(CHROME_CLOSE) != 0.toShort()
                }
            }
        }.onFailure { logger.log(Level.FINE, "Caption glyph font lookup failed", it) }
            .getOrNull()
    }

    fun codepoint(type: WindowControlType): Int =
        when (type) {
            WindowControlType.Minimize -> CHROME_MINIMIZE
            WindowControlType.Maximize -> CHROME_MAXIMIZE
            WindowControlType.Restore -> CHROME_RESTORE
            WindowControlType.Close -> CHROME_CLOSE
            WindowControlType.ExitFullscreen -> BACK_TO_WINDOW
        }

    fun color(
        active: Boolean,
        isDark: Boolean,
    ): Color =
        when {
            active && isDark -> Color(ACTIVE_DARK)
            active -> Color(ACTIVE_LIGHT)
            isDark -> Color(INACTIVE_DARK)
            else -> Color(INACTIVE_LIGHT)
        }
}

/**
 * Draws one caption glyph centred in the available space, its ink box snapped
 * to whole pixels so the 1 px strokes stay crisp at every scale.
 */
@Suppress("FunctionNaming")
@Composable
internal fun WindowsCaptionGlyph(
    typeface: Typeface,
    type: WindowControlType,
    color: Color,
    contentDescription: String,
    modifier: Modifier = Modifier,
) {
    val text = remember(type) { String(Character.toChars(WindowsCaptionGlyphs.codepoint(type))) }
    val paint = remember { Paint().apply { isAntiAlias = true } }
    Canvas(modifier.fillMaxSize().semantics { this.contentDescription = contentDescription }) {
        val font =
            Font(typeface, WindowsCaptionGlyphs.GlyphSize.toPx()).apply {
                edging = FontEdging.ANTI_ALIAS
            }
        val ink = font.measureText(text)
        val x = ((size.width - ink.width) / 2f - ink.left).roundToInt().toFloat()
        val y = ((size.height - ink.height) / 2f - ink.top).roundToInt().toFloat()
        paint.color = color.toArgb()
        drawIntoCanvas { it.nativeCanvas.drawString(text, x, y, font, paint) }
        font.close()
    }
}
