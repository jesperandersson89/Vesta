package io.github.jesperandersson89.vestatodo.data

import io.github.jesperandersson89.vesta.LwwMap
import io.github.jesperandersson89.vesta.LwwMapUpdate
import io.github.jesperandersson89.vesta.SequencedEvent
import io.github.jesperandersson89.vesta.VestaEvent
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

/** My lists, read from my private home channel. Only events I authored count. */
class HomeProjection(private val me: String) {
    private val entries: LwwMap<String, ListEntry> = LwwMap { event: VestaEvent ->
        val payload: JsonObject? = event.payload as? JsonObject
        if (event.clientId != me || event.eventType != TodoProtocol.LIST_ENTRY || payload == null) return@LwwMap null
        val listId: String = payload.str("listId") ?: return@LwwMap null
        val status: ListStatus = payload.str("status")?.let { name -> ListStatus.entries.firstOrNull { it.name == name } }
            ?: return@LwwMap null
        LwwMapUpdate.Set(
            listId,
            ListEntry(listId, payload.str("title") ?: return@LwwMap null, payload.str("ownerId") ?: return@LwwMap null, status),
        )
    }

    val state: Map<String, ListEntry> get() = entries.state

    fun apply(event: SequencedEvent) = entries.apply(event)

    fun applyLocal(event: VestaEvent) = entries.applyLocal(event)
}

/**
 * Join requests addressed to me. Anyone can publish to a public inbox, so a request is only believed for what it
 * proves: the requester is the event's author, never a field of the payload. Requests I have handled are removed
 * by events I authored.
 */
class InboxProjection(private val me: String) {
    private val requests: LwwMap<String, JoinRequest> = LwwMap { event: VestaEvent ->
        val payload: JsonObject = event.payload as? JsonObject ?: return@LwwMap null
        when (event.eventType) {
            TodoProtocol.JOIN_REQUEST -> {
                val listId: String = payload.str("listId") ?: return@LwwMap null
                LwwMapUpdate.Set(
                    TodoProtocol.requestKey(listId, event.clientId),
                    JoinRequest(listId, payload.str("title") ?: "", event.clientId, payload.str("name") ?: event.clientId),
                )
            }
            TodoProtocol.JOIN_RESOLVED -> {
                if (event.clientId != me) return@LwwMap null
                val listId: String = payload.str("listId") ?: return@LwwMap null
                LwwMapUpdate.Remove(TodoProtocol.requestKey(listId, payload.str("requesterId") ?: return@LwwMap null))
            }
            else -> null
        }
    }

    val state: Collection<JoinRequest> get() = requests.state.values

    fun apply(event: SequencedEvent) = requests.apply(event)

    fun applyLocal(event: VestaEvent) = requests.applyLocal(event)
}

/**
 * One list: its items (last writer wins per item id) and its members. Members are only believed when the list's
 * owner announced them: the trusted-writer pattern, checked here because the relay does not look at payloads.
 */
class ListProjection(private val ownerId: String) {
    private val items: LwwMap<String, Todo> = LwwMap { event: VestaEvent ->
        val payload: JsonObject = event.payload as? JsonObject ?: return@LwwMap null
        val id: String = payload.str("id") ?: return@LwwMap null
        when (event.eventType) {
            TodoProtocol.ITEM_SET -> LwwMapUpdate.Set(
                id,
                Todo(id, payload.str("title") ?: return@LwwMap null, (payload["done"] as? JsonPrimitive)?.booleanOrNull ?: false),
            )
            TodoProtocol.ITEM_REMOVED -> LwwMapUpdate.Remove(id)
            else -> null
        }
    }

    private val members: LwwMap<String, Member> = LwwMap { event: VestaEvent ->
        val payload: JsonObject = event.payload as? JsonObject ?: return@LwwMap null
        if (event.eventType != TodoProtocol.MEMBER_ADDED || event.clientId != ownerId) return@LwwMap null
        val id: String = payload.str("memberId") ?: return@LwwMap null
        LwwMapUpdate.Set(id, Member(id, payload.str("name") ?: id))
    }

    val todos: List<Todo> get() = items.state.values.toList()

    val people: List<Member> get() = members.state.values.toList()

    fun apply(event: SequencedEvent) {
        items.apply(event)
        members.apply(event)
    }

    fun applyLocal(event: VestaEvent) {
        items.applyLocal(event)
        members.applyLocal(event)
    }
}
