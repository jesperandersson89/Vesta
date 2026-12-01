package io.github.jesperandersson89.vesta

import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RecoverIdentityTests {
    private val cheap = IdentityBackupOptions(memoryKiB = 256, iterations = 1)

    private fun options(factory: FakeSocketFactory): VestaConnectionOptions =
        VestaConnectionOptions(channels = emptyList(), serverUrl = "wss://relay.test/ws", socketFactory = factory, autoReconnect = false)

    private fun batch(channelId: String, vararg events: SequencedEvent): String =
        """{"type":"EVENTS_BATCH","channelId":"$channelId","events":[${events.joinToString(",") { Protocol.sequencedToJson(it).toString() }}]}"""

    /** Plays the relay: welcomes the throwaway connection, then answers each FETCH page from [stored]. */
    private suspend fun serve(factory: FakeSocketFactory, channelId: String, stored: List<SequencedEvent>) {
        val socket: FakeSocket = factory.socket()
        socket.open()
        waitUntil(what = "HELLO") { socket.sentOfType("HELLO").isNotEmpty() }
        socket.receive(welcome())
        var answered = 0
        while (true) {
            waitUntil(what = "FETCH #${answered + 1}") { socket.sentOfType("FETCH").size > answered }
            val from: Long = socket.sentOfType("FETCH")[answered].getValue("fromSequence").jsonPrimitive.content.toLong()
            socket.receive(batch(channelId, *stored.filter { it.sequence >= from }.toTypedArray()))
            answered++
            if (stored.none { it.sequence >= from }) return
        }
    }

    @Test
    fun recoverIdentity_backupExists_returnsTheOriginalIdentity() = runBlocking {
        val original: VestaIdentity = VestaIdentity.generate()
        val backup: RelayBackup = RelayBackup.derive("game", "alice", "pw", cheap)
        val stored: SequencedEvent = SequencedEvent(backup.createEvent(original), 1, "2026-01-01T00:00:00Z")
        val factory = FakeSocketFactory()

        val recovered = async { recoverIdentity("alice", "pw", options(factory), appId = "game", backupOptions = cheap) }
        withTimeout(15_000) { serve(factory, backup.channelId, listOf(stored)) }

        assertEquals(original, withTimeout(15_000) { recovered.await() })
    }

    @Test
    fun recoverIdentity_wrongPassword_returnsNullLikeAnUnknownUser() = runBlocking {
        val original: VestaIdentity = VestaIdentity.generate()
        val stored: RelayBackup = RelayBackup.derive("game", "alice", "right", cheap)
        val attempt: RelayBackup = RelayBackup.derive("game", "alice", "wrong", cheap)
        val factory = FakeSocketFactory()

        val recovered = async { recoverIdentity("alice", "wrong", options(factory), appId = "game", backupOptions = cheap) }
        // The wrong password derives another channel, so the relay has nothing there.
        withTimeout(15_000) { serve(factory, attempt.channelId, emptyList()) }

        assertNull(withTimeout(15_000) { recovered.await() })
        assertTrue(stored.channelId != attempt.channelId)
        assertNotNull(original)
    }

    @Test
    fun recoverIdentity_relayUnreachable_throwsWithTheReason() = runBlocking<Unit> {
        val factory = FakeSocketFactory()
        val recovered = async { runCatching { recoverIdentity("alice", "pw", options(factory), appId = "game", backupOptions = cheap) } }
        factory.socket().fail("connection refused")
        val error: Throwable? = withTimeout(15_000) { recovered.await() }.exceptionOrNull()
        assertTrue(error is VestaException)
        assertTrue(error!!.message!!.contains("connection refused"))
    }
}
