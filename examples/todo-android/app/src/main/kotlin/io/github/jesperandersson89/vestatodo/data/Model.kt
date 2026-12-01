package io.github.jesperandersson89.vestatodo.data

import io.github.jesperandersson89.vesta.ConnectionState

data class Todo(val id: String, val title: String, val done: Boolean)

/** [PENDING]: I asked to join and am waiting for the owner. [DISMISSED]: removed from my lists (kept as a tombstone). */
enum class ListStatus { PENDING, ACTIVE, DISMISSED }

data class ListEntry(val id: String, val title: String, val ownerId: String, val status: ListStatus)

data class Member(val id: String, val name: String)

/** Somebody who pasted an invite code for one of my lists and now waits for my approval. */
data class JoinRequest(val listId: String, val listTitle: String, val requesterId: String, val requesterName: String)

/** An owner granted me access to a list I never asked for (they added me by member id). */
data class Invitation(val listId: String, val title: String, val ownerId: String)

data class ListDetail(
    val entry: ListEntry,
    val items: List<Todo>,
    val members: List<Member>,
    /** Join requests for this list; only ever non-empty for its owner. */
    val requests: List<JoinRequest>,
    val isOwner: Boolean,
    /** The relay refused me access: the owner has not approved yet, or revoked me. */
    val accessDenied: Boolean,
)

data class Session(val relayUrl: String, val username: String, val clientId: String)

data class TodoUiState(
    val session: Session? = null,
    val connection: ConnectionState = ConnectionState.DISCONNECTED,
    val lists: List<ListEntry> = emptyList(),
    val invitations: List<Invitation> = emptyList(),
    val details: Map<String, ListDetail> = emptyMap(),
)

/** A problem the user can act on; the message is shown as is. */
class TodoException(message: String) : Exception(message)
