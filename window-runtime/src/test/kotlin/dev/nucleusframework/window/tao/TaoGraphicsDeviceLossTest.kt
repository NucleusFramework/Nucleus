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

        TaoApplication.reportGraphicsDeviceLost(recovered = false)
        TaoApplication.reportGraphicsDeviceLost(recovered = false)
        TaoApplication.onGraphicsDeviceLost { events += "late" }

        assertEquals(listOf("current"), events)
    }

    @Test
    fun `a loss reported before registration is delivered on registration`() {
        var delivered = 0
        TaoApplication.reportGraphicsDeviceLost(recovered = false)
        TaoApplication.onGraphicsDeviceLost { delivered++ }
        TaoApplication.reportGraphicsDeviceLost(recovered = false)

        assertEquals(1, delivered)
    }

    @Test
    fun `a recovered device can report another loss`() {
        val results = mutableListOf<Boolean>()
        TaoApplication.onGraphicsDeviceLost { results += it }

        TaoApplication.reportGraphicsDeviceLost(recovered = true)
        TaoApplication.reportGraphicsDeviceLost(recovered = true)
        TaoApplication.reportGraphicsDeviceLost(recovered = false)
        TaoApplication.reportGraphicsDeviceLost(recovered = false)

        assertEquals(listOf(true, true, false), results)
    }

    @Test
    fun `a new run clears both the listener and the deduplication state`() {
        val events = mutableListOf<String>()
        TaoApplication.onGraphicsDeviceLost { events += "old" }
        TaoApplication.reportGraphicsDeviceLost(recovered = false)

        TaoApplication.resetGraphicsDeviceLoss()
        TaoApplication.reportGraphicsDeviceLost(recovered = false)
        TaoApplication.onGraphicsDeviceLost { events += "new" }

        assertEquals(listOf("old", "new"), events)
    }
}
