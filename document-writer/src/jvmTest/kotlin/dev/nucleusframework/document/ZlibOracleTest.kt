package dev.nucleusframework.document

import dev.nucleusframework.document.internal.Zlib
import java.io.ByteArrayOutputStream
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import java.util.zip.InflaterInputStream
import kotlin.test.Test
import kotlin.test.assertContentEquals

/** The JDK's zlib reads what the writer's makes, and the other way round. */
class ZlibOracleTest {
    @Test
    fun theJdkReadsOurStreams() =
        Fuzz.run("zlib to the JDK", 300) { random ->
            val data = ZlibSamples.next(random)
            assertContentEquals(data, InflaterInputStream(Zlib.compress(data).inputStream()).readBytes())
        }

    @Test
    fun weReadTheJdksStreams() =
        Fuzz.run("zlib from the JDK", 300) { random ->
            val data = ZlibSamples.next(random)
            val out = ByteArrayOutputStream()
            DeflaterOutputStream(out, Deflater(random.nextInt(10))).use { it.write(data) }
            assertContentEquals(data, Zlib.decompress(out.toByteArray(), data.size))
        }
}
