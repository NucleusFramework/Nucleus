package dev.nucleusframework.window.tao

import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

class TaoGraphicsDeviceLossTest {
    @BeforeTest
    @AfterTest
    fun resetLoss() {
        TaoApplication.resetGraphicsDeviceLoss()
    }

    @Test
    fun `a loss without windows is delivered once to the current listener`() {
        val events = mutableListOf<String>()
        TaoApplication.onGraphicsDeviceLost { events += "replaced" }
        TaoApplication.onGraphicsDeviceLost { events += "current" }

        TaoApplication.reportGraphicsDeviceLost()
        TaoApplication.reportGraphicsDeviceLost()
        TaoApplication.onGraphicsDeviceLost { events += "late" }

        assertEquals(listOf("current"), events)
    }

    @Test
    fun `a loss reported before registration is delivered on registration`() {
        var delivered = 0
        TaoApplication.reportGraphicsDeviceLost()
        TaoApplication.onGraphicsDeviceLost { delivered++ }
        TaoApplication.reportGraphicsDeviceLost()

        assertEquals(1, delivered)
    }

    @Test
    fun `a new run clears both the listener and the deduplication state`() {
        val events = mutableListOf<String>()
        TaoApplication.onGraphicsDeviceLost { events += "old" }
        TaoApplication.reportGraphicsDeviceLost()

        TaoApplication.resetGraphicsDeviceLoss()
        TaoApplication.reportGraphicsDeviceLost()
        TaoApplication.onGraphicsDeviceLost { events += "new" }

        assertEquals(listOf("old", "new"), events)
    }
}
