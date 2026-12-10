package dev.nucleusframework.mediaplayer.engine

import kotlin.math.sqrt

/**
 * The download speed of a session, the same on every platform: Media3's `DefaultBandwidthMeter`
 * (Apache-2.0, THIRD_PARTY_NOTICES §12). Each transfer is a sample of its speed weighted by the
 * square root of its size; the estimate is the weighted median of the recent samples (2000 of
 * weight). Where Media3 starts from a per-country guess until 2 s or 512 KiB of transfers, the
 * first sample is the first estimate here, refined by the next ones. Times are in microseconds:
 * a loopback or LAN read is far below a millisecond. Thread-safe.
 */
@OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)
internal class BandwidthMeter {
    private val samples = ArrayList<Sample>()
    private var totalWeight = 0.0

    /** Bytes received over the network, all transfers. */
    var bytesReceived: Long = 0
        private set

    /** The current estimate, in bits per second; 0 before the first transfer. */
    var bitsPerSecond: Long = 0
        private set

    /** Bytes arrived, counted at once (the estimate waits for [onTransfer]). */
    fun onBytes(bytes: Long) =
        synchronizedOn {
            bytesReceived += bytes
        }

    /** A transfer of [bytes] (already counted by [onBytes] when [counted]) took [elapsedUs]. */
    fun onTransfer(
        bytes: Long,
        elapsedUs: Long,
        counted: Boolean = false,
    ) = synchronizedOn {
        if (!counted) bytesReceived += bytes
        if (bytes <= 0) return@synchronizedOn
        add(sqrt(bytes.toDouble()), bytes * BITS_PER_BYTE * US_PER_S / elapsedUs.coerceAtLeast(1).toDouble())
        bitsPerSecond = median().toLong()
    }

    private fun add(
        weight: Double,
        value: Double,
    ) {
        samples += Sample(weight, value)
        totalWeight += weight
        while (totalWeight > MAX_WEIGHT && samples.size > 1) {
            val excess = totalWeight - MAX_WEIGHT
            val oldest = samples[0]
            if (oldest.weight <= excess) {
                samples.removeAt(0)
                totalWeight -= oldest.weight
            } else {
                oldest.weight -= excess
                totalWeight -= excess
            }
        }
    }

    private fun median(): Double {
        if (samples.isEmpty()) return 0.0
        val sorted = samples.sortedBy { it.value }
        val half = totalWeight * PERCENTILE
        var acc = 0.0
        for (s in sorted) {
            acc += s.weight
            if (acc >= half) return s.value
        }
        return sorted.last().value
    }

    private class Sample(
        var weight: Double,
        val value: Double,
    )

    // Kotlin common has no `synchronized`: a meter is only ever written by one session's
    // threads, a few times a second, so a spin on a flag is enough.
    private val lock = kotlin.concurrent.atomics.AtomicBoolean(false)

    private inline fun synchronizedOn(block: () -> Unit) {
        while (!lock.compareAndSet(expectedValue = false, newValue = true)) Unit
        try {
            block()
        } finally {
            lock.store(false)
        }
    }

    private companion object {
        const val MAX_WEIGHT = 2000.0
        const val PERCENTILE = 0.5
        const val BITS_PER_BYTE = 8.0
        const val US_PER_S = 1_000_000.0
    }
}
