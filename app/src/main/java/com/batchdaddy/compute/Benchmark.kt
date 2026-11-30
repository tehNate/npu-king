package com.batchdaddy.compute

import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.roundToInt

/**
 * Standalone f32 matrix-multiply benchmark.
 *
 * This is deliberately separate from the verified `MATMUL_I32` task: it measures
 * sustained floating-point throughput (256x256x256 by default) so two phones can
 * be ranked, while the task path is a deterministic kernel whose output the
 * tracker can re-compute byte for byte.
 *
 * Methodology:
 *  - A and B are random f32 matrices, row-major.
 *  - `warmup` untimed runs, then `runs` timed runs.
 *  - Rows are split across `threads` worker threads (default = min(4, cores)).
 *  - GFLOPS = 2 * size^3 / seconds, using the best timed run.
 *  - Device score = round(GFLOPS * 100), a readable integer; it is not a
 *    cross-platform benchmark and must be quoted with the size and thread count.
 */
data class BenchmarkResult(
    val size: Int,
    val threads: Int,
    val warmupRuns: Int,
    val runMs: List<Double>,
    val bestMs: Double,
    val medianMs: Double,
    val gflops: Double,
    val deviceScore: Int,
    val checksum: Double,
) {
    fun summary(): String = String.format(
        Locale.US,
        "%dx%dx%d f32 · %.1f ms best (median %.1f) · %.3f GFLOPS · score %d · %d threads",
        size, size, size, bestMs, medianMs, gflops, deviceScore, threads,
    )
}

object Benchmark {

    fun defaultThreads(): Int =
        Runtime.getRuntime().availableProcessors().coerceIn(1, 4)

    fun run(
        size: Int = 256,
        runs: Int = 3,
        warmupRuns: Int = 1,
        threads: Int = defaultThreads(),
        seed: Int = 0x5EED1234,
    ): BenchmarkResult {
        require(size in 8..2048) { "size must be 8..2048" }
        require(runs >= 1) { "at least one timed run is required" }
        require(warmupRuns >= 0) { "warmupRuns must be >= 0" }
        val effectiveThreads = threads.coerceIn(1, 16)

        val rng = XorShift32(seed)
        val a = FloatArray(size * size) { (rng.nextInt() ushr 8) / 16_777_216f }
        val b = FloatArray(size * size) { (rng.nextInt() ushr 8) / 16_777_216f }
        val c = FloatArray(size * size)

        val pool = Executors.newFixedThreadPool(effectiveThreads) { r ->
            Thread(r, "npu-king-bench").apply { isDaemon = true }
        }
        try {
            repeat(warmupRuns) { multiplyInto(a, b, c, size, effectiveThreads, pool) }

            val samples = ArrayList<Double>(runs)
            repeat(runs) {
                val started = System.nanoTime()
                multiplyInto(a, b, c, size, effectiveThreads, pool)
                samples += (System.nanoTime() - started) / 1_000_000.0
            }

            val sorted = samples.sorted()
            val best = sorted.first()
            val median = if (sorted.size % 2 == 1) {
                sorted[sorted.size / 2]
            } else {
                (sorted[sorted.size / 2 - 1] + sorted[sorted.size / 2]) / 2.0
            }
            // 2 flops (multiply + add) per inner-loop element.
            val flops = 2.0 * size.toDouble() * size.toDouble() * size.toDouble()
            val gflops = flops / (best / 1000.0) / 1e9
            var checksum = 0.0
            // Sample the result so JIT dead-code elimination cannot skip the work
            // and to make a corrupted run visible in the UI.
            var i = 0
            while (i < c.size) {
                checksum += c[i].toDouble()
                i += 1024
            }
            return BenchmarkResult(
                size = size,
                threads = effectiveThreads,
                warmupRuns = warmupRuns,
                runMs = samples,
                bestMs = best,
                medianMs = median,
                gflops = gflops,
                deviceScore = (gflops * 100.0).roundToInt().coerceAtLeast(0),
                checksum = checksum,
            )
        } finally {
            pool.shutdownNow()
        }
    }

    /**
     * Correct but unoptimised reference used by tests and as a sanity check.
     * Multi-threaded over output rows; each row is independent.
     */
    internal fun multiply(
        a: FloatArray,
        b: FloatArray,
        m: Int,
        n: Int,
        k: Int,
        threads: Int,
    ): FloatArray {
        val c = FloatArray(m * n)
        if (threads <= 1) {
            multiplyRows(a, b, c, n, k, 0, m)
            return c
        }
        val pool = Executors.newFixedThreadPool(threads)
        try {
            val chunk = (m + threads - 1) / threads
            val futures = ArrayList<java.util.concurrent.Future<*>>(threads)
            for (t in 0 until threads) {
                val start = t * chunk
                val end = minOf(m, start + chunk)
                if (start >= end) break
                futures += pool.submit { multiplyRows(a, b, c, n, k, start, end) }
            }
            futures.forEach { it.get() }
        } finally {
            pool.shutdownNow()
        }
        return c
    }

    private fun multiplyInto(
        a: FloatArray,
        b: FloatArray,
        c: FloatArray,
        size: Int,
        threads: Int,
        pool: java.util.concurrent.ExecutorService,
    ) {
        val chunk = (size + threads - 1) / threads
        val futures = ArrayList<java.util.concurrent.Future<*>>(threads)
        for (t in 0 until threads) {
            val start = t * chunk
            val end = minOf(size, start + chunk)
            if (start >= end) break
            futures += pool.submit { multiplyRows(a, b, c, size, size, start, end) }
        }
        futures.forEach { it.get() }
    }

    private fun multiplyRows(
        a: FloatArray,
        b: FloatArray,
        c: FloatArray,
        n: Int,
        k: Int,
        rowStart: Int,
        rowEnd: Int,
    ) {
        for (i in rowStart until rowEnd) {
            val aRow = i * k
            val cRow = i * n
            for (t in 0 until k) {
                val av = a[aRow + t]
                val bRow = t * n
                for (j in 0 until n) {
                    c[cRow + j] += av * b[bRow + j]
                }
            }
        }
    }
}
