package io.github.jesperandersson89.vestatodo

import io.github.jesperandersson89.vesta.ConnectionState
import io.github.jesperandersson89.vesta.IdentityBackupOptions
import io.github.jesperandersson89.vesta.InMemoryClientEventStore
import io.github.jesperandersson89.vestatodo.data.IdentityVault
import io.github.jesperandersson89.vestatodo.data.JoinRequest
import io.github.jesperandersson89.vestatodo.data.ListDetail
import io.github.jesperandersson89.vestatodo.data.StoredSession
import io.github.jesperandersson89.vestatodo.data.TodoException
import io.github.jesperandersson89.vestatodo.data.TodoRepository
import io.github.jesperandersson89.vestatodo.data.TodoUiState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * The whole product against a real relay: sign up, share a list, approve, sync both ways, and open the account on
 * a second device. Skipped unless `VESTA_RELAY_URL` names a relay (open mode), e.g. a local one with
 * `UseInMemoryStore=true` and `Protocol__RequireSignedEvents=true`.
 */
class TwoUserFlowTests {
    private class MemoryVault : IdentityVault {
        var saved: StoredSession? = null

        override fun load(): StoredSession? = saved

        override fun save(session: StoredSession) {
            saved = session
        }

        override fun clear() {
            saved = null
        }
    }

    private val relay: String? = System.getenv("VESTA_RELAY_URL")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val vaults: MutableList<MemoryVault> = ArrayList()

    @After
    fun tearDown() {
        scope.cancel()
    }

    private fun device(): TodoRepository {
        val vault = MemoryVault().also { vaults += it }
        // Small Argon2 cost keeps the test quick; the app itself uses the SDK default (64 MiB).
        return TodoRepository(scope, vault, { InMemoryClientEventStore() }, backupOptions = IdentityBackupOptions(memoryKiB = 256, iterations = 1))
    }

    private suspend fun until(what: String, repo: TodoRepository, condition: (TodoUiState) -> Boolean) {
        try {
            withTimeout(20_000) {
                while (!condition(repo.state.value)) delay(50)
            }
        } catch (_: kotlinx.coroutines.TimeoutCancellationException) {
            fail("Timed out waiting for: $what\nstate = ${repo.state.value}")
        }
    }

    @Test
    fun shareApproveSyncAndSignInOnAnotherDevice() = runBlocking {
        assumeTrue("VESTA_RELAY_URL not set", relay != null)
        val url: String = relay!!
        val run: Long = System.nanoTime()
        val ownerName = "owner-$run"
        val guestName = "guest-$run"

        // 1. The owner signs up on a phone, makes a list and adds an item.
        val phone: TodoRepository = device()
        phone.signUp(url, ownerName, "correct horse")
        until("owner connected", phone) { it.connection == ConnectionState.CONNECTED }
        val listId: String = phone.createList("Groceries")
        phone.addItem(listId, "milk")
        until("owner sees the item", phone) { s -> s.details[listId]?.items?.map { it.title } == listOf("milk") }
        assertEquals("Groceries", phone.state.value.lists.single().title)

        // 2. A second account joins with the invite code and waits for approval.
        val guest: TodoRepository = device()
        guest.signUp(url, guestName, "battery staple")
        until("guest connected", guest) { it.connection == ConnectionState.CONNECTED }
        guest.joinWithCode(phone.inviteCode(listId))
        until("guest shows the list as pending", guest) { s -> s.lists.singleOrNull()?.title == "Groceries" }
        assertNull("not a member yet", guest.state.value.details[listId])

        // 3. The owner sees the request (carrying the guest's id and name) and approves it.
        until("owner sees the join request", phone) { s -> s.details[listId]?.requests?.isNotEmpty() == true }
        val request: JoinRequest = phone.state.value.details.getValue(listId).requests.single()
        assertEquals(guestName, request.requesterName)
        assertEquals(guest.state.value.session!!.clientId, request.requesterId)
        phone.approve(request)

        // 4. The guest becomes a member and reads the history.
        until("guest sees the list with its item", guest) { s -> s.details[listId]?.items?.map { it.title } == listOf("milk") }
        val guestView: ListDetail = guest.state.value.details.getValue(listId)
        assertTrue("the owner announced the guest as a member", guestView.members.any { it.name == guestName })
        until("request is cleared on the owner's side", phone) { s -> s.details[listId]?.requests?.isEmpty() == true }

        // 5. Both write; both see both.
        guest.addItem(listId, "eggs")
        until("owner sees the guest's item", phone) { s -> s.details[listId]?.items?.map { it.title }?.toSet() == setOf("milk", "eggs") }
        val milk = phone.state.value.details.getValue(listId).items.first { it.title == "milk" }
        phone.setDone(listId, milk.id, true)
        until("guest sees milk done", guest) { s -> s.details[listId]?.items?.first { it.title == "milk" }?.done == true }

        // 6. The same login on a tablet finds the same account, lists and items.
        val tablet: TodoRepository = device()
        tablet.signIn(url, ownerName, "correct horse")
        until("tablet shows the owner's list and items", tablet) { s -> s.details[listId]?.items?.size == 2 }
        assertEquals(phone.state.value.session!!.clientId, tablet.state.value.session!!.clientId)
        assertTrue(tablet.state.value.details.getValue(listId).isOwner)
        assertNotNull(vaults.last().saved)
    }

    @Test
    fun signIn_wrongPasswordOrDuplicateSignUp_areRefused() = runBlocking {
        assumeTrue("VESTA_RELAY_URL not set", relay != null)
        val url: String = relay!!
        val name = "solo-${System.nanoTime()}"
        val first: TodoRepository = device()
        first.signUp(url, name, "correct horse")

        try {
            device().signIn(url, name, "wrong password")
            fail("expected a refusal")
        } catch (e: TodoException) {
            assertTrue(e.message, e.message!!.contains("No account"))
        }
        try {
            device().signUp(url, name, "correct horse")
            fail("expected a refusal")
        } catch (e: TodoException) {
            assertTrue(e.message, e.message!!.contains("already exists"))
        }
        first.signOut()
        assertNull(first.state.value.session)
        assertNull(vaults.first().saved)
    }
}
