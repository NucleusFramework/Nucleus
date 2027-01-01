package dev.nucleusframework.window.tao.dnd

import androidx.compose.foundation.draganddrop.dragAndDropTarget
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draganddrop.DragAndDropEvent
import androidx.compose.ui.draganddrop.DragAndDropTarget
import androidx.compose.ui.draganddrop.DragAndDropTransferAction
import androidx.compose.ui.draganddrop.DragAndDropTransferable
import androidx.compose.ui.draganddrop.TaoTransferableAccess
import androidx.compose.ui.geometry.Offset
import dev.nucleusframework.internal.nojavadesktop.NoJavaDesktopHooks
import dev.nucleusframework.window.tao.scene.runTaoSceneTest
import dev.nucleusframework.window.tao.taoPayload
import dev.nucleusframework.window.tao.workspace.positionInWindowPx
import java.awt.datatransfer.DataFlavor
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Inbound drag-and-drop where AWT's drop events cannot be built: a headless
 * AWT (`DropTarget`'s constructors throw `HeadlessException`) and a runtime
 * without `java.desktop` (`NoClassDefFoundError: java/awt/Component`). The
 * first used to lose every drag. The second is checked for the drag path
 * alone: stock Compose needs `java.desktop` to set a scene up.
 *
 * [TaoInboundDragEvents] decides once per process and neither condition can
 * be set up inside the test JVM, so each case runs [TaoHeadlessDndProbe] in a
 * JVM of its own, on this test's class path. The probe goes through the
 * production path: [TaoSceneDnD] builds the events, the public accessors read
 * them. The headful full-JDK side, where `event.awtTransferable` must keep
 * working (#912), is [TaoSyntheticDndTest].
 */
class TaoHeadlessDndTest {
    @Test
    fun `a drag reaches a Compose drop target when AWT is headless`() {
        runProbe(jvmArgs = listOf("-Djava.awt.headless=true"), mode = TaoHeadlessDndProbe.MODE_SCENE)
    }

    @Test
    fun `drag events are built and read on a runtime without java_desktop`() {
        runProbe(
            jvmArgs = listOf("--limit-modules", "java.base,java.datatransfer"),
            mode = TaoHeadlessDndProbe.MODE_EVENTS,
        )
    }

    private fun runProbe(
        jvmArgs: List<String>,
        mode: String,
    ) {
        val command =
            buildList {
                add(File(File(System.getProperty("java.home"), "bin"), "java").absolutePath)
                addAll(jvmArgs)
                add(TaoHeadlessDndProbe::class.java.name)
                add(mode)
            }
        val output = Files.createTempFile("tao-headless-dnd", ".log").toFile()
        val builder = ProcessBuilder(command).redirectErrorStream(true).redirectOutput(output)
        builder.environment()["CLASSPATH"] = System.getProperty("java.class.path")
        val process = builder.start()
        try {
            assertTrue(
                process.waitFor(PROBE_TIMEOUT_SECONDS, TimeUnit.SECONDS),
                "probe $jvmArgs $mode timed out: ${output.readText()}",
            )
            assertEquals(0, process.exitValue(), "probe $jvmArgs $mode: ${output.readText()}")
        } finally {
            if (process.isAlive) process.destroyForcibly()
            output.delete()
        }
    }

    private companion object {
        const val PROBE_TIMEOUT_SECONDS = 120L
    }
}

/**
 * The child JVM of [TaoHeadlessDndTest]. Exits 0 when every check held; a
 * failed check is an uncaught exception, so a non-zero exit with its trace.
 *
 * [MODE_EVENTS] uses nothing beyond `java.base` and `java.datatransfer`, so it
 * runs under `--limit-modules java.base,java.datatransfer`. [MODE_SCENE] adds
 * a real Compose scene, which needs `java.desktop`, and is run headless.
 */
@OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
internal object TaoHeadlessDndProbe {
    const val MODE_EVENTS = "events"
    const val MODE_SCENE = "scene"

    private val file = File("dossier é/report.pdf").absolutePath
    private const val TEXT = "hello"
    private const val URI = "https://example.com/images/cat.png"

    @JvmStatic
    fun main(args: Array<String>) {
        check(!TaoInboundDragEvents.awtBacked) { "this JVM can build AWT drop events: the probe proves nothing" }
        events()
        outbound()
        TaoOutboundFilesTest().`native paths reach the launcher unchanged and complete once`()
        if (args.single() == MODE_SCENE) dropOnScene()
        exitProcess(0)
    }

    /** What the hosts' `InboundDnDCallback` builds, read the way an application reads it. */
    private fun events() {
        val payload = TaoSceneDnD.inboundPayload(files = arrayOf(file), text = TEXT, uris = arrayOf(URI))
        for (drop in listOf(false, true)) {
            val event = TaoSceneDnD.makeEvent(xPx = 12, yPx = 34, data = payload, drop = drop)
            val native = event.nativeEvent
            check(native is TaoPlainDragEvent && native.isDrop == drop) { "unexpected native event $native" }
            check(event.action == DragAndDropTransferAction.Copy) { "action ${event.action}" }
            check(event.positionInWindowPx() == Offset(12f, 34f)) { "position ${event.positionInWindowPx()}" }
            val read = checkNotNull(event.taoPayload) { "no taoPayload on $native" }
            check(read.files == listOf(file) && read.text == TEXT && read.uris == listOf(URI)) {
                "payload files=${read.files} text=${read.text} uris=${read.uris}"
            }
            // What the plugin's noJavaDesktop transform makes of `event.awtTransferable`.
            val transferable = NoJavaDesktopHooks.dropTransferable(native)
            check(transferable.getTransferData(DataFlavor.javaFileListFlavor) == listOf(File(file))) { "files lost" }
        }

        // The leave event: no data, a position outside the window.
        val leave = TaoSceneDnD.makeEvent(xPx = -1, yPx = -1, data = null, drop = false)
        check(leave.taoPayload?.isEmpty == true) { "leave payload ${leave.taoPayload}" }
        check(leave.positionInWindowPx() == Offset(-1f, -1f)) { "leave position ${leave.positionInWindowPx()}" }

        // An event that is not ours must not send the accessors looking for AWT's classes.
        for (foreign in listOf(null, "not a drag event")) {
            val event =
                DragAndDropEvent(
                    action = DragAndDropTransferAction.Copy,
                    nativeEvent = foreign,
                    positionInRootImpl = Offset.Zero,
                )
            check(event.taoPayload == null) { "payload on a foreign event" }
            check(event.positionInWindowPx() == Offset.Unspecified) { "position on a foreign event" }
        }
    }

    /**
     * What `TaoDragAndDropManager` does with a transfer an application or a
     * workspace starts: unwrap Compose's transferable, read files, text and
     * the private token. All of it lives in `java.datatransfer`.
     */
    private fun outbound() {
        val private = DragAndDropTransferable(TaoPrivateTransfer.transferable("token"))
        val unwrapped = checkNotNull(TaoTransferableAccess.toAwt(private)) { "private transfer not unwrapped" }
        check(TaoPrivateTransfer.tokenOf(unwrapped) == "token") { "private token lost" }

        val data = TaoDropTransferable(TaoSceneDnD.inboundPayload(files = arrayOf(file), text = TEXT))
        val awt = checkNotNull(TaoTransferableAccess.toAwt(DragAndDropTransferable(data))) { "transfer not unwrapped" }
        check(awt.getTransferData(DataFlavor.javaFileListFlavor) == listOf(File(file))) { "files lost" }
        check(awt.getTransferData(DataFlavor.stringFlavor) == TEXT) { "text lost" }
        check(TaoPrivateTransfer.tokenOf(awt) == null) { "a data transfer carries no private token" }
    }

    /** Enter, hover, drop and leave through [TaoSceneDnD.InboundState] onto a real `dragAndDropTarget`. */
    private fun dropOnScene() =
        runTaoSceneTest(width = 200, height = 200) {
            val hover = TaoSceneDnD.inboundPayload(files = arrayOf(file))
            val dropped = TaoSceneDnD.inboundPayload(files = arrayOf(file), text = TEXT, uris = arrayOf(URI))
            var entered = 0
            var exited = 0
            val moved = mutableListOf<Offset>()
            var droppedEvent: DragAndDropEvent? = null
            val target =
                object : DragAndDropTarget {
                    override fun onEntered(event: DragAndDropEvent) {
                        entered++
                    }

                    override fun onMoved(event: DragAndDropEvent) {
                        moved += event.positionInWindowPx()
                    }

                    override fun onExited(event: DragAndDropEvent) {
                        exited++
                    }

                    override fun onDrop(event: DragAndDropEvent): Boolean {
                        droppedEvent = event
                        return true
                    }
                }
            setContent {
                Box(
                    Modifier
                        .fillMaxSize()
                        .dragAndDropTarget(
                            shouldStartDragAndDrop = { event -> event.taoPayload?.files == listOf(file) },
                            target = target,
                        ),
                )
            }
            frameUntilIdle()

            val root = scene.rootDragAndDropNode
            val dnd = TaoSceneDnD.InboundState()

            // No hover data: the target's own test refuses, as it would with AWT events.
            check(!dnd.onDragEnter(node = root, x = 100, y = 100)) { "an empty drag was accepted" }

            dnd.onDragData(hover)
            check(dnd.onDragEnter(node = root, x = 100, y = 100)) { "the drag was refused" }
            check(dnd.onDragOver(node = root, x = 110, y = 90)) { "no eligible target while hovering" }
            frameUntilIdle()
            check(entered >= 1) { "onEntered never ran" }
            check(moved.lastOrNull() == Offset(110f, 90f)) { "moved to $moved" }

            dnd.onDragLeave(node = root)
            frameUntilIdle()
            check(exited >= 1) { "onExited never ran" }

            dnd.onDragData(hover)
            check(dnd.onDragEnter(node = root, x = 100, y = 100)) { "the second drag was refused" }
            check(dnd.onDrop(node = root, x = 120, y = 80, data = dropped)) { "the drop was refused" }
            frameUntilIdle()
            val event = checkNotNull(droppedEvent) { "onDrop never ran" }
            check(event.nativeEvent is TaoPlainDragEvent) { "unexpected native event ${event.nativeEvent}" }
            check(event.positionInWindowPx() == Offset(120f, 80f)) { "dropped at ${event.positionInWindowPx()}" }
            val read = checkNotNull(event.taoPayload) { "no taoPayload on the drop" }
            check(read.files == listOf(file) && read.text == TEXT && read.uris == listOf(URI)) {
                "payload files=${read.files} text=${read.text} uris=${read.uris}"
            }
        }
}
