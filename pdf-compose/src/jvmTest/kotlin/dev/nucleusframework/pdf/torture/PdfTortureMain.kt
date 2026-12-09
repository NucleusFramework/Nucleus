package dev.nucleusframework.pdf.torture

import androidx.compose.ui.graphics.asSkiaBitmap
import dev.nucleusframework.pdf.ColoredPdf
import dev.nucleusframework.pdf.PdfFuzzer
import dev.nucleusframework.pdf.PdfReaderState
import dev.nucleusframework.pdf.RenderQuality
import dev.nucleusframework.pdf.internal.RENDER_ANNOTATIONS
import dev.nucleusframework.pdf.internal.interopScope
import dev.nucleusframework.pdf.internal.pdfiumAlloc
import dev.nucleusframework.pdf.internal.pdfiumCloseDocument
import dev.nucleusframework.pdf.internal.pdfiumClosePage
import dev.nucleusframework.pdf.internal.pdfiumFree
import dev.nucleusframework.pdf.internal.pdfiumLoadPage
import dev.nucleusframework.pdf.internal.pdfiumOpenDocument
import dev.nucleusframework.pdf.internal.pdfiumRenderPage
import dev.nucleusframework.pdf.openPdfDocument
import dev.nucleusframework.pdf.pdfiumThread
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import java.io.File
import java.lang.management.ManagementFactory
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import kotlin.system.exitProcess

/**
 * One torture scenario per JVM (`PdfTortureTest` starts it): a native crash or a PDFium hang
 * takes this process down, not the test runner, and the input being processed is on disk.
 * Reports `CHECK ok|fail <name> <detail>` lines; exits 0 when every check passed.
 *
 * Arguments: `<scenario> <seed> <scale> <output dir> [input file for replay]`.
 */
fun main(args: Array<String>) {
    val (scenario, seed, scale, out) = args
    val outDir = File(out).apply { mkdirs() }
    val random = Random(seed.toLong())
    println("[torture] pdf-compose $scenario seed=$seed scale=$scale")
    val failures =
        runBlocking(Dispatchers.Default) {
            when (scenario) {
                "fuzz" -> fuzz(random, 1500 * scale.toInt(), outDir)
                "leak" -> leak(random, scale.toInt())
                "replay" -> replay(File(args[4]))
                else -> error("unknown scenario $scenario")
            }
        }
    exitProcess(if (failures == 0) 0 else 1)
}

private fun report(
    ok: Boolean,
    name: String,
    detail: String,
) = println("CHECK ${if (ok) "ok" else "fail"} $name $detail")

private suspend fun fuzz(
    random: Random,
    iterations: Int,
    outDir: File,
): Int {
    val fuzzer = PdfFuzzer(random)
    val current = File(outDir, "fuzz-current.pdf")
    val recipe = File(outDir, "fuzz-current.txt")
    val outcomes = HashMap<String, Int>()
    var failures = 0
    var slowest = 0L
    repeat(iterations) { iteration ->
        val (how, bytes) = fuzzer.next()
        // On disk before PDFium sees it: a crash or a hang leaves the culprit behind.
        current.writeBytes(bytes)
        recipe.writeText("iteration $iteration: $how (${bytes.size} bytes)\n")
        val started = System.nanoTime()
        val outcome =
            try {
                fuzzer.exercise(bytes)
            } catch (e: AssertionError) {
                failures++
                val kept = File(outDir, "fuzz-fail-$iteration.pdf").also { current.copyTo(it, overwrite = true) }
                report(false, "fuzz-contract", "iteration $iteration ($how): ${e.message} -> ${kept.name}")
                "contract"
            }
        val millis = (System.nanoTime() - started) / 1_000_000
        slowest = maxOf(slowest, millis)
        if (millis > SLOW_INPUT_MS) {
            failures++
            File(outDir, "fuzz-slow-$iteration.pdf").also { current.copyTo(it, overwrite = true) }
            report(false, "fuzz-slow", "iteration $iteration ($how) took $millis ms")
        }
        val kind = outcome.substringBefore(':').let { if (it == "refused") outcome.take(60) else it }
        outcomes[kind] = (outcomes[kind] ?: 0) + 1
    }
    report(failures == 0, "fuzz", "$iterations inputs, slowest $slowest ms, outcomes $outcomes")
    // Opened and refused inputs must both be common, or the mutations stopped reaching PDFium.
    val opened = outcomes.filterKeys { it == "opened" }.values.sum()
    report(opened > iterations / 10, "fuzz-coverage", "$opened of $iterations inputs opened")
    return failures + (if (opened > iterations / 10) 0 else 1)
}

/** Times every operation on one input: what a slow or crashing fuzz input does, step by step. */
private suspend fun replay(file: File): Int {
    val bytes = file.readBytes()

    suspend fun <T> timed(
        what: String,
        block: suspend () -> T,
    ): T {
        println("replay: $what ...")
        val started = System.nanoTime()
        val result = block()
        println("replay: $what took ${(System.nanoTime() - started) / 1_000_000} ms")
        return result
    }
    val doc =
        try {
            timed("open ${file.name} (${bytes.size} bytes)") { openPdfDocument(bytes, null) }
        } catch (e: Exception) {
            println("replay: open refused: $e")
            return 0
        }
    try {
        for (page in 0 until doc.pageCount) {
            timed("page $page size") { doc.pageSize(page) }
            timed("page $page render FULL 96x96") { doc.renderPage(page, 96, 96, RenderQuality.FULL) }
            timed("page $page render PREVIEW 96x96") { doc.renderPage(page, 96, 96, RenderQuality.PREVIEW) }
            val text = timed("page $page text") { doc.pageText(page) }
            val layout = timed("page $page layout") { doc.pageTextLayout(page) }
            val units = (0 until layout.charCount).map { layout.codepoint(it) }
            println("replay: text ${text.length} units ${text.map { it.code.toString(16) }}")
            println("replay: layout ${units.size} chars ${units.map { it.toString(16) }}")
            timed("page $page links") { doc.pageLinks(page).links.size }
        }
    } finally {
        doc.close()
    }
    return 0
}

/**
 * Native memory, measured by the OS (resident set): every way of opening, using and dropping a
 * document, repeated until a leak of one document per round would stand out. The documents are
 * padded to 2 MB, the copy PDFium keeps for each open document.
 */
private suspend fun leak(
    random: Random,
    scale: Int,
): Int {
    val pdf = ColoredPdf(id = 1, pageCount = 3, padding = 2 * 1024 * 1024)

    suspend fun cycle() {
        val doc = openPdfDocument(pdf.bytes, null)
        try {
            doc.renderPage(0, 256, 256, RenderQuality.FULL)?.asSkiaBitmap()?.close()
            doc.renderPage(2, 64, 64, RenderQuality.PREVIEW)?.asSkiaBitmap()?.close()
            doc.pageText(1)
            doc.pageTextLayout(1)
            doc.pageLinks(0)
            doc.pageLinks(1)
        } finally {
            doc.close()
        }
    }

    suspend fun settledRss(): Long {
        // Skia bitmaps are freed by their cleaner, and closes are queued: let both land.
        openPdfDocument(pdf.bytes, null).close()
        repeat(4) {
            System.gc()
            delay(150)
        }
        return rssBytes()
    }

    suspend fun cancelledOpens(rounds: Int) =
        repeat(rounds) {
            withContext(Dispatchers.Default) {
                val job = launch { openPdfDocument(pdf.bytes, null).close() }
                // Cancel anywhere in the open: before PDFium runs, while it runs, as it returns.
                if (random.nextBoolean()) yield() else delay(random.nextLong(0, 2))
                job.cancel()
            }
        }

    suspend fun stateChurn(rounds: Int) =
        repeat(rounds) {
            withContext(Dispatchers.Default) {
                val state = PdfReaderState()
                val opening = launch { state.open(pdf.bytes) }
                launch { repeat(3) { state.renderPage(it, 64, 64) } }
                if (random.nextBoolean()) delay(random.nextLong(0, 3))
                state.dispose()
                // A late open after dispose must not leave a document behind either.
                launch { state.open(pdf.bytes) }
                opening.join()
            }
        }

    var failures = 0

    /**
     * Runs [work] once to warm up (allocator high-water marks, JIT, caches), then [rounds]
     * more times: a leak of one 2 MB document per round grows linearly, a high-water mark not.
     */
    suspend fun phase(
        name: String,
        rounds: Int,
        judged: Boolean = true,
        work: suspend (Int) -> Unit,
    ) {
        work(rounds / 2)
        val before = settledRss()
        work(rounds)
        val after = settledRss()
        val growth = (after - before) / (1024 * 1024)
        val ok = !judged || growth < LEAK_BUDGET_MB
        if (!ok) failures++
        report(
            ok,
            "leak-$name${if (judged) "" else " (priming, not judged)"}",
            "$rounds rounds: RSS ${before / (1024 * 1024)} -> ${after / (1024 * 1024)} MB (+$growth MB)",
        )
    }

    // Control: written 256 x 256 Skia bitmaps (written, or their pages never become resident),
    // dropped without close, no PDFium at all. They are freed by Skia's cleaner after a GC, and
    // nothing forces a GC while the Java heap barely moves: the RSS climbs, then the allocator
    // keeps its high-water mark. Measured (+150 MB for 1200) and not judged. It does not prime
    // a plateau on Linux (+154 MB at 1x, +454 MB at 3x: glibc hands the pages back and the next
    // drop climbs again), so every judged phase closes its bitmaps: they measure what PDFium and
    // nucleus_pdf keep, never when Skia's cleaner runs.
    phase("control-unclosed-bitmaps", 600 * scale, judged = false) { rounds ->
        repeat(rounds) {
            org.jetbrains.skia.Bitmap().apply {
                allocN32Pixels(256, 256)
                erase(0xFF00FF00.toInt())
            }
        }
    }
    phase("open-close", 600 * scale) { rounds -> repeat(rounds) { openPdfDocument(pdf.bytes, null).close() } }
    // One document kept open and rendered again and again: a reader re-rendering pages as the
    // user zooms and scrolls for hours. What leaks per render is freed at close only, so the
    // open / close cycles below would never see it.
    // The same renders straight into one native buffer through the C API: no Skia bitmap, no
    // Compose, no page cache. Tells PDFium and nucleus_pdf.c apart from the Kotlin side.
    phase("render-native", 600 * scale) { rounds -> renderNative(pdf.bytes, rounds) }
    phase("render-closed", 600 * scale) { rounds ->
        val doc = openPdfDocument(pdf.bytes, null)
        repeat(rounds) { doc.renderPage(it % 3, 256, 256, RenderQuality.PREVIEW)?.asSkiaBitmap()?.close() }
        doc.close()
    }
    for (quality in RenderQuality.entries) {
        phase("render-${quality.name.lowercase()}", 600 * scale) { rounds ->
            val doc = openPdfDocument(pdf.bytes, null)
            repeat(rounds) { doc.renderPage(it % 3, 256, 256, quality)?.asSkiaBitmap()?.close() }
            doc.close()
        }
    }
    phase("text-links", 600 * scale) { rounds ->
        val doc = openPdfDocument(pdf.bytes, null)
        repeat(rounds) {
            doc.pageTextLayout(it % 3)
            doc.pageLinks(it % 3)
            doc.pageText(it % 3)
        }
        doc.close()
    }
    phase("cycles", 600 * scale) { rounds -> repeat(rounds) { cycle() } }
    phase("cancelled-open", 400 * scale) { cancelledOpens(it) }
    phase("state-dispose", 200 * scale) { stateChurn(it) }
    return failures
}

private suspend fun renderNative(
    bytes: ByteArray,
    rounds: Int,
) {
    // The PDFium thread is the one PdfDocument uses: open one through it, then reach C directly.
    openPdfDocument(bytes, null).close()
    withContext(pdfiumThread) {
        val error = IntArray(1)
        val doc = interopScope { pdfiumOpenDocument(input(bytes), bytes.size, 0L, output(error)) }
        check(doc != 0L) { "open failed ${error[0]}" }
        val pixels = pdfiumAlloc(256 * 256 * 4)
        repeat(rounds) {
            val page = pdfiumLoadPage(doc, it % 3)
            pdfiumRenderPage(page, pixels, 256, 256, 256 * 4, if (it % 2 == 0) RENDER_ANNOTATIONS else 0)
            pdfiumClosePage(page)
        }
        pdfiumFree(pixels)
        pdfiumCloseDocument(doc)
    }
}

/** Resident set size from the OS: `ps` on macOS and Linux, private bytes on Windows. */
private fun rssBytes(): Long {
    val pid = ProcessHandle.current().pid()
    if (System.getProperty("os.name").startsWith("Windows")) {
        val os = ManagementFactory.getOperatingSystemMXBean() as com.sun.management.OperatingSystemMXBean
        return os.committedVirtualMemorySize
    }
    val process = ProcessBuilder("ps", "-o", "rss=", "-p", pid.toString()).redirectErrorStream(true).start()
    val text =
        process.inputStream
            .bufferedReader()
            .readText()
            .trim()
    process.waitFor(10, TimeUnit.SECONDS)
    return text.toLong() * 1024
}

private const val SLOW_INPUT_MS = 10_000L

private const val LEAK_BUDGET_MB = 96
