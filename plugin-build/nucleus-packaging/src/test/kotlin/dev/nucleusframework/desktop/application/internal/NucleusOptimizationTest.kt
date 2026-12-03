package dev.nucleusframework.desktop.application.internal

import dev.nucleusframework.desktop.application.dsl.GarbageCollector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NucleusOptimizationTest {
    @Test
    fun `resolve respects master flag and individual overrides`() {
        val allOn = NucleusOptimization.resolve(master = true, singleJar = false, lastJdk = false)
        assertTrue(allOn.serialGc)
        assertTrue(allOn.compactHeap)
        assertFalse(allOn.singleJar)
        assertTrue(allOn.idleGc)
        assertFalse(allOn.lastJdk)
        assertTrue(allOn.partialRedraw)
        assertTrue(allOn.mallocArenas)
    }

    @Test
    fun `optimizationJvmFlags skips already configured flags and honors explicit GC`() {
        val opt = NucleusOptimization.resolve(master = true)
        val existing = listOf("-Xms64m", "-D$NUCLEUS_IDLE_GC_PROPERTY=false")
        val flags = NucleusOptimization.optimizationJvmFlags(opt, existing)
        assertFalse(flags.contains(OPTIMIZED_XMS))
        assertTrue(flags.contains(OPTIMIZED_MAX_RAM_PERCENTAGE))
        assertFalse(flags.contains(OPTIMIZED_IDLE_GC_FLAG))
        assertTrue(flags.contains(OPTIMIZED_PARTIAL_REDRAW_FLAG))
        assertTrue(flags.contains(OPTIMIZED_MALLOC_ARENA_MAX_FLAG))

        assertEquals(
            GarbageCollector.G1,
            NucleusOptimization.resolveGarbageCollector(GarbageCollector.G1, opt),
        )
        assertEquals(
            GarbageCollector.SERIAL,
            NucleusOptimization.resolveGarbageCollector(null, opt),
        )
        assertNull(
            NucleusOptimization.resolveGarbageCollector(null, NucleusOptimization.resolve(master = false)),
        )
    }
}
