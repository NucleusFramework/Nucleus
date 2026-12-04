package dev.nucleusframework.window.tao.event

import androidx.compose.ui.input.pointer.PointerIcon
import dev.nucleusframework.window.tao.TaoCursorIcon
import dev.nucleusframework.window.tao.TaoPointerIcons
import java.awt.Cursor
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.logging.Handler
import java.util.logging.Level
import java.util.logging.LogRecord
import java.util.logging.Logger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TaoCursorMappingTest {
    @Test
    fun `maps Compose standard PointerIcon singletons`() {
        assertEquals(TaoCursorIcon.DEFAULT, PointerIcon.Default.toTaoCursorIconCode())
        assertEquals(TaoCursorIcon.TEXT, PointerIcon.Text.toTaoCursorIconCode())
        assertEquals(TaoCursorIcon.HAND, PointerIcon.Hand.toTaoCursorIconCode())
        assertEquals(TaoCursorIcon.CROSSHAIR, PointerIcon.Crosshair.toTaoCursorIconCode())
    }

    @Test
    fun `maps TaoPointerIcons directly without reflection`() {
        assertEquals(TaoCursorIcon.GRAB, TaoPointerIcons.Grab.toTaoCursorIconCode())
        assertEquals(TaoCursorIcon.GRABBING, TaoPointerIcons.Grabbing.toTaoCursorIconCode())
        assertEquals(TaoCursorIcon.MOVE, TaoPointerIcons.Move.toTaoCursorIconCode())
        assertEquals(TaoCursorIcon.NOT_ALLOWED, TaoPointerIcons.NotAllowed.toTaoCursorIconCode())
        assertEquals(TaoCursorIcon.WAIT, TaoPointerIcons.Wait.toTaoCursorIconCode())
        assertEquals(TaoCursorIcon.PROGRESS, TaoPointerIcons.Progress.toTaoCursorIconCode())
        assertEquals(TaoCursorIcon.HELP, TaoPointerIcons.Help.toTaoCursorIconCode())
        assertEquals(TaoCursorIcon.EW_RESIZE, TaoPointerIcons.ResizeEastWest.toTaoCursorIconCode())
        assertEquals(TaoCursorIcon.NS_RESIZE, TaoPointerIcons.ResizeNorthSouth.toTaoCursorIconCode())
    }

    @Test
    fun `unwraps AWT PointerIcon cursor types`() {
        val expected =
            listOf(
                Cursor.DEFAULT_CURSOR to TaoCursorIcon.DEFAULT,
                Cursor.TEXT_CURSOR to TaoCursorIcon.TEXT,
                Cursor.HAND_CURSOR to TaoCursorIcon.HAND,
                Cursor.CROSSHAIR_CURSOR to TaoCursorIcon.CROSSHAIR,
                Cursor.WAIT_CURSOR to TaoCursorIcon.WAIT,
                Cursor.MOVE_CURSOR to TaoCursorIcon.MOVE,
                Cursor.E_RESIZE_CURSOR to TaoCursorIcon.EW_RESIZE,
                Cursor.W_RESIZE_CURSOR to TaoCursorIcon.EW_RESIZE,
                Cursor.N_RESIZE_CURSOR to TaoCursorIcon.NS_RESIZE,
                Cursor.S_RESIZE_CURSOR to TaoCursorIcon.NS_RESIZE,
                Cursor.NE_RESIZE_CURSOR to TaoCursorIcon.NESW_RESIZE,
                Cursor.SW_RESIZE_CURSOR to TaoCursorIcon.NESW_RESIZE,
                Cursor.NW_RESIZE_CURSOR to TaoCursorIcon.NWSE_RESIZE,
                Cursor.SE_RESIZE_CURSOR to TaoCursorIcon.NWSE_RESIZE,
            )
        for ((awtType, expectedCode) in expected) {
            assertEquals(
                expectedCode,
                PointerIcon(Cursor(awtType)).toTaoCursorIconCode(),
                "AWT cursor type $awtType",
            )
        }
    }

    @Test
    fun `falls back to default and logs a one-shot warning when getCursor is missing`() {
        class ShrunkPointerIcon : PointerIcon

        val records =
            captureCursorWarnings {
                val icon = ShrunkPointerIcon()
                assertEquals(TaoCursorIcon.DEFAULT, icon.toTaoCursorIconCode())
                assertEquals(TaoCursorIcon.DEFAULT, icon.toTaoCursorIconCode())
            }

        assertEquals(1, records.size, "Expected one-shot warning per missing getCursor() class")
        assertTrue(records.single().message.contains("ShrunkPointerIcon"))
        assertTrue(records.single().message.contains("AwtCursor#getCursor()"))
        assertTrue(records.single().thrown is NoSuchMethodException)
    }

    @Test
    fun `concurrent missing getCursor storm logs exactly one warning and never throws`() {
        class ConcurrentShrunkPointerIcon : PointerIcon

        val threads = 16
        val iterationsPerThread = 1_000
        val pool = Executors.newFixedThreadPool(threads)
        val startGate = CountDownLatch(1)
        val icon = ConcurrentShrunkPointerIcon()

        val warnings =
            captureCursorWarnings {
                try {
                    val futures =
                        (0 until threads).map {
                            pool.submit {
                                startGate.await()
                                repeat(iterationsPerThread) {
                                    assertEquals(TaoCursorIcon.DEFAULT, icon.toTaoCursorIconCode())
                                }
                            }
                        }
                    startGate.countDown()
                    for (future in futures) {
                        future.get(10, TimeUnit.SECONDS)
                    }
                } finally {
                    pool.shutdownNow()
                }
            }

        assertEquals(1, warnings.size, "Expected exactly one warning under $threads-thread storm")
    }

    @Test
    fun `handles null and throwing getCursor gracefully`() {
        class NullCursorPointerIcon(
            @Suppress("unused") val cursor: Cursor? = null,
        ) : PointerIcon

        class ThrowingCursorPointerIcon : PointerIcon {
            @Suppress("unused")
            fun getCursor(): Cursor = error("boom")
        }

        val nullWarnings =
            captureCursorWarnings {
                assertEquals(TaoCursorIcon.DEFAULT, NullCursorPointerIcon().toTaoCursorIconCode())
            }
        assertEquals(0, nullWarnings.size, "A null cursor should fall back without a reflection failure warning")

        val throwingWarnings =
            captureCursorWarnings {
                val icon = ThrowingCursorPointerIcon()
                assertEquals(TaoCursorIcon.DEFAULT, icon.toTaoCursorIconCode())
                assertEquals(TaoCursorIcon.DEFAULT, icon.toTaoCursorIconCode())
            }
        assertEquals(1, throwingWarnings.size)
    }

    @Test
    fun `consumer ProGuard rules keep AwtCursor getCursor`() {
        val resource =
            requireNotNull(
                javaClass.classLoader.getResource("META-INF/proguard/nucleus-window-runtime.pro"),
            ) { "META-INF/proguard/nucleus-window-runtime.pro not found on test classpath" }
        val rules = resource.readText()
        assertTrue(
            rules.contains("-keepclassmembers class androidx.compose.ui.input.pointer.AwtCursor") &&
                rules.contains("public java.awt.Cursor getCursor();"),
        )
    }

    private fun captureCursorWarnings(block: () -> Unit): List<LogRecord> {
        val logger = Logger.getLogger("dev.nucleusframework.window.tao.cursor")
        val records = CopyOnWriteArrayList<LogRecord>()
        val handler =
            object : Handler() {
                override fun publish(record: LogRecord) {
                    if (record.level == Level.WARNING) {
                        records += record
                    }
                }

                override fun flush() = Unit

                override fun close() = Unit
            }
        logger.addHandler(handler)
        try {
            block()
        } finally {
            logger.removeHandler(handler)
        }
        return records.toList()
    }
}
