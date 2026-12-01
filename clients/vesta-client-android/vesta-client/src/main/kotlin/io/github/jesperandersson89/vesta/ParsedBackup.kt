package io.github.jesperandersson89.vesta

/** The decoded, validated fields of a backup blob. */
internal class ParsedBackup(
    val clientId: String,
    val cost: BackupCost,
    val salt: ByteArray,
    val nonce: ByteArray,
    val ciphertext: ByteArray,
)
