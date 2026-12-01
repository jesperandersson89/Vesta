package io.github.jesperandersson89.vesta

import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.text.Normalizer
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.bouncycastle.crypto.generators.Argon2BytesGenerator
import org.bouncycastle.crypto.params.Argon2Parameters

/** The Argon2id + AES-256-GCM machinery shared by [IdentityBackup] and [RelayBackup]. Synchronous and CPU/memory heavy. */
internal object BackupCrypto {
    const val FORMAT: String = "vesta-identity-backup"
    const val VERSION: Int = 1
    const val SALT_LENGTH: Int = 16
    const val MATERIAL_LENGTH: Int = 64
    private const val NONCE_LENGTH: Int = 12
    private const val TAG_LENGTH: Int = 16
    private const val SEED_LENGTH: Int = 32

    private val secureRandom: SecureRandom = SecureRandom()

    fun randomBytes(length: Int): ByteArray = ByteArray(length).also { secureRandom.nextBytes(it) }

    /** Argon2id into 64 bytes: the first 32 are the AES key, [RelayBackup] takes more. NFKC keeps passwords portable. */
    fun deriveMaterial(password: String, salt: ByteArray, cost: BackupCost): ByteArray {
        val passwordBytes: ByteArray = Normalizer.normalize(password, Normalizer.Form.NFKC).toByteArray(Charsets.UTF_8)
        val parameters: Argon2Parameters = Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
            .withVersion(Argon2Parameters.ARGON2_VERSION_13)
            .withIterations(cost.iterations)
            .withMemoryAsKB(cost.memoryKiB)
            .withParallelism(1)
            .withSalt(salt)
            .build()
        val material = ByteArray(MATERIAL_LENGTH)
        try {
            val generator = Argon2BytesGenerator()
            generator.init(parameters)
            generator.generateBytes(passwordBytes, material, 0, MATERIAL_LENGTH)
        } catch (_: OutOfMemoryError) {
            throw IdentityBackupException("Not enough memory for the Argon2id cost (${cost.memoryKiB} KiB).")
        } finally {
            passwordBytes.fill(0)
        }
        return material
    }

    private fun aad(clientId: String): ByteArray = "vesta-identity-backup-v1\n$clientId".toByteArray(Charsets.UTF_8)

    private fun cipher(mode: Int, material: ByteArray, nonce: ByteArray, clientId: String): Cipher {
        val cipher: Cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(mode, SecretKeySpec(material, 0, 32, "AES"), GCMParameterSpec(TAG_LENGTH * 8, nonce))
        cipher.updateAAD(aad(clientId))
        return cipher
    }

    /** The versioned blob for [identity], with the keys in the order the other SDKs emit them. */
    fun seal(identity: VestaIdentity, material: ByteArray, salt: ByteArray, cost: BackupCost): JsonObject {
        val nonce: ByteArray = randomBytes(NONCE_LENGTH)
        val sealed: ByteArray = cipher(Cipher.ENCRYPT_MODE, material, nonce, identity.clientId).doFinal(identity.privateKey)
        return JsonObject(
            mapOf(
                "format" to JsonPrimitive(FORMAT),
                "version" to JsonPrimitive(VERSION),
                "clientId" to JsonPrimitive(identity.clientId),
                "kdf" to JsonObject(
                    mapOf(
                        "name" to JsonPrimitive("argon2id"),
                        "memoryKiB" to JsonPrimitive(cost.memoryKiB),
                        "iterations" to JsonPrimitive(cost.iterations),
                        "parallelism" to JsonPrimitive(1),
                        "salt" to JsonPrimitive(Base64Url.encode(salt)),
                    ),
                ),
                "cipher" to JsonObject(
                    mapOf(
                        "name" to JsonPrimitive("aes-256-gcm"),
                        "nonce" to JsonPrimitive(Base64Url.encode(nonce)),
                    ),
                ),
                "ciphertext" to JsonPrimitive(Base64Url.encode(sealed)),
            ),
        )
    }

    private fun malformed(): IdentityBackupException = IdentityBackupException("The backup is malformed.")

    private fun JsonElement?.stringOrNull(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content

    /** An integral JSON number (`256` or `256.0`), like JavaScript's `Number.isInteger`; strings do not count. */
    private fun JsonElement?.integralOrNull(): Long? {
        val primitive: JsonPrimitive = this as? JsonPrimitive ?: return null
        if (primitive.isString || primitive is JsonNull) return null
        val value: Double = primitive.content.toDoubleOrNull() ?: return null
        return if (value == Math.floor(value) && Math.abs(value) < 1e15) value.toLong() else null
    }

    fun parseText(blob: String): ParsedBackup {
        val data: JsonElement = try {
            Json.parseToJsonElement(blob)
        } catch (_: IllegalArgumentException) {
            throw IdentityBackupException("The backup is not valid JSON.")
        }
        return parse(data)
    }

    fun parse(data: JsonElement): ParsedBackup {
        val root: JsonObject = data as? JsonObject ?: throw malformed()
        if (root["format"].stringOrNull() != FORMAT) throw IdentityBackupException("Not a Vesta identity backup.")
        if (root["version"].integralOrNull() != VERSION.toLong()) {
            throw IdentityBackupException("Unsupported backup version ${(root["version"] as? JsonPrimitive)?.content}.")
        }
        val kdf: JsonObject = root["kdf"] as? JsonObject ?: throw malformed()
        val cipher: JsonObject = root["cipher"] as? JsonObject ?: throw malformed()
        if (kdf["name"].stringOrNull() != "argon2id" || kdf["parallelism"].integralOrNull() != 1L ||
            cipher["name"].stringOrNull() != "aes-256-gcm"
        ) {
            throw IdentityBackupException("Unsupported backup algorithms.")
        }
        val cost: BackupCost = BackupCost.validate(kdf["memoryKiB"].integralOrNull(), kdf["iterations"].integralOrNull())
        try {
            val salt: ByteArray = Base64Url.decode(kdf["salt"].stringOrNull() ?: throw malformed())
            val nonce: ByteArray = Base64Url.decode(cipher["nonce"].stringOrNull() ?: throw malformed())
            val ciphertext: ByteArray = Base64Url.decode(root["ciphertext"].stringOrNull() ?: throw malformed())
            val clientId: String = root["clientId"].stringOrNull() ?: throw malformed()
            if (salt.size != SALT_LENGTH || nonce.size != NONCE_LENGTH || ciphertext.size != SEED_LENGTH + TAG_LENGTH) {
                throw malformed()
            }
            return ParsedBackup(clientId, cost, salt, nonce, ciphertext)
        } catch (_: IllegalArgumentException) {
            throw malformed()
        }
    }

    /** Decrypts [blob] with the 64-byte [material] and checks the seed really belongs to the stated client id. */
    fun open(blob: ParsedBackup, material: ByteArray): VestaIdentity {
        val seed: ByteArray = try {
            cipher(Cipher.DECRYPT_MODE, material, blob.nonce, blob.clientId).doFinal(blob.ciphertext)
        } catch (_: GeneralSecurityException) {
            throw IdentityBackupException("Wrong password, or the backup is corrupted.")
        }
        val identity: VestaIdentity = VestaIdentity.fromPrivateKey(seed)
        if (identity.clientId != blob.clientId) throw IdentityBackupException("The backup does not match its client id.")
        return identity
    }
}
