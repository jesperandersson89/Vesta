package io.github.jesperandersson89.vestatodo.data

import io.github.jesperandersson89.vesta.Base64Url
import java.security.MessageDigest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/**
 * The app's wire format: channel names, event types and payloads. The relay stores and forwards these and
 * never interprets them; everything below is client-side convention.
 *
 * Channels (the first segment, `todo`, is the app namespace):
 * - `todo/home-<digest>`  private, one per user: the lists I belong to, so a new device finds them again.
 * - `todo/inbox-<digest>` public, one per user: join requests addressed to me and approvals from list owners.
 * - `todo/list-<uuid>`    private, one per list: the items and the member list.
 */
object TodoProtocol {
    const val APP_ID: String = "todo"
    const val LIST_CHANNEL_PREFIX: String = "$APP_ID/list-"

    /** home channel: `{ listId, title, ownerId, status }`. The latest entry per list wins. */
    const val LIST_ENTRY: String = "app.todo.list-entry"

    /** inbox of the list owner: `{ listId, title, name }`. The requester is the event's author. */
    const val JOIN_REQUEST: String = "app.todo.join-request"

    /** inbox of the list owner: `{ listId, requesterId }`. Published by the owner once a request is handled. */
    const val JOIN_RESOLVED: String = "app.todo.join-resolved"

    /** inbox of the new member: `{ listId, title }`. The owner is the event's author. */
    const val JOIN_APPROVED: String = "app.todo.join-approved"

    /** list channel: `{ id, title, done }`. The latest set per item id wins. */
    const val ITEM_SET: String = "app.todo.item-set"

    /** list channel: `{ id }`. */
    const val ITEM_REMOVED: String = "app.todo.item-removed"

    /** list channel, from the owner only: `{ memberId, name }`. */
    const val MEMBER_ADDED: String = "app.todo.member-added"

    /** Channel ids are lower-case slugs, but a client id is mixed-case base64url, so channels use a digest of it. */
    private fun digest(clientId: String): String =
        MessageDigest.getInstance("SHA-256").digest(clientId.toByteArray(Charsets.UTF_8))
            .take(16).joinToString("") { "%02x".format(it) }

    fun homeChannel(clientId: String): String = "$APP_ID/home-${digest(clientId)}"

    fun inboxChannel(clientId: String): String = "$APP_ID/inbox-${digest(clientId)}"

    fun listChannel(listId: String): String = "$LIST_CHANNEL_PREFIX$listId"

    fun listIdOf(channelId: String): String? =
        channelId.takeIf { it.startsWith(LIST_CHANNEL_PREFIX) }?.removePrefix(LIST_CHANNEL_PREFIX)

    fun listEntryPayload(entry: ListEntry): JsonObject = buildJsonObject {
        put("listId", entry.id)
        put("title", entry.title)
        put("ownerId", entry.ownerId)
        put("status", entry.status.name)
    }

    fun joinRequestPayload(listId: String, title: String, name: String): JsonObject = buildJsonObject {
        put("listId", listId)
        put("title", title)
        put("name", name)
    }

    fun joinResolvedPayload(listId: String, requesterId: String): JsonObject = buildJsonObject {
        put("listId", listId)
        put("requesterId", requesterId)
    }

    fun joinApprovedPayload(listId: String, title: String): JsonObject = buildJsonObject {
        put("listId", listId)
        put("title", title)
    }

    fun itemSetPayload(todo: Todo): JsonObject = buildJsonObject {
        put("id", todo.id)
        put("title", todo.title)
        put("done", todo.done)
    }

    fun itemRemovedPayload(id: String): JsonObject = buildJsonObject { put("id", id) }

    fun memberAddedPayload(member: Member): JsonObject = buildJsonObject {
        put("memberId", member.id)
        put("name", member.name)
    }

    fun requestKey(listId: String, requesterId: String): String = "$listId|$requesterId"
}

/** What an invite code carries. It is a pointer, not a secret: joining still needs the owner's approval. */
data class InviteCode(val listId: String, val title: String, val ownerId: String) {
    fun encode(): String {
        val json: String = buildJsonObject {
            put("l", listId)
            put("t", title)
            put("o", ownerId)
        }.toString()
        return PREFIX + Base64Url.encode(json.toByteArray(Charsets.UTF_8))
    }

    companion object {
        private const val PREFIX: String = "vesta-todo:"
        private val uuid: Regex = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")
        private val clientId: Regex = Regex("^[A-Za-z0-9_-]{22}$")

        /** Parses a pasted code (surrounding whitespace is fine); null when it is not a valid invite code. */
        fun parse(text: String): InviteCode? {
            val trimmed: String = text.trim()
            if (!trimmed.startsWith(PREFIX)) return null
            return try {
                val json: JsonObject = Json.parseToJsonElement(
                    String(Base64Url.decode(trimmed.removePrefix(PREFIX)), Charsets.UTF_8),
                ).jsonObject
                val listId: String = (json["l"] as? JsonPrimitive)?.contentOrNull ?: return null
                val title: String = (json["t"] as? JsonPrimitive)?.contentOrNull ?: return null
                val ownerId: String = (json["o"] as? JsonPrimitive)?.contentOrNull ?: return null
                if (!uuid.matches(listId) || !clientId.matches(ownerId) || title.isBlank()) return null
                InviteCode(listId, title, ownerId)
            } catch (_: IllegalArgumentException) {
                null
            } catch (_: kotlinx.serialization.SerializationException) {
                null
            }
        }
    }
}

/** A member id is a client id: 22 characters of base64url. */
fun isValidMemberId(text: String): Boolean = Regex("^[A-Za-z0-9_-]{22}$").matches(text.trim())
