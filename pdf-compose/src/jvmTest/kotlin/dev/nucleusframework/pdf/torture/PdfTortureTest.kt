package dev.nucleusframework.pdf.torture

import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.fail

/**
 * Runs each [PdfTortureMain] scenario in its own JVM on the test classpath (natives included).
 * The child's output goes to `pdf-compose/build/torture/<scenario>.log`; a crash, a hang past
 * the deadline or a failed CHECK fails the test with the seed to replay it (`-PpdfSeed`).
 */
class PdfTortureTest {
    private val seed = System.getProperty("nucleus.pdf.torture.seed")?.ifEmpty { null }?.toLong() ?: Random.nextLong()
    private val scale = System.getProperty("nucleus.pdf.torture.iterations")?.ifEmpty { null }?.toInt() ?: 1
    private val outDir = File(System.getProperty("nucleus.pdf.torture.dir") ?: "build/torture")

    @Test
    fun fuzz() = run("fuzz", deadlineMinutes = 10L * scale)

    @Test
    fun leak() = run("leak", deadlineMinutes = 10L * scale)

    /** `-PpdfReplay=<file>`: times every operation on one input (a slow or crashing fuzz case). */
    @Test
    fun replay() {
        val file = System.getProperty("nucleus.pdf.torture.replay")?.ifEmpty { null } ?: return
        run("replay", deadlineMinutes = 10, extra = listOf(File(file).absolutePath), echoAll = true)
    }

    private fun run(
        scenario: String,
        deadlineMinutes: Long,
        extra: List<String> = emptyList(),
        echoAll: Boolean = false,
    ) {
        val dir = File(outDir, scenario).apply { mkdirs() }
        val log = File(outDir, "$scenario.log")
        val java =
            ProcessHandle
                .current()
                .info()
                .command()
                .orElse("java")
        val command =
            listOf(
                java,
                "-Xmx1g",
                "-cp",
                System.getProperty("java.class.path"),
                "dev.nucleusframework.pdf.torture.PdfTortureMainKt",
                scenario,
                seed.toString(),
                scale.toString(),
                dir.absolutePath,
            ) + extra
        println("[torture] pdf-compose $scenario seed=$seed scale=$scale log=${log.absolutePath}")
        val process = ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log).start()
        val finished = process.waitFor(deadlineMinutes, TimeUnit.MINUTES)
        if (!finished) process.destroyForcibly().waitFor()
        val output = log.readText()
        output.lines().filter { echoAll || it.startsWith("CHECK") || it.startsWith("[torture]") }.forEach(::println)
        val recipe = File(dir, "fuzz-current.txt").takeIf { it.exists() }?.readText()?.trim()
        when {
            !finished ->
                fail(
                    "$scenario hung (seed $seed): last input $recipe, kept as ${dir.absolutePath}/fuzz-current.pdf",
                )
            process.exitValue() != 0 && "CHECK fail" !in output ->
                fail(
                    "$scenario died with exit ${process.exitValue()} (seed $seed): last input $recipe\n" +
                        output.takeLast(4000),
                )
            process.exitValue() != 0 ->
                fail(
                    "$scenario failed (seed $seed):\n" +
                        output.lines().filter { it.startsWith("CHECK fail") }.joinToString("\n"),
                )
        }
    }
}
