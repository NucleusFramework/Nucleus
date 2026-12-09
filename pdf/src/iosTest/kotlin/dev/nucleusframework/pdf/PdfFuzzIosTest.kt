package dev.nucleusframework.pdf

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.fail
import kotlin.time.Duration.Companion.minutes

/**
 * [PdfFuzzer] in process on iOS: the simulator gives no child process, so a native crash ends
 * the run (the seed is printed first). The JVM runs the same fuzzer in a child JVM, ten times
 * longer, through `PdfTortureTest`.
 */
class PdfFuzzIosTest {
    @Test
    fun fuzz() =
        runTest(timeout = 20.minutes) {
            withContext(Dispatchers.Default) {
                val fuzzer = PdfFuzzer(Torture.random("fuzz-ios"))
                val failures = ArrayList<String>()
                repeat(Torture.iterations(300)) { iteration ->
                    val (how, bytes) = fuzzer.next()
                    try {
                        fuzzer.exercise(bytes)
                    } catch (e: AssertionError) {
                        failures += "iteration $iteration ($how): ${e.message}"
                    }
                }
                if (failures.isNotEmpty()) fail(failures.joinToString("\n"))
            }
        }
}
