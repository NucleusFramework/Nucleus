package dev.nucleusframework.pdf

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.jetbrains.skia.Image
import java.io.File
import java.lang.management.ManagementFactory
import kotlin.test.Test

/**
 * [PdfReader] off screen on a real document, the way a user reads it: open, first page drawn,
 * then 30 page jumps with frames in between. Reports the time to the first drawn page and the
 * CPU time of the threads the reader hands work to (PDFium's renders, text, links, forms),
 * the figure every waste shows up in. Off by default: `-PpdfBench=<file.pdf>`. Asserts nothing.
 */
class PdfReaderBenchmarkTest {
    @Test
    fun readThrough() {
        val file = System.getProperty("nucleus.pdf.bench")?.ifEmpty { null }?.takeIf { it != "fixture" } ?: return
        val bytes = File(file).readBytes()
        val threads = ManagementFactory.getThreadMXBean()

        // The work the reader hands off (PDFium on its dispatcher, the effects' I/O): the threads
        // of Dispatchers.Default. The scene's own software rasterization runs on this thread.
        fun workerCpu(): Long =
            Thread
                .getAllStackTraces()
                .keys
                .filter { it.name.startsWith("DefaultDispatcher-worker") }
                .sumOf { threads.getThreadCpuTime(it.threadId()).coerceAtLeast(0) }
        repeat(3) { run ->
            runBlocking {
                val state = PdfReaderState()
                val scene =
                    ImageComposeScene(width = 900, height = 1200, density = Density(1f)) {
                        PdfReader(
                            state,
                            Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(0.dp),
                            pageSpacing = 4.dp,
                        )
                    }
                try {
                    val cpu0 = workerCpu()
                    val t0 = System.nanoTime()
                    state.open(bytes)
                    // First page drawn: its top-left quarter has ink.
                    while (!inked(scene.render(System.nanoTime()))) Thread.sleep(2)
                    val firstPage = (System.nanoTime() - t0) / 1_000_000.0
                    val pages = minOf(state.pageCount, 30)
                    for (p in 1 until pages) {
                        state.goToPage(p)
                        val until = System.nanoTime() + 200_000_000L
                        while (System.nanoTime() < until) {
                            scene.render(System.nanoTime())
                            Thread.sleep(16)
                        }
                    }
                    // Settle: whatever is still queued on PDFium's thread runs to the end.
                    withContext(PdfiumDispatcher) {}
                    scene.render(System.nanoTime())
                    val cpu = (workerCpu() - cpu0) / 1_000_000.0
                    val wall = (System.nanoTime() - t0) / 1_000_000.0
                    println(
                        "[reader-bench] run $run ${File(
                            file,
                        ).name}: first page %.1f ms, %d pages, worker CPU %.0f ms over %.0f ms".format(
                            firstPage,
                            pages,
                            cpu,
                            wall,
                        ),
                    )
                } finally {
                    scene.close()
                    state.dispose()
                }
            }
        }
    }

    private fun inked(image: Image): Boolean {
        val bitmap =
            org.jetbrains.skia.Bitmap
                .makeFromImage(image)
        try {
            for (y in 0 until image.height / 2 step 7) {
                for (x in 0 until image.width / 2 step 7) {
                    val c = bitmap.getColor(x, y)
                    val r = (c shr 16) and 0xFF
                    val g = (c shr 8) and 0xFF
                    val b = c and 0xFF
                    if (r + g + b < 3 * 160) return true
                }
            }
            return false
        } finally {
            bitmap.close()
        }
    }
}
