package dev.nucleusframework.window.tao.deco

import dev.nucleusframework.window.tao.deco.ResizeFrameDecoration.Direction
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ResizeFrameDecorationTest {
    private val decoration = ResizeFrameDecoration(windowHandle = 0L)

    private fun ring(
        x: Float,
        y: Float,
        radius: Float = 12f,
        width: Int = WIDTH,
        height: Int = HEIGHT,
    ) = decoration.hitTestRing(x, y, width, height, ringLogical = 48f, cornerRadiusLogical = radius)

    @Test
    fun `with a ring the content keeps its edge pixels`() {
        assertNull(ring(WIDTH - 0.01f, 100f))
        assertNull(ring(0f, 100f))
        assertNull(ring(200f, 0f))
        assertNull(ring(200f, HEIGHT - 0.01f))
    }

    @Test
    fun `the ring resizes from the edge it lies along`() {
        assertEquals(Direction.East, ring(WIDTH.toFloat(), 100f))
        assertEquals(Direction.West, ring(-0.01f, 100f))
        assertEquals(Direction.North, ring(200f, -9f))
        assertEquals(Direction.South, ring(200f, HEIGHT + 9f))
    }

    @Test
    fun `the ring resizes diagonally near a corner`() {
        assertEquals(Direction.NorthWest, ring(-4f, -4f))
        assertEquals(Direction.NorthEast, ring(WIDTH + 4f, 19f))
        assertEquals(Direction.SouthWest, ring(19f, HEIGHT + 4f))
        assertEquals(Direction.SouthEast, ring(WIDTH + 4f, HEIGHT - 20f))
        assertEquals(Direction.East, ring(WIDTH + 4f, HEIGHT - 21f))
    }

    @Test
    fun `a rounded corner cuts its sliver out of the content`() {
        assertEquals(Direction.NorthWest, ring(2f, 2f))
        assertEquals(Direction.SouthEast, ring(WIDTH - 2f, HEIGHT - 2f))
        assertNull(ring(4f, 4f))
        assertNull(ring(2f, 2f, radius = 0f))
    }

    @Test
    fun `beyond the ring nothing resizes`() {
        assertNull(ring(WIDTH + 48f, 100f))
        assertNull(ring(-49f, 100f))
        assertNull(ring(0f, 0f, width = 0, height = 0))
    }

    @Test
    fun `a window smaller than two corners still has both`() {
        assertEquals(Direction.NorthEast, ring(35f, 5f, width = 30, height = 30))
        assertEquals(Direction.SouthEast, ring(35f, 25f, width = 30, height = 30))
    }

    @Test
    fun `without a ring the inner band resizes`() {
        assertEquals(Direction.East, decoration.hitTest(WIDTH - 5f, 100f, WIDTH, HEIGHT))
        assertNull(decoration.hitTest(WIDTH - 5.01f, 100f, WIDTH, HEIGHT))
        assertEquals(Direction.NorthWest, decoration.hitTest(4f, 4f, WIDTH, HEIGHT))
        assertNull(decoration.hitTest(WIDTH.toFloat(), 100f, WIDTH, HEIGHT))
        assertEquals(Direction.East, decoration.hitTest(WIDTH - 16f, 100f, WIDTH, HEIGHT, forTouch = true))
    }

    private companion object {
        const val WIDTH = 500
        const val HEIGHT = 400
    }
}
