package dev.nucleusframework.window.tao.headful

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.draganddrop.dragAndDropSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draganddrop.DragAndDropTransferAction
import androidx.compose.ui.draganddrop.DragAndDropTransferData
import androidx.compose.ui.draganddrop.DragAndDropTransferable
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import dev.nucleusframework.core.runtime.Platform
import dev.nucleusframework.window.tao.TaoDnDDiagnostics
import java.awt.Rectangle
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import java.awt.datatransfer.UnsupportedFlavorException
import java.awt.image.BufferedImage
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * #1082 — an outbound drag on macOS must show the Compose drag decoration
 * (`drawDragDecoration` at `decorationSize`) under the pointer, held at the
 * point it was grabbed (`dragDecorationOffset`), instead of AppKit's default
 * file icon (or nothing, for text) anchored at the view's bottom-left corner.
 *
 * Real OS input through the AWT Robot starts a real `NSDraggingSession`;
 * mid-drag, with the button still held, the screen around the pointer is
 * captured and the decoration's colour is located in it.
 */
internal object MacOsOutboundDragImageHeadfulCases {
    fun all(): List<TaoWindowTestCase> =
        listOf(
            imageCase("#1082 a file drag shows the Compose drag decoration at the pointer") {
                Offered(files = listOf(dragFile()))
            },
            imageCase("#1082 a text drag shows the Compose drag decoration at the pointer") {
                Offered(text = "dragged by #1082")
            },
        )

    @OptIn(ExperimentalFoundationApi::class, ExperimentalComposeUiApi::class)
    private fun imageCase(
        name: String,
        transferable: () -> Transferable,
    ): TaoWindowTestCase {
        val scene = AtomicReference(IntSize.Zero)
        val sourceAt = AtomicReference(Offset.Unspecified)
        return TaoWindowTestCase(
            name = name,
            skip = ::macOnly,
            size = DpSize(WINDOW_DP.dp, WINDOW_DP.dp),
            paintDefaultBackground = false,
            content = {
                Box(
                    Modifier
                        .fillMaxSize()
                        .background(Color(BACKGROUND_COLOR))
                        .onGloballyPositioned { scene.set(it.size) },
                ) {
                    Box(
                        Modifier
                            .offset(SOURCE_OFFSET_DP.dp, SOURCE_OFFSET_DP.dp)
                            .size(SOURCE_DP.dp)
                            .background(Color(SOURCE_COLOR))
                            .onGloballyPositioned { sourceAt.set(it.positionInRoot()) }
                            .dragAndDropSource(
                                drawDragDecoration = { drawRect(Color(DECORATION_COLOR)) },
                            ) { grabbedAt ->
                                DragAndDropTransferData(
                                    transferable = DragAndDropTransferable(transferable()),
                                    supportedActions = listOf(DragAndDropTransferAction.Copy),
                                    // Hold the decoration where it was grabbed.
                                    dragDecorationOffset = -grabbedAt,
                                )
                            },
                    )
                }
            },
        ) {
            awaitUntil("scene measured") { scene.get().width > 0 && sourceAt.get() != Offset.Unspecified }
            val scale = window.scaleFactor.takeIf { it > 0f } ?: 1f
            val sourcePx = SOURCE_DP * scale
            val driver = RobotPointerDriver(window) { scene.get() }
            val from = sourceAt.get() + Offset(sourcePx / 2f, sourcePx / 2f)
            val to = from + Offset(DRAG_DX_DP * scale, DRAG_DY_DP * scale)
            window.focus()
            settle()
            driver.moveTo(from)
            driver.press()
            var shot: BufferedImage? = null
            var pointer: java.awt.Point? = null
            try {
                for (step in 1..DRAG_STEPS) {
                    val t = step.toFloat() / DRAG_STEPS
                    driver.moveTo(from + (to - from) * t)
                    settle(STEP_MILLIS)
                }
                settle(SETTLE_IN_DRAG_MILLIS)
                pointer = checkNotNull(HeadfulRobot.lastAimPoint) { "no aim point" }
                val half = SOURCE_DP + CAPTURE_MARGIN_PT
                shot = HeadfulRobot.capture(Rectangle(pointer.x - half, pointer.y - half, 2 * half, 2 * half))
            } finally {
                // Escape-free cancel: drop back on the source's own window,
                // where nothing accepts it.
                driver.release()
            }
            val image = checkNotNull(shot) { "screen capture unavailable: ${HeadfulRobot.unavailableReason}" }
            val box = decorationBounds(image)
            val detail =
                "pointer=$pointer bbox=$box image=${image.width}x${image.height} " +
                    "dnd=${TaoDnDDiagnostics.lastMessage.value}"
            check(box != null) { "the drag decoration is not on screen near the pointer: $detail" }
            // Capture pixels per point: Robot may hand back a HiDPI image.
            val ppp = image.width.toFloat() / (2 * (SOURCE_DP + CAPTURE_MARGIN_PT))
            val widthPt = box.width / ppp
            val heightPt = box.height / ppp
            check(abs(widthPt - SOURCE_DP) <= SIZE_TOLERANCE_PT && abs(heightPt - SOURCE_DP) <= SIZE_TOLERANCE_PT) {
                "decoration is ${widthPt}x$heightPt pt, expected ${SOURCE_DP}x$SOURCE_DP: $detail"
            }
            // Grabbed at its centre, so the pointer must sit at its centre.
            val centreX = (box.x + box.width / 2f) / ppp - (SOURCE_DP + CAPTURE_MARGIN_PT)
            val centreY = (box.y + box.height / 2f) / ppp - (SOURCE_DP + CAPTURE_MARGIN_PT)
            check(abs(centreX) <= POSITION_TOLERANCE_PT && abs(centreY) <= POSITION_TOLERANCE_PT) {
                "decoration centre is (${centreX.roundToInt()}, ${centreY.roundToInt()}) pt off the pointer: $detail"
            }
        }
    }

    /** Bounding box of the decoration-coloured pixels in [image], or `null` when there are too few. */
    private fun decorationBounds(image: BufferedImage): Rectangle? {
        var minX = Int.MAX_VALUE
        var minY = Int.MAX_VALUE
        var maxX = -1
        var maxY = -1
        var count = 0
        for (y in 0 until image.height) {
            for (x in 0 until image.width) {
                if (!isDecoration(image.getRGB(x, y))) continue
                count++
                if (x < minX) minX = x
                if (y < minY) minY = y
                if (x > maxX) maxX = x
                if (y > maxY) maxY = y
            }
        }
        if (count < MIN_DECORATION_PIXELS) return null
        return Rectangle(minX, minY, maxX - minX + 1, maxY - minY + 1)
    }

    /** Magenta-ish: AppKit may draw the drag image slightly translucent over the background. */
    private fun isDecoration(rgb: Int): Boolean {
        val r = (rgb shr 16) and 0xFF
        val g = (rgb shr 8) and 0xFF
        val b = rgb and 0xFF
        return r > 150 && b > 150 && g < 110
    }

    private fun macOnly(): String? =
        if (Platform.Current != Platform.MacOS) "macOS NSDraggingSession" else robotDriverSkipReason()

    private fun dragFile(): File =
        File.createTempFile("nucleus-1082-", ".txt").apply {
            deleteOnExit()
            writeText("dragged by #1082")
        }

    /** Offers files (`javaFileListFlavor`) or text (`stringFlavor`). */
    private class Offered(
        private val files: List<File> = emptyList(),
        private val text: String? = null,
    ) : Transferable {
        private val flavors =
            buildList {
                if (files.isNotEmpty()) add(DataFlavor.javaFileListFlavor)
                if (text != null) add(DataFlavor.stringFlavor)
            }.toTypedArray()

        override fun getTransferDataFlavors(): Array<DataFlavor> = flavors

        override fun isDataFlavorSupported(flavor: DataFlavor?): Boolean = flavor in flavors

        override fun getTransferData(flavor: DataFlavor?): Any =
            when (flavor) {
                DataFlavor.javaFileListFlavor if files.isNotEmpty() -> files
                DataFlavor.stringFlavor if text != null -> text
                else -> throw UnsupportedFlavorException(flavor)
            }
    }

    private const val WINDOW_DP = 420
    private const val SOURCE_DP = 64
    private const val SOURCE_OFFSET_DP = 40
    private const val DRAG_DX_DP = 180
    private const val DRAG_DY_DP = 200
    private const val DRAG_STEPS = 12
    private const val STEP_MILLIS = 40L
    private const val SETTLE_IN_DRAG_MILLIS = 300L
    private const val CAPTURE_MARGIN_PT = 24
    private const val SIZE_TOLERANCE_PT = 6f
    private const val POSITION_TOLERANCE_PT = 6f
    private const val MIN_DECORATION_PIXELS = 200
    private const val BACKGROUND_COLOR = 0xFF2E7D32
    private const val SOURCE_COLOR = 0xFF3B6EA5
    private const val DECORATION_COLOR = 0xFFFF00FF
}
