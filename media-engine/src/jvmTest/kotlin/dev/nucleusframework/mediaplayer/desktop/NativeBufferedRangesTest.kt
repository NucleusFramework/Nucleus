package dev.nucleusframework.mediaplayer.desktop

import dev.nucleusframework.mediaplayer.BufferedRange
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class NativeBufferedRangesTest {
    @Test
    fun aMissingNativeMethodLeavesOlderPlayersUsable() {
        var calls = 0
        val ranges =
            NativeBufferedRanges {
                calls++
                throw UnsatisfiedLinkError("nBufferedRanges")
            }

        repeat(2) { assertNull(ranges.read(1)) }
        assertEquals(1, calls)
    }

    @Test
    fun rangesMayBecomeAvailableAfterTheSourceOpens() {
        var pairs: DoubleArray? = null
        val ranges =
            NativeBufferedRanges { id ->
                assertEquals(4L, id)
                pairs
            }

        assertNull(ranges.read(4))
        pairs = doubleArrayOf()
        assertEquals(emptyList(), ranges.read(4))
        pairs = doubleArrayOf(0.0, 2.0, 6.0, 9.5)
        assertEquals(listOf(BufferedRange(0.0, 2.0), BufferedRange(6.0, 9.5)), ranges.read(4))
    }
}
