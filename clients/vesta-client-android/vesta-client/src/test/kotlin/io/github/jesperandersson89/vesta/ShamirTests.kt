package io.github.jesperandersson89.vesta

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test

/** Shared #35 Shamir vectors; identical to ShamirTests.cs, shamir.test.mjs and test_shamir.py. */
class ShamirTests {
    private val secret: ByteArray = "vesta-shamir-v1!".toByteArray(Charsets.UTF_8)
    private val coefficients: ByteArray = ByteArray(32) { (0x80 + it).toByte() }
    private val sharesHex: List<String> = listOf(
        "0177647275602c7269606c68732c773020",
        "025f404249783872652828382f5403504c",
        "035e414348793973642929392e5502514d",
        "0488b3ddf23f5b7d4ec4e09caf285b645c",
        "0589b2dcf33e5a7c4fc5e19dae295a655d",
    )

    private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

    private fun fromHex(h: String): ByteArray = ByteArray(h.length / 2) { h.substring(2 * it, 2 * it + 2).toInt(16).toByte() }

    private fun <T> subsets(items: List<T>, size: Int): List<List<T>> =
        if (size == 0) listOf(emptyList()) else items.indices.flatMap { i -> subsets(items.drop(i + 1), size - 1).map { listOf(items[i]) + it } }

    @Test
    fun mul_MatchesFips197Examples() {
        assertEquals(0xC1, Shamir.mul(0x57, 0x83))
        assertEquals(0xFE, Shamir.mul(0x57, 0x13))
        for (a: Int in 1..255) assertEquals(1, Shamir.mul(a, Shamir.inverse(a)))
    }

    @Test
    fun split_FixedCoefficients_MatchesVector() {
        assertEquals(sharesHex, Shamir.split(secret, 5, 3, coefficients).map { hex(it.toBytes()) })
    }

    @Test
    fun combine_AnyThresholdSharesRebuild_AndFewerDoNot() {
        val shares: List<ShamirShare> = sharesHex.map { ShamirShare.fromBytes(fromHex(it)) }
        for (subset: List<ShamirShare> in subsets(shares, 3)) assertArrayEquals(secret, Shamir.combine(subset))
        assertArrayEquals(secret, Shamir.combine(shares))
        for (subset: List<ShamirShare> in subsets(shares, 2)) assertFalse(secret.contentEquals(Shamir.combine(subset)))
    }

    @Test
    fun split_Random_RoundTripsForEveryThreshold() {
        val data = ByteArray(33) { it.toByte() }
        for (n: Int in 1..6) {
            for (k: Int in 1..n) assertArrayEquals(data, Shamir.combine(Shamir.split(data, n, k).drop(n - k)))
        }
    }

    @Test
    fun split_InvalidArguments_Throw() {
        for ((n: Int, k: Int) in listOf(3 to 0, 2 to 3, 256 to 2)) {
            assertThrows(IllegalArgumentException::class.java) { Shamir.split(secret, n, k) }
        }
        assertThrows(IllegalArgumentException::class.java) { Shamir.split(ByteArray(0), 3, 2) }
        assertThrows(IllegalArgumentException::class.java) { Shamir.split(secret, 3, 2, byteArrayOf(1)) }
        val share: ShamirShare = ShamirShare.fromBytes(fromHex(sharesHex[0]))
        assertThrows(IllegalArgumentException::class.java) { Shamir.combine(listOf(share, share)) }
        assertThrows(IllegalArgumentException::class.java) { Shamir.combine(listOf(share, ShamirShare(2, byteArrayOf(0)))) }
        assertThrows(IllegalArgumentException::class.java) { ShamirShare.fromBytes(byteArrayOf(0, 1)) }
    }
}
