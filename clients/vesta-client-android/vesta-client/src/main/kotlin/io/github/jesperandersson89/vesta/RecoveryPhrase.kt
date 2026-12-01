package io.github.jesperandersson89.vesta

import java.math.BigInteger
import java.security.MessageDigest

/** 24-word BIP-39 phrase over a raw 32-byte seed (entropy-to-mnemonic, no PBKDF2), interchangeable across the SDKs. */
public object RecoveryPhrase {
    private const val SEED_LENGTH: Int = 32
    private const val PHRASE_WORDS: Int = 24

    private val wordIndex: Map<String, Int> = BIP39_ENGLISH.withIndex().associate { it.value to it.index }

    private fun checksum(seed: ByteArray): Byte = MessageDigest.getInstance("SHA-256").digest(seed)[0]

    /** The 24-word phrase for a 32-byte [seed]. */
    public fun fromSeed(seed: ByteArray): String {
        require(seed.size == SEED_LENGTH) { "A recovery phrase encodes exactly $SEED_LENGTH bytes." }
        // 256 seed bits plus the 8-bit checksum make 264 bits = 24 x 11.
        val bits = BigInteger(1, seed + checksum(seed))
        val mask: BigInteger = BigInteger.valueOf(0x7ff)
        return (0 until PHRASE_WORDS).joinToString(" ") { i: Int ->
            BIP39_ENGLISH[bits.shiftRight(11 * (PHRASE_WORDS - 1 - i)).and(mask).toInt()]
        }
    }

    /** The seed for [phrase]; case and extra whitespace are ignored. Throws [RecoveryPhraseException]. */
    public fun toSeed(phrase: String): ByteArray {
        val words: List<String> = phrase.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (words.size != PHRASE_WORDS) {
            throw RecoveryPhraseException("A recovery phrase has $PHRASE_WORDS words, got ${words.size}.")
        }
        var bits: BigInteger = BigInteger.ZERO
        for (raw: String in words) {
            val index: Int = wordIndex[raw.lowercase()] ?: throw RecoveryPhraseException("'$raw' is not a recovery-phrase word.")
            bits = bits.shiftLeft(11).or(BigInteger.valueOf(index.toLong()))
        }
        val data = ByteArray(SEED_LENGTH + 1) { i: Int -> bits.shiftRight(8 * (SEED_LENGTH - i)).toInt().toByte() }
        val seed: ByteArray = data.copyOfRange(0, SEED_LENGTH)
        if (checksum(seed) != data[SEED_LENGTH]) {
            throw RecoveryPhraseException("The recovery phrase checksum does not match; check for a mistyped or misordered word.")
        }
        return seed
    }
}
