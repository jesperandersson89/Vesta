package io.github.jesperandersson89.vesta

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Password-encrypted identity export (Argon2id, then AES-256-GCM with the client id as AAD). Blobs are byte-for-byte
 * interchangeable with the C#, TypeScript and Python SDKs. Argon2id is memory-hard, so the public functions are
 * `suspend` and derive on [Dispatchers.Default]; failures are [IdentityBackupException].
 */
public object IdentityBackup {
    public const val FORMAT: String = BackupCrypto.FORMAT
    public const val VERSION: Int = BackupCrypto.VERSION

    /** Encrypts [identity]'s seed under [password] into a versioned JSON blob with a random salt. */
    public suspend fun exportIdentity(
        identity: VestaIdentity,
        password: String,
        options: IdentityBackupOptions = IdentityBackupOptions(),
    ): String = withContext(Dispatchers.Default) { exportIdentityBlocking(identity, password, options) }

    /** Opens a blob made by [exportIdentity] (or any other SDK). Throws [IdentityBackupException] on failure. */
    public suspend fun importIdentity(blob: String, password: String): VestaIdentity =
        withContext(Dispatchers.Default) { importIdentityBlocking(blob, password) }

    internal fun exportIdentityBlocking(identity: VestaIdentity, password: String, options: IdentityBackupOptions): String {
        val cost: BackupCost = BackupCost.resolve(options)
        val salt: ByteArray = BackupCrypto.randomBytes(BackupCrypto.SALT_LENGTH)
        val material: ByteArray = BackupCrypto.deriveMaterial(password, salt, cost)
        return BackupCrypto.seal(identity, material, salt, cost).toString()
    }

    internal fun importIdentityBlocking(blob: String, password: String): VestaIdentity {
        val parsed: ParsedBackup = BackupCrypto.parseText(blob)
        return BackupCrypto.open(parsed, BackupCrypto.deriveMaterial(password, parsed.salt, parsed.cost))
    }
}
