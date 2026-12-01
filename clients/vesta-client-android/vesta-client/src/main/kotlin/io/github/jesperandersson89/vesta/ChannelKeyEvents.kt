package io.github.jesperandersson89.vesta

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** A verified key request: a member announcing its X25519 public key. */
public class ChannelKeyRequest(
    public val clientId: String,
    publicKey: ByteArray,
    x25519PublicKey: ByteArray,
) {
    private val publicKeyBytes: ByteArray = publicKey.copyOf()
    private val x25519Bytes: ByteArray = x25519PublicKey.copyOf()

    /** The member's 32-byte Ed25519 public key (it derives [clientId]). */
    public val publicKey: ByteArray get() = publicKeyBytes.copyOf()

    /** The member's 32-byte X25519 public key, which channel keys are sealed to. */
    public val x25519PublicKey: ByteArray get() = x25519Bytes.copyOf()

    override fun equals(other: Any?): Boolean =
        other is ChannelKeyRequest && clientId == other.clientId &&
            publicKeyBytes.contentEquals(other.publicKeyBytes) && x25519Bytes.contentEquals(other.x25519Bytes)

    override fun hashCode(): Int = 31 * clientId.hashCode() + x25519Bytes.contentHashCode()

    override fun toString(): String = "ChannelKeyRequest(clientId=$clientId)"
}

/** A verified key grant: an admin handing one recipient one or more sealed epochs. */
public data class ChannelKeyGrant(
    val adminClientId: String,
    val recipientClientId: String,
    val keys: List<SealedChannelKey>,
)

/**
 * The two control events that distribute channel keys on an encrypted channel (PLANNING #33 phase C). Both
 * are ordinary signed events with `vesta.*` types, so the relay lets them through the envelope check.
 *
 * - `vesta.channel-key-request`: payload `{ publicKey, x25519PublicKey }` (both base64url). Self-authenticating:
 *   the Ed25519 key must derive the author's `clientId` and the signature must verify.
 * - `vesta.channel-key`: payload `{ recipient, keys: [{ epoch, epk, n, ct }] }`. Only trust it when it is signed
 *   by one of the admin keys the app trusts, which [tryParseKeyGrant] checks.
 */
public object ChannelKeyEvents {
    public const val KEY_REQUEST_EVENT_TYPE: String = "vesta.channel-key-request"
    public const val KEY_GRANT_EVENT_TYPE: String = "vesta.channel-key"

    /** Builds and signs a key request from [identity] for [channelId]. */
    public fun buildKeyRequest(identity: VestaIdentity, channelId: String, keyPair: ChannelKeyPair): VestaEvent =
        createEvent(
            channelId,
            identity,
            KEY_REQUEST_EVENT_TYPE,
            JsonObject(
                mapOf(
                    "publicKey" to JsonPrimitive(Base64Url.encode(identity.publicKey)),
                    "x25519PublicKey" to JsonPrimitive(Base64Url.encode(keyPair.publicKey)),
                ),
            ),
        )

    /** Builds and signs a key grant from [admin] to [recipientClientId]; [keys] must not be empty. */
    public fun buildKeyGrant(admin: VestaIdentity, channelId: String, recipientClientId: String, keys: List<SealedChannelKey>): VestaEvent {
        require(keys.isNotEmpty()) { "A key grant must carry at least one sealed key." }
        return createEvent(
            channelId,
            admin,
            KEY_GRANT_EVENT_TYPE,
            JsonObject(
                mapOf(
                    "recipient" to JsonPrimitive(recipientClientId),
                    "keys" to JsonArray(
                        keys.map { k: SealedChannelKey ->
                            JsonObject(
                                mapOf(
                                    "epoch" to JsonPrimitive(k.epoch),
                                    "epk" to JsonPrimitive(k.epk),
                                    "n" to JsonPrimitive(k.n),
                                    "ct" to JsonPrimitive(k.ct),
                                ),
                            )
                        },
                    ),
                ),
            ),
        )
    }

    /**
     * Parses and verifies a key request. Returns null for any other event type, a malformed payload, a public
     * key that does not derive the author's client id, or a bad signature.
     */
    public fun tryParseKeyRequest(event: VestaEvent): ChannelKeyRequest? {
        if (event.eventType != KEY_REQUEST_EVENT_TYPE) return null
        val payload: JsonObject = event.payload as? JsonObject ?: return null
        val publicKey: ByteArray = tryDecode(payload["publicKey"], 32) ?: return null
        val x25519PublicKey: ByteArray = tryDecode(payload["x25519PublicKey"], 32) ?: return null
        if (Signing.deriveClientId(publicKey) != event.clientId) return null
        if (event.signature.isNullOrEmpty() || !Signing.verifyEvent(event, publicKey)) return null
        return ChannelKeyRequest(event.clientId, publicKey, x25519PublicKey)
    }

    /**
     * Parses and verifies a key grant against the admin keys the app trusts. Returns null for any other event
     * type, an author that is not one of [adminPublicKeys], a bad signature or a malformed payload. The caller
     * still has to check [ChannelKeyGrant.recipientClientId].
     */
    public fun tryParseKeyGrant(event: VestaEvent, adminPublicKeys: List<ByteArray>): ChannelKeyGrant? {
        if (event.eventType != KEY_GRANT_EVENT_TYPE) return null
        val admin: ByteArray = adminPublicKeys.firstOrNull { Signing.deriveClientId(it) == event.clientId } ?: return null
        if (event.signature.isNullOrEmpty() || !Signing.verifyEvent(event, admin)) return null
        val payload: JsonObject = event.payload as? JsonObject ?: return null
        val recipient: String = stringOf(payload["recipient"]) ?: return null
        val items: JsonArray = payload["keys"] as? JsonArray ?: return null
        if (items.isEmpty()) return null
        val keys: List<SealedChannelKey> = items.map { item: JsonElement -> parseSealedKey(item) ?: return null }
        return ChannelKeyGrant(event.clientId, recipient, keys)
    }

    private fun parseSealedKey(item: JsonElement): SealedChannelKey? {
        val obj: JsonObject = item as? JsonObject ?: return null
        val epoch: Int = (obj["epoch"] as? JsonPrimitive)?.takeIf { !it.isString }?.content?.toIntOrNull() ?: return null
        return SealedChannelKey(
            epoch,
            stringOf(obj["epk"]) ?: return null,
            stringOf(obj["n"]) ?: return null,
            stringOf(obj["ct"]) ?: return null,
        )
    }

    private fun stringOf(element: JsonElement?): String? = (element as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun tryDecode(element: JsonElement?, expectedLength: Int): ByteArray? {
        val text: String = stringOf(element) ?: return null
        return try {
            Base64Url.decode(text).takeIf { it.size == expectedLength }
        } catch (_: IllegalArgumentException) {
            null
        }
    }
}
