package com.batchdaddy.compute

import java.security.MessageDigest

/**
 * Deterministic int32 matrix multiplication used by the `MATMUL_I32` job type.
 *
 * Contract (keep this in sync with docs/PROTOCOL.md and the verifier):
 *
 *   payload JSON: { "m": Int, "n": Int, "k": Int, "seed": Int }
 *   A            : m x k row-major int32, generated first
 *   B            : k x n row-major int32, generated second
 *   C            : m x n row-major int32, C = A * B with int32 wraparound
 *   output bytes : C serialised as little-endian int32
 *   digest       : SHA-256 of the output bytes
 *
 * A and B come from one xorshift32 stream seeded with `seed`. The stream is
 * 32-bit unsigned; each output is reinterpreted as a signed Int32 for
 * arithmetic. A seed of 0 is replaced by [DEFAULT_SEED] (0x12345678) because
 * xorshift32 has a fixed point at 0. The exact algorithm is frozen so the
 * Python tracker verifier produces the same hash:
 *
 *   x = seed & 0xffffffff; if x == 0 then x = 0x12345678
 *   next(): x ^= (x << 13); x ^= (x >> 17); x ^= (x << 5); return x
 *
 * The kernel is pure Kotlin/JVM code (no Android APIs) so the JVM unit tests in
 * `app/src/test` exercise exactly the bytes the phone hashes. The worker uploads
 * only the SHA-256 (plus dimensions), never the full C matrix.
 *
 * Published test vector: m=n=k=8, seed=1234,
 * SHA-256 = 85fcdc39515470ab8c0a78718344741e7b2f0a4ce99a365931fa1c5f51fe3bb3
 * (see MatMulI32Test).
 */
data class MatMulSpec(val m: Int, val n: Int, val k: Int, val seed: Int) {
    fun validate() {
        require(m in 1..MAX_DIM) { "m must be 1..$MAX_DIM (got $m)" }
        require(n in 1..MAX_DIM) { "n must be 1..$MAX_DIM (got $n)" }
        require(k in 1..MAX_DIM) { "k must be 1..$MAX_DIM (got $k)" }
        val ops = m.toLong() * n.toLong() * k.toLong()
        require(ops <= MAX_OPS) {
            "m*n*k = $ops exceeds the worker limit of $MAX_OPS (use smaller dimensions)"
        }
    }

    companion object {
        /** Largest single dimension accepted from a task payload. */
        const val MAX_DIM = 2048

        /** Largest m*n*k accepted from a task payload (~1 s on a mid-range phone). */
        const val MAX_OPS = 300_000_000L
    }
}

data class MatMulResult(
    val spec: MatMulSpec,
    /** C values, row-major. */
    val values: IntArray,
    /** C serialised as unsigned 32-bit little-endian; SHA-256 is taken over this. */
    val bytes: ByteArray,
    /** Lowercase hex SHA-256 of [bytes]. */
    val sha256: String,
)

/** xorshift32 PRNG with the standard 13/17/5 shifts. */
class XorShift32(seed: Int) {
    private var state: Int = if (seed == 0) DEFAULT_SEED else seed

    fun nextInt(): Int {
        var x = state
        x = x xor (x shl 13)
        x = x xor (x ushr 17)
        x = x xor (x shl 5)
        state = x
        return x
    }

    companion object {
        /** Non-zero replacement for a zero seed: 0x12345678 (frozen protocol value). */
        val DEFAULT_SEED: Int = 0x12345678
    }
}

object MatMulI32 {

    /**
     * Generate the canonical operands. A is consumed first, then B, from a
     * single stream, matching the reference verifier.
     */
    fun generateOperands(spec: MatMulSpec): Pair<IntArray, IntArray> {
        spec.validate()
        val rng = XorShift32(spec.seed)
        val a = IntArray(spec.m * spec.k)
        for (i in a.indices) a[i] = rng.nextInt()
        val b = IntArray(spec.k * spec.n)
        for (i in b.indices) b[i] = rng.nextInt()
        return a to b
    }

    /**
     * Compute C = A*B for row-major int32 matrices. Arithmetic intentionally
     * relies on JVM int wraparound. [checkCancelled] is invoked every 16 output
     * rows so a timed-out task can stop instead of burning a core.
     */
    fun multiply(
        a: IntArray,
        b: IntArray,
        m: Int,
        n: Int,
        k: Int,
        checkCancelled: (() -> Unit)? = null,
    ): IntArray {
        require(a.size == m * k) { "A has ${a.size} values, expected ${m * k}" }
        require(b.size == k * n) { "B has ${b.size} values, expected ${k * n}" }
        val c = IntArray(m * n)
        for (i in 0 until m) {
            if (checkCancelled != null && (i and 15) == 0) checkCancelled()
            val aRow = i * k
            val cRow = i * n
            for (t in 0 until k) {
                val av = a[aRow + t]
                if (av == 0) continue
                val bRow = t * n
                for (j in 0 until n) {
                    // Int overflow is the specified wraparound behaviour.
                    c[cRow + j] += av * b[bRow + j]
                }
            }
        }
        return c
    }

    fun serializeLE(values: IntArray): ByteArray {
        val out = ByteArray(values.size * 4)
        for (i in values.indices) {
            val v = values[i]
            val o = i * 4
            out[o] = v.toByte()
            out[o + 1] = (v ushr 8).toByte()
            out[o + 2] = (v ushr 16).toByte()
            out[o + 3] = (v ushr 24).toByte()
        }
        return out
    }

    fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val hex = StringBuilder(digest.size * 2)
        for (b in digest) {
            val v = b.toInt() and 0xff
            hex.append(HEX[v ushr 4]).append(HEX[v and 0x0f])
        }
        return hex.toString()
    }

    /**
     * Run a complete task: generate operands, multiply, serialise little-endian,
     * hash. The caller owns timing.
     */
    fun compute(spec: MatMulSpec, checkCancelled: (() -> Unit)? = null): MatMulResult {
        spec.validate()
        val (a, b) = generateOperands(spec)
        val c = multiply(a, b, spec.m, spec.n, spec.k, checkCancelled)
        val bytes = serializeLE(c)
        return MatMulResult(
            spec = spec,
            values = c,
            bytes = bytes,
            sha256 = sha256Hex(bytes),
        )
    }

    private val HEX = "0123456789abcdef".toCharArray()
}
