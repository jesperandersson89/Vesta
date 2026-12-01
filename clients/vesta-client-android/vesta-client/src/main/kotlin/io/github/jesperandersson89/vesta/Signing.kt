package io.github.jesperandersson89.vesta

import java.security.MessageDigest
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer

/** Ed25519 and event-signing primitives. Output matches the C# `EventSigner`, byte for byte. */
public object Signing {
    private val signingTimestamp: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'")

    /** `clientId = base64url(sha256(publicKey))[:22]`. */
    public fun deriveClientId(publicKey: ByteArray): String =
        Base64Url.encode(MessageDigest.getInstance("SHA-256").digest(publicKey)).take(22)

    /** The 32-byte Ed25519 public key for a 32-byte private seed. */
    public fun publicKeyFromSeed(seed: ByteArray): ByteArray = Ed25519PrivateKeyParameters(seed, 0).generatePublicKey().encoded

    public fun sign(message: ByteArray, seed: ByteArray): ByteArray {
        val signer = Ed25519Signer()
        signer.init(true, Ed25519PrivateKeyParameters(seed, 0))
        signer.update(message, 0, message.size)
        return signer.generateSignature()
    }

    public fun verify(signature: ByteArray, message: ByteArray, publicKey: ByteArray): Boolean = try {
        val signer = Ed25519Signer()
        signer.init(false, Ed25519PublicKeyParameters(publicKey, 0))
        signer.update(message, 0, message.size)
        signer.verifySignature(signature)
    } catch (_: RuntimeException) {
        false
    }

    /** Normalizes any ISO-8601 timestamp to `yyyy-MM-ddTHH:mm:ssZ` (UTC, second precision), as signed. */
    public fun normalizeTimestampForSigning(timestamp: String): String =
        OffsetDateTime.parse(timestamp).withOffsetSameInstant(ZoneOffset.UTC).format(signingTimestamp)

    /** The RFC 8785 canonical bytes an event signature covers. */
    public fun buildSigningInput(event: VestaEvent): ByteArray {
        val fields = JsonObject(
            mapOf(
                "channelId" to JsonPrimitive(event.channelId),
                "clientId" to JsonPrimitive(event.clientId),
                "id" to JsonPrimitive(event.id),
                "parentId" to (event.parentId?.let { JsonPrimitive(it) } ?: JsonNull),
                "payload" to event.payload,
                "timestamp" to JsonPrimitive(normalizeTimestampForSigning(event.timestamp)),
                "type" to JsonPrimitive(event.eventType),
            ),
        )
        return Jcs.canonicalize(fields).toByteArray(Charsets.UTF_8)
    }

    /** Returns [event] with its signature set; [seed] is the 32-byte Ed25519 private key. */
    public fun signEvent(event: VestaEvent, seed: ByteArray): VestaEvent =
        event.copy(signature = Base64Url.encode(sign(buildSigningInput(event), seed)))

    /**
     * True when [VestaEvent.signature] is a valid signature by [publicKey] over the signed fields. It does not
     * check that [VestaEvent.clientId] belongs to the key: compare it with [deriveClientId] yourself.
     */
    public fun verifyEvent(event: VestaEvent, publicKey: ByteArray): Boolean {
        val signature: String = event.signature ?: return false
        return try {
            verify(Base64Url.decode(signature), buildSigningInput(event), publicKey)
        } catch (_: IllegalArgumentException) {
            false
        }
    }

    /** Bytes signed to answer a relay `CHALLENGE`: `"vesta-hello-v1\n{nonce}\n{clientId}"`. */
    public fun buildHelloProofInput(nonce: String, clientId: String): ByteArray =
        "vesta-hello-v1\n$nonce\n$clientId".toByteArray(Charsets.UTF_8)

    /** Signs a relay `CHALLENGE` nonce; returns the base64url signature for a `PROVE` message. */
    public fun signHelloProof(nonce: String, clientId: String, seed: ByteArray): String =
        Base64Url.encode(sign(buildHelloProofInput(nonce, clientId), seed))
}
