package io.github.jesperandersson89.timecapsule

import io.github.jesperandersson89.timecapsule.data.Account
import io.github.jesperandersson89.timecapsule.data.AccountVault
import io.github.jesperandersson89.timecapsule.data.CapsuleException
import io.github.jesperandersson89.timecapsule.data.CapsuleRepository
import io.github.jesperandersson89.timecapsule.data.CapsuleStatus
import io.github.jesperandersson89.timecapsule.data.CapsuleUiState
import io.github.jesperandersson89.timecapsule.data.CapsuleView
import io.github.jesperandersson89.timecapsule.data.Draft
import io.github.jesperandersson89.timecapsule.data.PendingSetup
import io.github.jesperandersson89.vesta.ConnectionState
import io.github.jesperandersson89.vesta.InMemoryClientEventStore
import java.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * The product against a real relay: three people set up, exchange cards, Anna seals a 2-of-3 capsule, Bo loses his
 * phone and restores from his recovery phrase before the date, then the clock passes the date and everyone opens it.
 * Skipped unless `VESTA_RELAY_URL` names a relay (open mode), e.g. a local one with `UseInMemoryStore=true`,
 * `Protocol__RequireSignedEvents=true` and `Protocol__RequireHelloProof=true`.
 */
class TimeCapsuleFlowTests {
    private class MemoryVault : AccountVault {
        var saved: Account? = null

        override fun load(): Account? = saved

        override fun save(account: Account) {
            saved = account
        }

        override fun clear() {
            saved = null
        }
    }

    private val relay: String? = System.getenv("VESTA_RELAY_URL")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Volatile
    private var now: Instant = Instant.now()

    @After
    fun tearDown() {
        scope.cancel()
    }

    private fun device(): CapsuleRepository =
        CapsuleRepository(scope, MemoryVault(), { InMemoryClientEventStore() }, clock = { now }, tickMs = 200)

    private suspend fun until(what: String, repo: CapsuleRepository, condition: (CapsuleUiState) -> Boolean) {
        try {
            withTimeout(20_000) {
                while (!condition(repo.state.value)) delay(50)
            }
        } catch (_: kotlinx.coroutines.TimeoutCancellationException) {
            fail("Timed out waiting for: $what\nstate = ${repo.state.value}")
        }
    }

    private fun CapsuleUiState.capsule(id: String): CapsuleView? = capsules.firstOrNull { it.id == id }

    private suspend fun setUp(name: String): Pair<CapsuleRepository, PendingSetup> {
        val repo: CapsuleRepository = device()
        val setup: PendingSetup = repo.beginSetup(name)
        repo.finishSetup(relay!!, setup)
        until("$name connected", repo) { it.me != null && it.connection == ConnectionState.CONNECTED }
        return repo to setup
    }

    @Test
    fun sealRestoreBeforeTheDateAndOpenTogether() = runBlocking {
        assumeTrue("VESTA_RELAY_URL not set", relay != null)
        val url: String = relay!!
        val (anna: CapsuleRepository, annaSetup: PendingSetup) = setUp("Anna")
        val (bo: CapsuleRepository, boSetup: PendingSetup) = setUp("Bo")
        val (cleo: CapsuleRepository, _) = setUp("Cleo")

        // 1. Anna adds Bo and Cleo from their cards; both verify against their device groups.
        anna.addContact(bo.state.value.card!!)
        anna.addContact(cleo.state.value.card!!)
        until("Anna's contacts are verified", anna) { s -> s.contacts.size == 2 && s.contacts.all { it.verified == true } }

        // 2. A capsule for all three, opening in two minutes; any two of them open it.
        val openAt: Instant = now.plusSeconds(120)
        val ids: List<String> = anna.state.value.contacts.map { it.person.groupId }
        try {
            anna.sendCapsule(Draft("Alone", "x", now.plusSeconds(120), ids.take(1), includeMe = false, threshold = 1))
            fail("a single other recipient could open it alone")
        } catch (_: CapsuleException) {
        }
        val id: String = anna.sendCapsule(Draft("For later", "Hello from the past", openAt, ids, includeMe = true, threshold = 2))
        for ((who: String, repo: CapsuleRepository) in listOf("Anna" to anna, "Bo" to bo, "Cleo" to cleo)) {
            until("$who sees the sealed capsule", repo) { it.capsule(id)?.status == CapsuleStatus.SEALED }
        }
        assertEquals("For later", cleo.state.value.capsule(id)!!.title)
        assertEquals(null, cleo.state.value.capsule(id)!!.text)

        // 3. Bo loses his phone. A new phone with his recovery phrase finds the capsule again in his mailbox.
        bo.forgetThisPhone()
        val bo2: CapsuleRepository = device()
        bo2.restore(url, boSetup.words.joinToString(" "), "Bo")
        until("Bo's new phone sees the capsule", bo2) { it.capsule(id)?.status == CapsuleStatus.SEALED }
        try {
            device().restore(url, boSetup.words.reversed().joinToString(" "), "Bo")
            fail("a wrong phrase must be refused")
        } catch (_: CapsuleException) {
        }

        // Anna, the author, also replaces her phone: her capsule (signed by the old phone) and her contacts survive.
        anna.forgetThisPhone()
        val anna2: CapsuleRepository = device()
        anna2.restore(url, annaSetup.words.joinToString(" "), "Anna")
        until("Anna's new phone sees her capsule and contacts", anna2) { s ->
            s.capsule(id)?.status == CapsuleStatus.SEALED && s.contacts.size == 2 && s.contacts.all { it.verified == true }
        }
        until("Cleo still sees Anna's capsule after Anna's restore", cleo) { it.capsule(id)?.authorKnown == false && it.capsule(id)?.status == CapsuleStatus.SEALED }

        // 4. The date passes: every app releases its share to the others, and the capsule opens everywhere.
        now = openAt.plusSeconds(1)
        for ((who: String, repo: CapsuleRepository) in listOf("Anna" to anna2, "Bo" to bo2, "Cleo" to cleo)) {
            until("$who opens it", repo) { it.capsule(id)?.text == "Hello from the past" }
        }
        val annaView: CapsuleView = anna2.state.value.capsule(id)!!
        assertEquals(CapsuleStatus.OPEN, annaView.status)
        assertTrue("Anna's own capsule is from her", annaView.authorKnown)
        until("Anna sees that all three released", anna2) { s -> s.capsule(id)?.releasedBy?.size == 3 }
        assertTrue(cleo.state.value.capsule(id)!!.writtenAt.isNotEmpty())
    }
}
