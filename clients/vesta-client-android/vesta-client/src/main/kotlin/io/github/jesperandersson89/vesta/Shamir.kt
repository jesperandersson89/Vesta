package io.github.jesperandersson89.vesta

import java.security.SecureRandom

/** One Shamir share: its x coordinate [index] (1..255) and one byte of f(index) per secret byte. */
public class ShamirShare(public val index: Int, value: ByteArray) {
    private val bytes: ByteArray = value.copyOf()

    /** A copy of the share value. */
    public val value: ByteArray get() = bytes.copyOf()

    /** `index || value`. */
    public fun toBytes(): ByteArray = byteArrayOf(index.toByte()) + bytes

    override fun equals(other: Any?): Boolean = other is ShamirShare && index == other.index && bytes.contentEquals(other.bytes)

    override fun hashCode(): Int = 31 * index + bytes.contentHashCode()

    /** Never prints share material. */
    override fun toString(): String = "ShamirShare(index=$index)"

    public companion object {
        /** Parses [toBytes] output; throws [IllegalArgumentException] if it is malformed. */
        public fun fromBytes(data: ByteArray): ShamirShare {
            require(data.size >= 2) { "A Shamir share has an index byte and at least one value byte." }
            require(data[0] != 0.toByte()) { "A Shamir share index must be 1..255." }
            return ShamirShare(data[0].toInt() and 0xFF, data.copyOfRange(1, data.size))
        }
    }
}

/**
 * Shamir secret sharing over GF(256) (PLANNING #35, Feature K): split a secret into `n` shares so that any `k` of
 * them rebuild it and `k - 1` reveal nothing. Byte-compatible with the C# `Shamir`, `shamir.py` and `shamir.ts`;
 * the shared vectors are pinned in `ShamirTests`.
 *
 * - Field GF(2^8) with the AES polynomial x^8 + x^4 + x^3 + x + 1 (0x11B).
 * - Each secret byte s gets its own polynomial f(x) = s + c1*x + ... + c(k-1)*x^(k-1); share x (1..n) holds f(x).
 * - A share's byte form is `index || value`.
 *
 * [combine] cannot tell whether it got enough shares: fewer than `k` give a wrong secret, not an error.
 * Authenticate what the secret protects (e.g. AES-GCM under it) to detect that.
 */
public object Shamir {
    public const val MAX_SHARES: Int = 255

    private val secureRandom: SecureRandom = SecureRandom()

    /** Splits [secret] into [shares] shares (indices 1..shares), any [threshold] of which rebuild it. */
    public fun split(secret: ByteArray, shares: Int, threshold: Int): List<ShamirShare> {
        validateCounts(secret, shares, threshold)
        val coefficients = ByteArray(secret.size * (threshold - 1)).also { secureRandom.nextBytes(it) }
        try {
            return split(secret, shares, threshold, coefficients)
        } finally {
            coefficients.fill(0)
        }
    }

    /**
     * Deterministic variant for vectors: [coefficients] is `secret.size * (threshold - 1)` bytes, and secret byte i
     * uses `coefficients[i*(k-1) until (i+1)*(k-1)]` as c1..c(k-1).
     */
    internal fun split(secret: ByteArray, shares: Int, threshold: Int, coefficients: ByteArray): List<ShamirShare> {
        validateCounts(secret, shares, threshold)
        val degree: Int = threshold - 1
        require(coefficients.size == secret.size * degree) { "Coefficients must be ${secret.size * degree} bytes." }
        return (1..shares).map { x: Int ->
            val value = ByteArray(secret.size)
            for (i: Int in secret.indices) {
                // Horner's rule from the highest coefficient down to the secret byte.
                var y = 0
                for (j: Int in degree - 1 downTo 0) y = mul(y, x) xor (coefficients[i * degree + j].toInt() and 0xFF)
                value[i] = (mul(y, x) xor (secret[i].toInt() and 0xFF)).toByte()
            }
            ShamirShare(x, value)
        }
    }

    /** Rebuilds the secret (Lagrange interpolation at x = 0). Give at least the threshold number of shares. */
    public fun combine(shares: List<ShamirShare>): ByteArray {
        require(shares.isNotEmpty()) { "Need at least one share." }
        val values: List<ByteArray> = shares.map { it.value }
        val length: Int = values[0].size
        val indices = HashSet<Int>()
        for ((n: Int, share: ShamirShare) in shares.withIndex()) {
            require(share.index in 1..MAX_SHARES) { "A Shamir share index must be 1..255." }
            require(indices.add(share.index)) { "Duplicate share index ${share.index}." }
            require(values[n].size == length && length > 0) { "All shares must have the same non-zero length." }
        }
        val secret = ByteArray(length)
        for ((n: Int, share: ShamirShare) in shares.withIndex()) {
            // Lagrange basis at 0: prod(xj / (xj - xi)); subtraction is XOR in GF(2^8).
            var numerator = 1
            var denominator = 1
            for (other: ShamirShare in shares) {
                if (other.index == share.index) continue
                numerator = mul(numerator, other.index)
                denominator = mul(denominator, other.index xor share.index)
            }
            val basis: Int = mul(numerator, inverse(denominator))
            for (i: Int in 0 until length) {
                secret[i] = (secret[i].toInt() xor mul(values[n][i].toInt() and 0xFF, basis)).toByte()
            }
        }
        return secret
    }

    private fun validateCounts(secret: ByteArray, shares: Int, threshold: Int) {
        require(secret.isNotEmpty()) { "Secret must not be empty." }
        require(threshold in 1..shares && shares <= MAX_SHARES) {
            "Need 1 <= threshold <= shares <= $MAX_SHARES, got threshold=$threshold, shares=$shares."
        }
    }

    // Branch-free shift-and-add, so the time does not depend on the secret bytes.
    internal fun mul(a: Int, b: Int): Int {
        var x: Int = a
        var y: Int = b
        var result = 0
        repeat(8) {
            result = result xor (-(y and 1) and x)
            x = ((x shl 1) xor (-(x shr 7) and 0x11B)) and 0xFF
            y = y shr 1
        }
        return result and 0xFF
    }

    // a^254 = a^-1 in GF(2^8) (a != 0).
    internal fun inverse(a: Int): Int {
        var result = 1
        var power: Int = a
        var exponent = 254
        while (exponent != 0) {
            if (exponent and 1 != 0) result = mul(result, power)
            power = mul(power, power)
            exponent = exponent shr 1
        }
        return result
    }
}
