package io.github.jesperandersson89.timecapsule.data

import io.github.jesperandersson89.vesta.Base64Url
import io.github.jesperandersson89.vesta.ChannelCryptoException
import io.github.jesperandersson89.vesta.ChannelKeyPair
import io.github.jesperandersson89.vesta.Jcs
import io.github.jesperandersson89.vesta.SealedBox
import io.github.jesperandersson89.vesta.Sealing
import io.github.jesperandersson89.vesta.Shamir
import io.github.jesperandersson89.vesta.ShamirShare
import io.github.jesperandersson89.vesta.Signing
import io.github.jesperandersson89.vesta.VestaIdentity
import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.time.Instant
import java.time.format.DateTimeParseException
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

/**
 * The Time Capsule wire format, version 1 (documented in FORMAT.md so a script can open a capsule without this app).
 *
 * Pure functions and value types, no Android and no networking: everything here is unit-tested on the JVM.
 */
object CapsuleProtocol {
    const val APP_ID: String = "timecapsule"
    const val VERSION: Int = 1

    const val CAPSULE: String = "capsule"
    const val NOTE: String = "note"
    const val RELEASE: String = "release"

    const val MAX_NAME: Int = 40
    const val MAX_TITLE: Int = 80
    const val MAX_TEXT: Int = 20_000
    const val MIN_OPEN_DELAY_SECONDS: Long = 60

    private const val CARD_PREFIX: String = "vtc1."
    private const val GROUP_INFO: String = "vesta-timecapsule-group-v1"
    private const val INBOX_INFO: String = "vesta-timecapsule-inbox-v1"
    private const val BODY_AAD: String = "vesta-timecapsule-body-v1"
    private const val ENVELOPE_AAD: String = "vesta-timecapsule-envelope-v1"
    private const val NOTE_AAD: String = "vesta-timecapsule-note-v1"
    private const val SHARE_AAD: String = "vesta-timecapsule-share-v1"
    private const val CARD_DOMAIN: String = "vesta-timecapsule-card-v1"
    private const val NONCE_BYTES: Int = 12

    private val random: SecureRandom = SecureRandom()
    private val capsuleIdPattern: Regex = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
    private val groupIdPattern: Regex = Regex("[0-9a-f]{32}")

    // ── Channels ─────────────────────────────────────────────────────────────

    /** The sealed capsule; broadcast, so only the author writes and anyone (any future phone) can read. */
    fun capsuleChannel(capsuleId: String): String = "$APP_ID/c/$capsuleId"

    /** Released shares; open, so recipients need no grant. Every event is checked against the writer's device group. */
    fun releaseChannel(capsuleId: String): String = "$APP_ID/r/$capsuleId"

    /** A person's mailbox: sealed notes addressed to them (a capsule arrived, my own contacts). Open. */
    fun mailboxChannel(groupId: String): String = "$APP_ID/m/$groupId"

    fun isCapsuleId(value: String): Boolean = capsuleIdPattern.matches(value)

    fun isGroupId(value: String): Boolean = groupIdPattern.matches(value)

    // ── Keys derived from the recovery phrase ────────────────────────────────

    /** The person's device-group id: `hex(HKDF(paperSeed, info = "vesta-timecapsule-group-v1"))[0:32]`. */
    fun groupIdOf(paperSeed: ByteArray): String = hkdf(paperSeed, GROUP_INFO, 16).joinToString("") { "%02x".format(it) }

    /** The person's inbox X25519 pair: `HKDF(paperSeed, info = "vesta-timecapsule-inbox-v1")` as the private key. */
    fun inboxOf(paperSeed: ByteArray): ChannelKeyPair = ChannelKeyPair.fromPrivateKey(hkdf(paperSeed, INBOX_INFO, 32))

    /** HKDF-SHA256 with an empty salt, as RFC 5869 and every SDK's HKDF (length <= 32). */
    internal fun hkdf(ikm: ByteArray, info: String, length: Int): ByteArray {
        require(length in 1..32)
        val mac: Mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(ByteArray(32), "HmacSHA256"))
        val prk: ByteArray = mac.doFinal(ikm)
        mac.init(SecretKeySpec(prk, "HmacSHA256"))
        mac.update(info.toByteArray(Charsets.UTF_8))
        mac.update(1.toByte())
        return mac.doFinal().copyOf(length)
    }

    // ── AAD: every sealed piece names what it is, which capsule and which recipient ──

    fun bodyAad(capsuleId: String): ByteArray = "$BODY_AAD\n$capsuleId".toByteArray(Charsets.UTF_8)

    fun envelopeAad(capsuleId: String, recipientGroupId: String): ByteArray =
        "$ENVELOPE_AAD\n$capsuleId\n$recipientGroupId".toByteArray(Charsets.UTF_8)

    fun noteAad(recipientGroupId: String): ByteArray = "$NOTE_AAD\n$recipientGroupId".toByteArray(Charsets.UTF_8)

    fun shareAad(capsuleId: String, recipientGroupId: String): ByteArray =
        "$SHARE_AAD\n$capsuleId\n$recipientGroupId".toByteArray(Charsets.UTF_8)

    // ── Contact cards ────────────────────────────────────────────────────────

    /** Signs [person] with the paper identity: the card is what a friend scans to add you. */
    fun encodeCard(person: Person, paper: VestaIdentity): String {
        require(Base64Url.encode(paper.publicKey) == person.founderKey) { "The card must be signed by the person's recovery key." }
        val signature: ByteArray = Signing.sign(cardSigningInput(person), paper.privateKey)
        val json = JsonObject(person.toJson() + ("v" to JsonPrimitive(VERSION)) + ("sig" to JsonPrimitive(Base64Url.encode(signature))))
        return CARD_PREFIX + Base64Url.encode(json.toString().toByteArray(Charsets.UTF_8))
    }

    /** Parses and verifies a card; null when it is malformed or the signature does not match its recovery key. */
    fun decodeCard(code: String): Person? {
        val trimmed: String = code.trim()
        if (!trimmed.startsWith(CARD_PREFIX)) return null
        val obj: JsonObject = parseObject(
            try {
                Base64Url.decode(trimmed.removePrefix(CARD_PREFIX))
            } catch (_: IllegalArgumentException) {
                return null
            },
        ) ?: return null
        if (obj.int("v") != VERSION) return null
        val person: Person = Person.fromJson(obj) ?: return null
        val signature: ByteArray = obj.bytes("sig") ?: return null
        val founderKey: ByteArray = Base64Url.decode(person.founderKey)
        return person.takeIf { Signing.verify(signature, cardSigningInput(it), founderKey) }
    }

    private fun cardSigningInput(person: Person): ByteArray =
        (CARD_DOMAIN + "\n" + Jcs.canonicalize(JsonObject(person.toJson()))).toByteArray(Charsets.UTF_8)

    // ── Writing a capsule ────────────────────────────────────────────────────

    /**
     * The whole `capsule` payload: a random content key encrypts the letter, the key is split into one Shamir share per
     * recipient (any [threshold] rebuild it), and each recipient's envelope is sealed to their inbox key. The content
     * key exists only inside this function.
     */
    fun buildCapsule(capsuleId: String, title: String, text: String, openAt: Instant, author: Person, recipients: List<Person>, threshold: Int): JsonObject {
        val contentKey: ByteArray = newContentKey()
        try {
            val shares: List<ShamirShare> = Shamir.split(contentKey, recipients.size, threshold)
            val envelopes: List<SealedBox> = recipients.mapIndexed { i: Int, person: Person ->
                sealEnvelope(Envelope(capsuleId, title, openAt, author, threshold, recipients, shares[i]), person)
            }
            return capsulePayload(encryptBody(contentKey, capsuleId, text), envelopes)
        } finally {
            contentKey.fill(0)
        }
    }
    /** Encrypts the letter under [contentKey]: AES-256-GCM, AAD binds the capsule id. */
    fun encryptBody(contentKey: ByteArray, capsuleId: String, text: String): JsonObject {
        val nonce: ByteArray = ByteArray(NONCE_BYTES).also { random.nextBytes(it) }
        val plaintext: ByteArray = JsonObject(mapOf("text" to JsonPrimitive(text))).toString().toByteArray(Charsets.UTF_8)
        val ct: ByteArray = gcm(Cipher.ENCRYPT_MODE, contentKey, nonce, bodyAad(capsuleId), plaintext)
        return JsonObject(mapOf("n" to JsonPrimitive(Base64Url.encode(nonce)), "ct" to JsonPrimitive(Base64Url.encode(ct))))
    }

    /** The letter, or null when [contentKey] is wrong (too few or bad shares) or the body was tampered with. */
    fun decryptBody(contentKey: ByteArray, capsuleId: String, body: JsonObject): String? = try {
        val nonce: ByteArray = body.bytes("n") ?: return null
        val ct: ByteArray = body.bytes("ct") ?: return null
        parseObject(gcm(Cipher.DECRYPT_MODE, contentKey, nonce, bodyAad(capsuleId), ct))?.string("text")
    } catch (_: GeneralSecurityException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    /** The `capsule` event payload: the encrypted body plus one sealed envelope per recipient, in random order. */
    fun capsulePayload(body: JsonObject, envelopes: List<SealedBox>): JsonObject = JsonObject(
        mapOf(
            "v" to JsonPrimitive(VERSION),
            "body" to body,
            "envelopes" to JsonArray(envelopes.shuffled(random).map { it.toJson() }),
        ),
    )

    fun sealEnvelope(envelope: Envelope, recipient: Person): SealedBox =
        Sealing.seal(envelope.toJson().toString().toByteArray(Charsets.UTF_8), recipient.inboxPublicKey, envelopeAad(envelope.capsuleId, recipient.groupId))

    /** Tries every envelope of a `capsule` payload; returns mine (and the body) or null if none is sealed to me. */
    fun openCapsule(payload: JsonElement, capsuleId: String, me: String, inbox: ChannelKeyPair): Pair<Envelope, JsonObject>? {
        val obj: JsonObject = payload as? JsonObject ?: return null
        if (obj.int("v") != VERSION) return null
        val body: JsonObject = obj["body"] as? JsonObject ?: return null
        val envelopes: JsonArray = obj["envelopes"] as? JsonArray ?: return null
        for (element: JsonElement in envelopes) {
            val box: SealedBox = sealedBoxOrNull(element) ?: continue
            val plaintext: ByteArray = openOrNull(box, inbox, envelopeAad(capsuleId, me)) ?: continue
            val envelope: Envelope = parseObject(plaintext)?.let { Envelope.fromJson(it) } ?: continue
            if (envelope.capsuleId != capsuleId || envelope.recipients.none { it.groupId == me }) continue
            return envelope to body
        }
        return null
    }

    // ── Mailbox notes ────────────────────────────────────────────────────────

    fun notePayload(note: Note, recipient: Person): JsonObject = notePayload(note, recipient.groupId, recipient.inboxPublicKey)

    fun notePayload(note: Note, recipientGroupId: String, recipientInboxKey: ByteArray): JsonObject {
        val plaintext: JsonObject = when (note) {
            is Note.CapsuleArrived -> JsonObject(mapOf("kind" to JsonPrimitive("capsule"), "capsuleId" to JsonPrimitive(note.capsuleId)))
            is Note.ContactSaved -> JsonObject(mapOf("kind" to JsonPrimitive("contact"), "card" to JsonPrimitive(note.card)))
        }
        val box: SealedBox = Sealing.seal(plaintext.toString().toByteArray(Charsets.UTF_8), recipientInboxKey, noteAad(recipientGroupId))
        return JsonObject(mapOf("v" to JsonPrimitive(VERSION), "box" to box.toJson()))
    }

    fun openNote(payload: JsonElement, me: String, inbox: ChannelKeyPair): Note? {
        val obj: JsonObject = payload as? JsonObject ?: return null
        if (obj.int("v") != VERSION) return null
        val box: SealedBox = sealedBoxOrNull(obj["box"]) ?: return null
        val note: JsonObject = openOrNull(box, inbox, noteAad(me))?.let { parseObject(it) } ?: return null
        return when (note.string("kind")) {
            "capsule" -> note.string("capsuleId")?.takeIf { isCapsuleId(it) }?.let { Note.CapsuleArrived(it) }
            "contact" -> note.string("card")?.let { Note.ContactSaved(it) }
            else -> null
        }
    }

    // ── Releasing shares ─────────────────────────────────────────────────────

    /** My share re-sealed to every *other* recipient, never in the clear, so the relay cannot collect shares. */
    fun releasePayload(envelope: Envelope, me: String): JsonObject {
        val content: ByteArray = JsonObject(
            mapOf("from" to JsonPrimitive(me), "share" to JsonPrimitive(Base64Url.encode(envelope.share.toBytes()))),
        ).toString().toByteArray(Charsets.UTF_8)
        val boxes: List<JsonObject> = envelope.recipients
            .filter { it.groupId != me }
            .map { Sealing.seal(content, it.inboxPublicKey, shareAad(envelope.capsuleId, it.groupId)).toJson() }
        return JsonObject(mapOf("v" to JsonPrimitive(VERSION), "boxes" to JsonArray(boxes.shuffled(random))))
    }

    /** The share in a `release` payload that was sealed to me, with the group it claims to come from. */
    fun openRelease(payload: JsonElement, capsuleId: String, me: String, inbox: ChannelKeyPair): ReleasedShare? {
        val obj: JsonObject = payload as? JsonObject ?: return null
        if (obj.int("v") != VERSION) return null
        val boxes: JsonArray = obj["boxes"] as? JsonArray ?: return null
        for (element: JsonElement in boxes) {
            val box: SealedBox = sealedBoxOrNull(element) ?: continue
            val content: JsonObject = openOrNull(box, inbox, shareAad(capsuleId, me))?.let { parseObject(it) } ?: continue
            val from: String = content.string("from")?.takeIf { isGroupId(it) } ?: continue
            val share: ShamirShare = content.bytes("share")?.let { shareOrNull(it) } ?: continue
            return ReleasedShare(from, share)
        }
        return null
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    fun newContentKey(): ByteArray = ByteArray(32).also { random.nextBytes(it) }

    /** Default threshold: a majority, and never 1 when there is more than one recipient (nobody opens alone). */
    fun defaultThreshold(recipients: Int): Int = if (recipients <= 1) 1 else maxOf(2, (recipients + 1) / 2)

    private fun gcm(mode: Int, key: ByteArray, nonce: ByteArray, aad: ByteArray, input: ByteArray): ByteArray {
        val cipher: Cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD(aad)
        return cipher.doFinal(input)
    }

    private fun openOrNull(box: SealedBox, inbox: ChannelKeyPair, aad: ByteArray): ByteArray? = try {
        Sealing.open(box, inbox, aad)
    } catch (_: ChannelCryptoException) {
        null
    }

    private fun sealedBoxOrNull(element: JsonElement?): SealedBox? = try {
        element?.let { SealedBox.fromJson(it) }
    } catch (_: ChannelCryptoException) {
        null
    }

    internal fun shareOrNull(bytes: ByteArray): ShamirShare? = try {
        ShamirShare.fromBytes(bytes)
    } catch (_: IllegalArgumentException) {
        null
    }

    internal fun parseObject(bytes: ByteArray): JsonObject? = try {
        Json.parseToJsonElement(String(bytes, Charsets.UTF_8)) as? JsonObject
    } catch (_: SerializationException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }
}

/** A person as others see them: their device group, display name and the two public keys their recovery phrase derives. */
data class Person(
    val groupId: String,
    val name: String,
    /** base64url X25519 public key that shares and notes are sealed to. */
    val inboxKey: String,
    /** base64url Ed25519 public key of the recovery identity: the founder of the device group, the card's signer. */
    val founderKey: String,
) {
    val inboxPublicKey: ByteArray get() = Base64Url.decode(inboxKey)

    val founderClientId: String get() = Signing.deriveClientId(Base64Url.decode(founderKey))

    fun toJson(): Map<String, JsonElement> = linkedMapOf(
        "groupId" to JsonPrimitive(groupId),
        "name" to JsonPrimitive(name),
        "inboxKey" to JsonPrimitive(inboxKey),
        "founderKey" to JsonPrimitive(founderKey),
    )

    companion object {
        fun fromJson(obj: JsonObject): Person? {
            val groupId: String = obj.string("groupId")?.takeIf { CapsuleProtocol.isGroupId(it) } ?: return null
            val name: String = obj.string("name")?.takeIf { it.isNotBlank() && it.length <= CapsuleProtocol.MAX_NAME } ?: return null
            val inboxKey: String = obj.string("inboxKey")?.takeIf { obj.bytes("inboxKey")?.size == 32 } ?: return null
            val founderKey: String = obj.string("founderKey")?.takeIf { obj.bytes("founderKey")?.size == 32 } ?: return null
            return Person(groupId, name, inboxKey, founderKey)
        }
    }
}

/** What one recipient finds in their sealed envelope: everything about the capsule except the letter, plus their share. */
data class Envelope(
    val capsuleId: String,
    val title: String,
    val openAt: Instant,
    val author: Person,
    val threshold: Int,
    val recipients: List<Person>,
    val share: ShamirShare,
) {
    fun toJson(): JsonObject = JsonObject(
        linkedMapOf(
            "v" to JsonPrimitive(CapsuleProtocol.VERSION),
            "capsuleId" to JsonPrimitive(capsuleId),
            "title" to JsonPrimitive(title),
            "openAt" to JsonPrimitive(openAt.toString()),
            "author" to JsonObject(author.toJson()),
            "threshold" to JsonPrimitive(threshold),
            "recipients" to JsonArray(recipients.map { JsonObject(it.toJson()) }),
            "share" to JsonPrimitive(Base64Url.encode(share.toBytes())),
        ),
    )

    companion object {
        fun fromJson(obj: JsonObject): Envelope? {
            if (obj.int("v") != CapsuleProtocol.VERSION) return null
            val capsuleId: String = obj.string("capsuleId")?.takeIf { CapsuleProtocol.isCapsuleId(it) } ?: return null
            val title: String = obj.string("title")?.takeIf { it.length <= CapsuleProtocol.MAX_TITLE } ?: return null
            val openAt: Instant = try {
                Instant.parse(obj.string("openAt") ?: return null)
            } catch (_: DateTimeParseException) {
                return null
            }
            val author: Person = (obj["author"] as? JsonObject)?.let { Person.fromJson(it) } ?: return null
            val recipients: List<Person> = (obj["recipients"] as? JsonArray)?.map { (it as? JsonObject)?.let { p -> Person.fromJson(p) } ?: return null } ?: return null
            if (recipients.isEmpty() || recipients.map { it.groupId }.toSet().size != recipients.size) return null
            val threshold: Int = obj.int("threshold")?.takeIf { it in 1..recipients.size } ?: return null
            val share: ShamirShare = obj.bytes("share")?.let { CapsuleProtocol.shareOrNull(it) } ?: return null
            if (share.index > recipients.size) return null
            return Envelope(capsuleId, title, openAt, author, threshold, recipients, share)
        }
    }
}

/** A sealed note in someone's mailbox. */
sealed interface Note {
    /** "A capsule for you exists": the mailbox is the index a restored phone rebuilds everything from. */
    data class CapsuleArrived(val capsuleId: String) : Note

    /** A contact I added, kept in my own mailbox so the recovery phrase brings my contacts back too. */
    data class ContactSaved(val card: String) : Note
}

/** A share another recipient released to me, and the group it claims to come from (checked against the signer). */
data class ReleasedShare(val from: String, val share: ShamirShare)

internal fun JsonObject.string(name: String): String? = (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.content

internal fun JsonObject.int(name: String): Int? = (this[name] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull

internal fun JsonObject.bytes(name: String): ByteArray? = string(name)?.let {
    try {
        Base64Url.decode(it)
    } catch (_: IllegalArgumentException) {
        null
    }
}
