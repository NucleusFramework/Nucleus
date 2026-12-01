package dev.nucleusframework.window.tao.scene

import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class GpuResourceCacheTest {
    @Test
    fun `scene hosts honor the Skiko cache property and retain the default for invalid values`() {
        val cases =
            mapOf(
                null to 268_435_456L,
                "67108864" to 67_108_864L,
                "64k" to 65_536L,
                "64m" to 67_108_864L,
                "64M" to 67_108_864L,
                "1g" to 1_073_741_824L,
                "0" to 0L,
                "" to 268_435_456L,
                "invalid" to 268_435_456L,
                "64mb" to 268_435_456L,
                "9223372036854775808" to 268_435_456L,
                "-1" to 268_435_456L,
                "-64m" to 268_435_456L,
            )
        // Skiko caches this property, so each case needs a fresh JVM.
        for ((property, expected) in cases) {
            val command =
                buildList {
                    add(File(File(System.getProperty("java.home"), "bin"), "java").absolutePath)
                    property?.let { add("-Dskiko.gpu.resourceCacheLimit=$it") }
                    add("dev.nucleusframework.window.tao.scene.GpuResourceCacheProbe")
                    add(expected.toString())
                }
            val builder = ProcessBuilder(command).redirectErrorStream(true)
            builder.environment()["CLASSPATH"] = System.getProperty("java.class.path")
            val process = builder.start()
            try {
                assertTrue(process.waitFor(10, TimeUnit.SECONDS), "Cache property probe timed out: $property")
                val output = process.inputStream.bufferedReader().use { it.readText() }
                assertEquals(0, process.exitValue(), "Cache property $property: $output")
            } finally {
                if (process.isAlive) process.destroyForcibly()
            }
        }
    }
}

internal object GpuResourceCacheProbe {
    @JvmStatic
    fun main(args: Array<String>) {
        check(GPU_RESOURCE_CACHE_LIMIT_BYTES == args.single().toLong()) {
            "Expected ${args.single()} bytes, got $GPU_RESOURCE_CACHE_LIMIT_BYTES"
        }
    }
}
