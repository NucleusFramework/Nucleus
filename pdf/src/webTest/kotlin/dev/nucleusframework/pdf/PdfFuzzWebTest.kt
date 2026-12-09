package dev.nucleusframework.pdf

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.fail
import kotlin.time.Duration.Companion.minutes

/**
 * [PdfFuzzer] in the browser (js and wasmJs, -PpdfWebE2e=true): the web worker's own PDFium,
 * checked against the contract the native path keeps. The seed is printed first.
 */
class PdfFuzzWebTest {
    @Test
    fun fuzz() =
        runTest(timeout = 20.minutes) {
            withContext(Dispatchers.Default) {
                val fuzzer = PdfFuzzer(Torture.random("fuzz-web"))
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
