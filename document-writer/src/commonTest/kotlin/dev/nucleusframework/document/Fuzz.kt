package dev.nucleusframework.document

import kotlin.random.Random

/** `-PdocumentSeed` and `-PpdfIterations`, where the platform can be told (JVM). */
internal expect fun fuzzSetting(name: String): String?

/** Seeded runs: the seed is printed, and in every failure, to replay it with `-PdocumentSeed=<seed>`. */
internal object Fuzz {
    private val seed: Long = fuzzSetting("seed")?.toLongOrNull() ?: Random.nextLong()
    private val scale: Int = fuzzSetting("iterations")?.toIntOrNull() ?: 1

    /** Runs [body] on [count] inputs of its own; the failure names the one to replay. */
    fun run(
        name: String,
        count: Int,
        body: (Random) -> Unit,
    ) {
        println("[fuzz] $name seed=$seed count=${count * scale}")
        for (i in 0 until count * scale) {
            try {
                body(Random(seed xor name.hashCode().toLong() xor (i * 0x9E3779B97F4A7C15uL.toLong())))
            } catch (
                @Suppress("TooGenericExceptionCaught") e: Throwable,
            ) {
                throw AssertionError("$name input $i of seed $seed: $e", e)
            }
        }
    }

    /** [input] changed as damaged or hostile files are. */
    fun mutate(
        random: Random,
        input: ByteArray,
    ): ByteArray {
        var bytes = input.copyOf()
        repeat(1 + random.nextInt(5)) {
            if (bytes.isEmpty()) return bytes
            val at = random.nextInt(bytes.size)
            when (random.nextInt(8)) {
                0 -> bytes[at] = (bytes[at].toInt() xor (1 shl random.nextInt(8))).toByte()
                1 -> bytes[at] = random.nextInt().toByte()
                2 -> for (i in at until minOf(bytes.size, at + 2)) bytes[i] = -1
                3 -> for (i in at until minOf(bytes.size, at + 4)) bytes[i] = EXTREMES[random.nextInt(EXTREMES.size)]
                4 -> bytes = bytes.copyOf(at)
                5 ->
                    bytes =
                        bytes.copyOfRange(0, at) +
                        bytes.copyOfRange(minOf(bytes.size, at + random.nextInt(64)), bytes.size)
                6 ->
                    bytes =
                        bytes.copyOfRange(0, at) + bytes.copyOfRange(at, minOf(bytes.size, at + random.nextInt(64))) +
                        bytes.copyOfRange(at, bytes.size)
                // Headers and tables rule the rest: they get their share
                else -> bytes[random.nextInt(minOf(bytes.size, 256))] = random.nextInt().toByte()
            }
        }
        return bytes
    }

    private val EXTREMES = byteArrayOf(0, 1, -1, 127, -128)
}
