package com.batchdaddy.compute

/**
 * The 0.3.x compute path, kept for jobs submitted before the 0.5.0 worker.
 *
 * Deterministic byte-wise XOR of input with the payload, repeated cyclically.
 * Old jobs compare the raw output bytes, so the worker uploads raw bytes (not a
 * hash) for this type only.
 */
object LegacyXor {
    fun compute(input: ByteArray, payload: ByteArray): ByteArray {
        if (input.isEmpty()) return payload.copyOf()
        if (payload.isEmpty()) return input.copyOf()
        val out = ByteArray(input.size)
        for (i in input.indices) {
            out[i] = (input[i].toInt() xor payload[i % payload.size].toInt()).toByte()
        }
        return out
    }
}
