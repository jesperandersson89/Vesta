package io.github.jesperandersson89.vesta

/**
 * Argon2id cost for identity backups: [memoryKiB] in KiB (default 64 MiB) and [iterations] passes (default 3);
 * parallelism is fixed at 1. Costs outside 8 KiB..512 MiB and 1..10 passes are refused.
 */
public data class IdentityBackupOptions(
    val memoryKiB: Int = 65536,
    val iterations: Int = 3,
)
