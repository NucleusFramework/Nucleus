package dev.nucleusframework.pdf

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.runBlocking
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * [PdfReader] drawn off screen ([ImageComposeScene], 1 px per point, no padding): the form
 * widgets take real presses and keys, search matches are drawn, and an edited page draws again.
 * `PDF_UI_SNAPSHOTS=<dir>` in the environment keeps the frames as PNGs. (InternalComposeUiApi: the
 * `KeyEvent` constructor, the only way to make a key event in a test since Compose 1.12.)
 */
@OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
class PdfReaderUiTest {
    private val snapshots = System.getenv("PDF_UI_SNAPSHOTS")?.let(::File)

    @Test
    fun formsAndSearchWorkInTheReader() =
        runBlocking {
            val state = PdfReaderState()
            state.open(FeaturesPdf.bytes)
            val scene =
                ImageComposeScene(width = 612, height = 792, density = Density(1f)) {
                    PdfReader(state, Modifier.fillMaxSize(), contentPadding = PaddingValues(0.dp), pageSpacing = 0.dp)
                }
            try {
                // The page is drawn once the field's text "Ada" is in its pixels.
                scene.awaitFrame { darkPixels(it, FIELD) > 0 }
                snapshot(scene, "1-open")

                // A click on the check box (page [72 560 92 580]: y = 792 - 570).
                val box = Offset(82f, 222f)
                val uncheckedInk = darkPixels(scene.render(), CHECK_BOX)
                scene.click(box)
                scene.awaitFrame { state.formWidgets(0)[1].formField?.isChecked == true }
                scene.awaitFrame { darkPixels(it, CHECK_BOX) > uncheckedInk }
                assertTrue(state.isModified)
                snapshot(scene, "2-checked")

                // Into the text field: Ctrl+A, then type over "Ada".
                val adaInk = darkPixels(scene.render(), FIELD)
                scene.click(Offset(170f, 182f))
                scene.awaitFrame { state.focusedFormField == (0 to 0) }
                scene.key(Key.A, 'a', ctrl = true)
                for (c in "Grace") scene.key(Key(c.uppercaseChar().code.toLong() shl 32), c)
                scene.click(Offset(400f, 400f))
                scene.awaitFrame { state.focusedFormField == null }
                assertEquals("Grace", state.formWidgets(0)[0].formField?.value)
                // "Grace" is longer than "Ada": more ink in the field once the page is drawn again.
                scene.awaitFrame { darkPixels(it, FIELD) > adaInk }
                snapshot(scene, "3-typed")

                // Search: the matches are drawn in yellow over the text line (y = 792 - 700).
                state.search("target")
                scene.awaitFrame { yellowPixels(it, TEXT_LINE) > 0 }
                snapshot(scene, "4-search")
            } finally {
                scene.close()
                state.dispose()
            }
        }

    private suspend fun ImageComposeScene.awaitFrame(condition: suspend (Image) -> Boolean) {
        val deadline = System.nanoTime() + 15_000_000_000L
        while (System.nanoTime() < deadline) {
            val frame = render(System.nanoTime())
            if (condition(frame)) return
            Thread.sleep(20)
        }
        snapshot(this, "timeout")
        fail("The reader never reached the expected state")
    }

    private fun ImageComposeScene.click(at: Offset) {
        sendPointerEvent(PointerEventType.Move, at)
        sendPointerEvent(PointerEventType.Press, at)
        render(System.nanoTime())
        sendPointerEvent(PointerEventType.Release, at)
        render(System.nanoTime())
    }

    private fun ImageComposeScene.key(
        key: Key,
        char: Char,
        ctrl: Boolean = false,
    ) {
        val code = if (ctrl) 0 else char.code
        sendKeyEvent(KeyEvent(key, KeyEventType.KeyDown, codePoint = code, isCtrlPressed = ctrl))
        sendKeyEvent(KeyEvent(key, KeyEventType.KeyUp, codePoint = code, isCtrlPressed = ctrl))
        render(System.nanoTime())
    }

    private fun snapshot(
        scene: ImageComposeScene,
        name: String,
    ) {
        val dir = snapshots ?: return
        dir.mkdirs()
        val png = scene.render(System.nanoTime()).encodeToData(EncodedImageFormat.PNG) ?: return
        File(dir, "$name.png").writeBytes(png.bytes)
    }

    private class Area(
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int,
    )

    private fun pixels(
        image: Image,
        area: Area,
        test: (r: Int, g: Int, b: Int) -> Boolean,
    ): Int {
        val bitmap =
            org.jetbrains.skia.Bitmap
                .makeFromImage(image)
        var count = 0
        for (y in area.top until area.bottom) {
            for (x in area.left until area.right) {
                val c = bitmap.getColor(x, y)
                if (test((c shr 16) and 0xFF, (c shr 8) and 0xFF, c and 0xFF)) count++
            }
        }
        return count
    }

    private fun darkPixels(
        image: Image,
        area: Area,
    ) = pixels(image, area) { r, g, b -> r + g + b < 200 }

    private fun yellowPixels(
        image: Image,
        area: Area,
    ) = pixels(image, area) { r, g, b -> r > 200 && g > 180 && b < 150 }

    private companion object {
        val FIELD = Area(72, 172, 272, 192)
        val CHECK_BOX = Area(72, 212, 92, 232)
        val TEXT_LINE = Area(72, 72, 400, 96)
    }
}
