package dev.nucleusframework.document

import dev.nucleusframework.document.internal.Zlib
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ProgramFuzzTest {
    @Test
    fun anyProgramMakesASoundFile() {
        var refused = 0
        var calls = 0
        Fuzz.run("programs", 400) { random ->
            val made = ProgramFuzzer(random).run()
            FileCheck(made.pdf).run()
            refused += made.refused
            calls += made.calls
        }
        // Mostly valid, or little of the writer would be reached
        println("[fuzz] programs: $refused calls refused of $calls")
        assertTrue(refused in 1..calls / 2, "$refused refused of $calls")
    }

    @Test
    fun theSameCallsMakeTheSameFile() =
        Fuzz.run("determinism", 40) { random ->
            val seed = random.nextLong()
            assertContentEquals(ProgramFuzzer(Random(seed)).run().pdf, ProgramFuzzer(Random(seed)).run().pdf)
        }

    @Test
    fun aFailingOutputFailsEveryCallAfterIt() =
        Fuzz.run("failing output", 200) { random ->
            var left = random.nextInt(3000)
            var failed = false
            val writer =
                PdfWriter({ _, _, length ->
                    check(!failed) { "written to after a failure" }
                    left -= length
                    if (left < 0) {
                        failed = true
                        throw UnsupportedOperationException("disk full")
                    }
                })

            fun attempt(call: () -> Unit) {
                val before = failed
                val e = runCatching(call).exceptionOrNull()
                if (before) {
                    assertTrue(e is IllegalStateException && "output failed" in e.message.orEmpty(), "$e")
                } else {
                    assertEquals(failed, e is UnsupportedOperationException, "$e")
                }
            }
            repeat(5) {
                attempt { writer.image(8, 8, random.nextBytes(256)) }
                attempt { writer.page(PageSize.A4) { fill(PagePath.rectangle(PageRectangle(0f, 0f, 9f, 9f))) } }
            }
            attempt { writer.finish() }
        }
}

/** Reads the file as the format describes it: every object where the index says, nothing missing. */
internal class FileCheck(
    private val pdf: ByteArray,
) {
    private val text = CharArray(pdf.size) { (pdf[it].toInt() and 0xFF).toChar() }.concatToString()

    fun run() {
        assertTrue(text.startsWith("%PDF-1.7\n") && text.endsWith("%%EOF\n"))
        val start = text.substringAfterLast("startxref\n").substringBefore("\n").toInt()
        val (dictionary, table) = stream(start)
        val count = Regex("/Size (\\d+)").find(dictionary)!!.groupValues[1].toInt()
        assertEquals(count * ROW, table.size)

        fun field(
            row: Int,
            at: Int,
            length: Int,
        ): Long = (0 until length).fold(0L) { v, i -> (v shl 8) or (table[row * ROW + at + i].toLong() and 0xFF) }
        val objects = HashMap<Int, String>()
        val packs = HashMap<Int, Pair<List<Int>, List<String>>>()

        fun pack(id: Int) =
            packs.getOrPut(id) {
                assertEquals(1, field(id, 0, 1), "object stream $id")
                val (head, data) = stream(field(id, 1, 6).toInt())
                val content = CharArray(data.size) { (data[it].toInt() and 0xFF).toChar() }.concatToString()
                val first = Regex("/First (\\d+)").find(head)!!.groupValues[1].toInt()
                val index =
                    content
                        .substring(0, first)
                        .trim()
                        .split(' ')
                        .map { it.toInt() }
                        .chunked(2)
                val ends = index.drop(1).map { it[1] } + (content.length - first)
                index.map { it[0] } to
                    index.mapIndexed { i, (_, at) -> content.substring(first + at, first + ends[i]).trimEnd('\n') }
            }
        for (n in 1 until count) {
            when (field(n, 0, 1).toInt()) {
                1 -> objects[n] = stream(field(n, 1, 6).toInt(), n).first
                2 -> {
                    val (ids, bodies) = pack(field(n, 1, 6).toInt())
                    val i = field(n, 7, 2).toInt()
                    assertEquals(n, ids[i], "object $n is not where the index says")
                    objects[n] = bodies[i]
                }
            }
        }
        for ((n, body) in objects) {
            val bare = body.replace(STRINGS, "")
            for (ref in REFERENCES.findAll(bare)) {
                assertTrue(ref.groupValues[1].toInt() in objects, "object $n refers to nothing: ${ref.value} in $body")
            }
            assertEquals(bare.count { it == '[' }, bare.count { it == ']' }, body)
            assertEquals(bare.split("<<").size, bare.split(">>").size, body)
            assertTrue(
                "NaN" !in bare && "Infinity" !in bare && !EXPONENT.containsMatchIn(bare.replace(NAMES, "")),
                body,
            )
        }
    }

    /** Every stream, decoded, whose dictionary has [key]. */
    fun streams(key: String): List<String> =
        Regex("\\d+ 0 obj\n<<")
            .findAll(text)
            .map {
                stream(it.range.first)
            }.filter { key in it.first }
            .map { it.second.decodeToString() }
            .toList()

    /** The dictionary and the decoded data (empty for an image as it came) of the stream at [at]. */
    private fun stream(
        at: Int,
        id: Int? = null,
    ): Pair<String, ByteArray> {
        val head = text.substring(at, text.indexOf("stream\n", at))
        if (id != null) assertTrue(head.startsWith("$id 0 obj\n"), "object $id is not where the index says")
        val length = Regex("/Length (\\d+)>>\n$").find(head)!!.groupValues[1].toInt()
        val from = at + head.length + "stream\n".length
        assertEquals("\nendstream\nendobj\n", text.substring(from + length, from + length + 18))
        val data = pdf.copyOfRange(from, from + length)
        return head.substringAfter("obj\n") to
            if ("/FlateDecode" in head) Zlib.decompress(data, Int.MAX_VALUE) else ByteArray(0)
    }

    private companion object {
        const val ROW = 9
        val STRINGS = Regex("\\((?:[^()\\\\]|\\\\.)*\\)|<[0-9A-F]*>")
        val REFERENCES = Regex("(\\d+) 0 R")
        val NAMES = Regex("/[^\\s/<>\\[\\]()]*")
        val EXPONENT = Regex("\\d[eE]")
    }
}
