package io.github.jesperandersson89.vesta

/** A validated Argon2id cost. */
internal data class BackupCost(val memoryKiB: Int, val iterations: Int) {
    companion object {
        // Blobs are untrusted input: refuse parameters that would make opening one a denial of service.
        private const val MIN_MEMORY_KIB: Long = 8
        private const val MAX_MEMORY_KIB: Long = 524_288
        private const val MAX_ITERATIONS: Long = 10

        fun resolve(options: IdentityBackupOptions): BackupCost = validate(options.memoryKiB.toLong(), options.iterations.toLong())

        /** [memoryKiB] and [iterations] are null when the blob did not carry an integer. */
        fun validate(memoryKiB: Long?, iterations: Long?): BackupCost {
            if (memoryKiB == null || iterations == null ||
                memoryKiB < MIN_MEMORY_KIB || memoryKiB > MAX_MEMORY_KIB ||
                iterations < 1 || iterations > MAX_ITERATIONS
            ) {
                throw IdentityBackupException("Unsupported Argon2id cost (memory $memoryKiB KiB, $iterations passes).")
            }
            return BackupCost(memoryKiB.toInt(), iterations.toInt())
        }
    }
}
