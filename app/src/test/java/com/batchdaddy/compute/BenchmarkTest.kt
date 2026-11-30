package com.batchdaddy.compute

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BenchmarkTest {

    @Test
    fun `float matrix multiply matches a reference`() {
        val a = floatArrayOf(1f, 2f, 3f, 4f)
        val b = floatArrayOf(5f, 6f, 7f, 8f)
        val expected = floatArrayOf(19f, 22f, 43f, 50f)

        for (threads in listOf(1, 2, 4)) {
            val actual = Benchmark.multiply(a, b, 2, 2, 2, threads)
            assertEquals(expected.size, actual.size)
            for (i in expected.indices) {
                assertEquals("threads=$threads index=$i", expected[i], actual[i], 1e-6f)
            }
        }
    }

    @Test
    fun `non square reference`() {
        // 2x3 * 3x2 = 2x2
        val a = floatArrayOf(1f, 2f, 3f, 4f, 5f, 6f)
        val b = floatArrayOf(7f, 8f, 9f, 10f, 11f, 12f)
        val actual = Benchmark.multiply(a, b, 2, 2, 3, 2)
        // [1*7+2*9+3*11, 1*8+2*10+3*12; 4*7+5*9+6*11, 4*8+5*10+6*12]
        val expected = floatArrayOf(58f, 64f, 139f, 154f)
        for (i in expected.indices) assertEquals(expected[i], actual[i], 1e-5f)
    }

    @Test
    fun `benchmark reports positive throughput`() {
        val result = Benchmark.run(size = 32, runs = 1, warmupRuns = 0, threads = 1)
        assertEquals(32, result.size)
        assertEquals(1, result.threads)
        assertEquals(1, result.runMs.size)
        assertTrue(result.bestMs > 0.0)
        assertTrue(result.gflops > 0.0)
        assertTrue(result.deviceScore >= 0)
    }
}
