package io.github.jesperandersson89.vestatodo

import io.github.jesperandersson89.vesta.SequencedEvent
import io.github.jesperandersson89.vesta.VestaEvent
import io.github.jesperandersson89.vesta.createUnsignedEvent
import io.github.jesperandersson89.vestatodo.data.HomeProjection
import io.github.jesperandersson89.vestatodo.data.InboxProjection
import io.github.jesperandersson89.vestatodo.data.InviteCode
import io.github.jesperandersson89.vestatodo.data.ListEntry
import io.github.jesperandersson89.vestatodo.data.ListProjection
import io.github.jesperandersson89.vestatodo.data.ListStatus
import io.github.jesperandersson89.vestatodo.data.Member
import io.github.jesperandersson89.vestatodo.data.Todo
import io.github.jesperandersson89.vestatodo.data.TodoProtocol
import io.github.jesperandersson89.vestatodo.data.isValidMemberId
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtocolAndProjectionTests {
    private val me = "AAAAAAAAAAAAAAAAAAAAAA"
    private val owner = "BBBBBBBBBBBBBBBBBBBBBB"
    private val stranger = "CCCCCCCCCCCCCCCCCCCCCC"
    private val listId = "0190e8f0-0000-7000-8000-000000000001"
    private var sequence = 0L

    private fun event(channel: String, author: String, type: String, payload: JsonObject, timestamp: String): SequencedEvent {
        val base: VestaEvent = createUnsignedEvent(channel, author, type, payload)
        return SequencedEvent(base.copy(timestamp = timestamp), ++sequence, timestamp)
    }

    @Test
    fun inviteCode_roundTrip_keepsListTitleAndOwner() {
        val code = InviteCode(listId, "Weekend trip ✈", owner)
        assertEquals(code, InviteCode.parse("  ${code.encode()}\n"))
    }

    @Test
    fun inviteCode_garbageOrTampered_isRejected() {
        assertNull(InviteCode.parse("hello"))
        assertNull(InviteCode.parse("vesta-todo:%%%"))
        assertNull(InviteCode.parse("vesta-todo:" + io.github.jesperandersson89.vesta.Base64Url.encode("""{"l":"nope","t":"x","o":"$owner"}""".toByteArray())))
        assertNull(InviteCode.parse("vesta-todo:" + io.github.jesperandersson89.vesta.Base64Url.encode("""{"l":"$listId","t":"x","o":"short"}""".toByteArray())))
    }

    @Test
    fun memberId_mustBe22Base64UrlCharacters() {
        assertTrue(isValidMemberId(" $me "))
        assertFalse(isValidMemberId("too-short"))
        assertFalse(isValidMemberId("has spaces in it 123456"))
    }

    @Test
    fun channels_areLowerCaseSlugsEvenForMixedCaseClientIds() {
        val slug = Regex("^[a-z0-9][a-z0-9\\-/]*[a-z0-9]$")
        val mixed = "Xk9mQ2pLvN3wR8tY5uA7bC"
        for (channel: String in listOf(TodoProtocol.homeChannel(mixed), TodoProtocol.inboxChannel(mixed), TodoProtocol.listChannel(listId))) {
            assertTrue(channel, slug.matches(channel))
        }
        assertEquals(TodoProtocol.homeChannel(mixed), TodoProtocol.homeChannel(mixed))
        assertFalse(TodoProtocol.homeChannel(mixed) == TodoProtocol.inboxChannel(mixed))
    }

    @Test
    fun home_pendingThenActive_latestEntryWins_andForeignAuthorIgnored() {
        val home = HomeProjection(me)
        val channel = TodoProtocol.homeChannel(me)
        fun entry(status: ListStatus) = TodoProtocol.listEntryPayload(ListEntry(listId, "Trip", owner, status))
        home.apply(event(channel, me, TodoProtocol.LIST_ENTRY, entry(ListStatus.PENDING), "2026-01-01T00:00:01.000Z"))
        assertEquals(ListStatus.PENDING, home.state.getValue(listId).status)
        home.apply(event(channel, stranger, TodoProtocol.LIST_ENTRY, entry(ListStatus.DISMISSED), "2026-01-01T00:00:02.000Z"))
        assertEquals(ListStatus.PENDING, home.state.getValue(listId).status)
        home.apply(event(channel, me, TodoProtocol.LIST_ENTRY, entry(ListStatus.ACTIVE), "2026-01-01T00:00:03.000Z"))
        assertEquals(ListStatus.ACTIVE, home.state.getValue(listId).status)
    }

    @Test
    fun inbox_requesterIsTheEventAuthor_notAPayloadClaim() {
        val inbox = InboxProjection(me)
        val channel = TodoProtocol.inboxChannel(me)
        // The payload cannot name someone else: there is no requester field to forge.
        inbox.apply(event(channel, stranger, TodoProtocol.JOIN_REQUEST, TodoProtocol.joinRequestPayload(listId, "Trip", "Eve"), "2026-01-01T00:00:01.000Z"))
        val request = inbox.state.single()
        assertEquals(stranger, request.requesterId)
        assertEquals("Eve", request.requesterName)
    }

    @Test
    fun inbox_resolved_onlyCountsWhenIAuthoredIt() {
        val inbox = InboxProjection(me)
        val channel = TodoProtocol.inboxChannel(me)
        inbox.apply(event(channel, stranger, TodoProtocol.JOIN_REQUEST, TodoProtocol.joinRequestPayload(listId, "Trip", "Eve"), "2026-01-01T00:00:01.000Z"))
        inbox.apply(event(channel, stranger, TodoProtocol.JOIN_RESOLVED, TodoProtocol.joinResolvedPayload(listId, stranger), "2026-01-01T00:00:02.000Z"))
        assertEquals(1, inbox.state.size)
        inbox.apply(event(channel, me, TodoProtocol.JOIN_RESOLVED, TodoProtocol.joinResolvedPayload(listId, stranger), "2026-01-01T00:00:03.000Z"))
        assertTrue(inbox.state.isEmpty())
    }

    @Test
    fun list_itemsAreLastWriterWinsPerItem_andRemovalSticks() {
        val list = ListProjection(owner)
        val channel = TodoProtocol.listChannel(listId)
        val item = "item-1"
        list.apply(event(channel, owner, TodoProtocol.ITEM_SET, TodoProtocol.itemSetPayload(Todo(item, "milk", false)), "2026-01-01T00:00:01.000Z"))
        list.apply(event(channel, me, TodoProtocol.ITEM_SET, TodoProtocol.itemSetPayload(Todo(item, "milk", true)), "2026-01-01T00:00:03.000Z"))
        // A late-arriving older write must not undo the newer one.
        list.apply(event(channel, owner, TodoProtocol.ITEM_SET, TodoProtocol.itemSetPayload(Todo(item, "oat milk", false)), "2026-01-01T00:00:02.000Z"))
        assertEquals(Todo(item, "milk", true), list.todos.single())
        list.apply(event(channel, me, TodoProtocol.ITEM_REMOVED, TodoProtocol.itemRemovedPayload(item), "2026-01-01T00:00:04.000Z"))
        assertTrue(list.todos.isEmpty())
    }

    @Test
    fun list_membersAreOnlyBelievedFromTheOwner() {
        val list = ListProjection(owner)
        val channel = TodoProtocol.listChannel(listId)
        list.apply(event(channel, owner, TodoProtocol.MEMBER_ADDED, TodoProtocol.memberAddedPayload(Member(me, "Me")), "2026-01-01T00:00:01.000Z"))
        list.apply(event(channel, me, TodoProtocol.MEMBER_ADDED, TodoProtocol.memberAddedPayload(Member(stranger, "Mallory")), "2026-01-01T00:00:02.000Z"))
        assertEquals(listOf(Member(me, "Me")), list.people)
        assertNotNull(list.people.firstOrNull())
    }
}
