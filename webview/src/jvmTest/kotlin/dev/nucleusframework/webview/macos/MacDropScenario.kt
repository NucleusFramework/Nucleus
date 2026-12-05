package dev.nucleusframework.webview.macos

import dev.nucleusframework.webview.torture.Harness
import dev.nucleusframework.webview.torture.Slot
import dev.nucleusframework.webview.torture.check
import dev.nucleusframework.webview.torture.log
import dev.nucleusframework.webview.torture.onMain
import dev.nucleusframework.webview.torture.page
import dev.nucleusframework.webview.torture.waitFor
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.awt.Robot
import java.awt.event.InputEvent
import java.awt.image.BufferedImage
import java.io.File
import java.nio.file.Files
import java.text.Normalizer
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO

/**
 * #1005: files dragged onto a page reach its drop zone. A Compose drag source in the same window
 * starts a real `NSDraggingSession` and the AWT Robot carries it with the real pointer, so the
 * drag goes through AppKit's destination lookup like a drag from Finder. The page records its
 * `dragenter` / `dragleave` / `drop` events and reads every dropped file.
 */
internal fun drop(h: Harness) {
    val dir = Files.createTempDirectory("nucleus-1005-").toFile().apply { deleteOnExit() }
    val png =
        File(dir, "pixel.png").apply {
            deleteOnExit()
            ImageIO.write(BufferedImage(4, 3, BufferedImage.TYPE_INT_RGB), "png", this)
        }
    val txt =
        File(dir, "notes ü 🙂.txt").apply {
            deleteOnExit()
            writeText(TEXT_CONTENT)
        }

    val slot = h.add(Slot(1, page(1, "#fafafa", DROP_ZONE), 10, 10, 560, 360))
    check(h.ready(slot), "WebView finished loading")
    onMain { h.dragFiles = listOf(png, txt) }
    check(waitFor(5000) { h.dragSource != null && h.dropTarget != null }, "drag fixtures laid out")
    Thread.sleep(300)

    val robot = robot() ?: return
    val window = h.window.get()
    val scale = h.density.toDouble()

    fun screen(p: Pair<Int, Int>) = onMain { AppKit.screenPoint(window, p.first, p.second, scale) }
    val source = screen(h.dragSource!!)
    val pageCenter = screen(slot.windowX + (slot.w * scale / 2).toInt() to slot.windowY + (slot.h * scale / 2).toInt())
    val composeTarget = screen(h.dropTarget!!)

    fun state(): JsonObject? =
        h.jsString(slot, "JSON.stringify(window.__drag)")?.let { Json.parseToJsonElement(it).jsonObject }

    fun drops() = state()?.get("drops")?.jsonArray?.size ?: -1

    fun dropAt(i: Int): JsonObject? =
        state()
            ?.get("drops")
            ?.jsonArray
            ?.getOrNull(i)
            ?.jsonObject

    fun count(event: String): Int = state()?.get(event)?.jsonPrimitive?.int ?: 0

    fun JsonObject.strings(key: String): List<String>? = get(key)?.jsonArray?.map { it.jsonPrimitive.content }

    // Two files, one of them an image, onto the page.
    robot.drag(source, pageCenter)
    check(waitFor(5000) { drops() == 1 }, "a drop of two files reaches the page (${state()})")
    val first = dropAt(0)
    val names = first?.strings("names")?.map(::nfc)
    check(names == listOf(png.name, txt.name).map(::nfc), "the page gets both files by name ($names)")
    val sizes = first?.get("sizes")?.jsonArray?.map { it.jsonPrimitive.int }
    check(sizes == listOf(png.length().toInt(), txt.length().toInt()), "and at their sizes ($sizes)")
    val types = first?.strings("types")
    check(types?.firstOrNull() == "image/png", "the image is typed image/png ($types)")
    check(
        waitFor(5000) { dropAt(0)?.get("text")?.jsonPrimitive?.content == TEXT_CONTENT },
        "the page reads the dropped text file (${state()})",
    )
    check(count("enter") >= 1, "the page saw dragenter (${state()})")
    check(h.composeDrops.isEmpty(), "the Compose target got nothing (${h.composeDrops})")

    // An image alone, the second drag of the same process.
    onMain { h.dragFiles = listOf(png) }
    Thread.sleep(300)
    robot.drag(source, pageCenter)
    check(waitFor(5000) { drops() == 2 }, "a second drop, an image alone, reaches the page (${state()})")
    val second = dropAt(1)?.strings("names")
    check(second == listOf(png.name), "with just the image ($second)")

    // Across the page and on to Compose's own drop target: the page sees the drag leave and
    // drops nothing, Compose gets the files.
    onMain { h.dragFiles = listOf(txt) }
    Thread.sleep(300)
    val leavesBefore = count("leave")
    robot.drag(source, composeTarget, via = pageCenter)
    check(
        waitFor(5000) { h.composeDrops.size == 1 },
        "a drag crossing the page still drops on the Compose target (${h.composeDrops})",
    )
    check(
        h.composeDrops.firstOrNull()?.map(::nfc) == listOf(nfc(txt.absolutePath)),
        "with its file (${h.composeDrops})",
    )
    check(drops() == 2, "the page dropped nothing more (${state()})")
    check(count("leave") > leavesBefore, "the page saw the drag leave (${state()})")
}

/** File URLs carry decomposed names (NFD): compare names in one form. */
private fun nfc(s: String): String = Normalizer.normalize(s, Normalizer.Form.NFC)

/** The AWT Robot (it moves the real pointer), or null when this session cannot inject input. */
private fun robot(): Robot? {
    val robot =
        runCatching { CompletableFuture.supplyAsync { Robot() }.get(10, TimeUnit.SECONDS) }
            .onFailure { log("no AWT Robot: $it") }
            .getOrNull()
    check(robot != null, "the AWT Robot is available (Accessibility permission)")
    return robot
}

/**
 * Presses at [from], moves in small steps (past Compose's touch slop, so the source opens the
 * native session) through [via] to [to], hovers a little there and releases.
 */
private fun Robot.drag(
    from: Pair<Int, Int>,
    to: Pair<Int, Int>,
    via: Pair<Int, Int>? = null,
) {
    mouseMove(from.first, from.second)
    Thread.sleep(STEP_MS * 3)
    mousePress(InputEvent.BUTTON1_DOWN_MASK)
    try {
        Thread.sleep(STEP_MS)
        var at = from
        for (target in listOfNotNull(via, to)) {
            for (step in 1..STEPS) {
                val x = at.first + (target.first - at.first) * step / STEPS
                val y = at.second + (target.second - at.second) * step / STEPS
                mouseMove(x, y)
                Thread.sleep(STEP_MS)
            }
            at = target
            // At rest over the target for a while: AppKit sends draggingUpdated: there, and
            // WebKit answers it asynchronously from the web process.
            repeat(HOVER_STEPS) { i ->
                mouseMove(target.first + if (i % 2 == 0) JIGGLE else 0, target.second)
                Thread.sleep(STEP_MS * 2)
            }
        }
    } finally {
        mouseRelease(InputEvent.BUTTON1_DOWN_MASK)
    }
    Thread.sleep(STEP_MS * 5)
}

private const val STEPS = 16
private const val STEP_MS = 40L
private const val HOVER_STEPS = 8
private const val JIGGLE = 4
private const val TEXT_CONTENT = "dropped by #1005 — ünïcødé 🙂"

private val DROP_ZONE =
    """
    <div id="zone" style="position:fixed;left:0;top:0;right:0;bottom:0">drop here</div>
    <script>
    window.__drag = {enter: 0, leave: 0, drops: []};
    addEventListener('dragenter', e => { e.preventDefault(); __drag.enter++; });
    addEventListener('dragover', e => { e.preventDefault(); e.dataTransfer.dropEffect = 'copy'; });
    addEventListener('dragleave', e => { __drag.leave++; });
    addEventListener('drop', e => {
      e.preventDefault();
      const files = Array.from(e.dataTransfer.files);
      const d = {names: files.map(f => f.name), sizes: files.map(f => f.size), types: files.map(f => f.type)};
      __drag.drops.push(d);
      const t = files.find(f => f.name.endsWith('.txt'));
      if (t) t.text().then(s => { d.text = s; }, err => { d.text = 'error: ' + err; });
    });
    </script>
    """.trimIndent()
