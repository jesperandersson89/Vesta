package io.github.jesperandersson89.vesta

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Talks to a real Vesta relay. Skipped unless `VESTA_RELAY_URL` names one, e.g. a local relay started with
 * `UseInMemoryStore=true`, `Protocol__RequireSignedEvents=true` and `Protocol__RequireHelloProof=true`:
 * `$env:VESTA_RELAY_URL = "ws://127.0.0.1:5150/ws"`.
 */
class RelayInteropTests {
    private val relayUrl: String? = System.getenv("VESTA_RELAY_URL")

    private fun connection(identity: VestaIdentity, channel: String): VestaConnection = VestaConnection(
        VestaConnectionOptions(channels = listOf(channel), serverUrl = relayUrl, identity = identity, autoReconnect = false),
    )

    @Test
    fun publish_signedEventAcrossTwoClients_isAckedSequencedAndVerifiable() = runBlocking {
        assumeTrue("VESTA_RELAY_URL not set", relayUrl != null)
        val channel = "interop-android/room-${System.nanoTime()}"
        val alice: VestaIdentity = VestaIdentity.generate()
        val bob: VestaIdentity = VestaIdentity.generate()
        val aliceConnection: VestaConnection = connection(alice, channel)
        val bobConnection: VestaConnection = connection(bob, channel)
        try {
            for (connection: VestaConnection in listOf(aliceConnection, bobConnection)) {
                val welcome = async(start = CoroutineStart.UNDISPATCHED) { connection.connected.first() }
                connection.connect()
                withTimeout(10_000) { welcome.await() }
            }
            val received = async(start = CoroutineStart.UNDISPATCHED) { bobConnection.events.first() }
            val ack = async(start = CoroutineStart.UNDISPATCHED) { aliceConnection.acks.first() }
            delay(200)

            val payload = JsonObject(mapOf("text" to JsonPrimitive("hello from Kotlin"), "n" to JsonPrimitive(1.5)))
            val event: VestaEvent = createEvent(channel, alice, "interop.message", payload)
            aliceConnection.publish(event)

            assertEquals(event.id, withTimeout(10_000) { ack.await() }.eventId)
            val message: EventMessage = withTimeout(10_000) { received.await() }
            assertEquals(1L, message.sequence)
            assertEquals(alice.clientId, message.event.clientId)
            assertTrue("relay-delivered event must verify", Signing.verifyEvent(message.event, alice.publicKey))
            assertEquals("hello from Kotlin", (message.event.payload as JsonObject).getValue("text").jsonPrimitive.content)

            val history: List<SequencedEvent> = bobConnection.fetchAll(channel)
            assertEquals(listOf(event.id), history.map { it.event.id })
        } finally {
            aliceConnection.dispose()
            bobConnection.dispose()
        }
    }

    @Test
    fun encryptedChannel_createJoinPublish_memberReadsPlaintextAndRelayHoldsOnlyCiphertext() = runBlocking {
        assumeTrue("VESTA_RELAY_URL not set", relayUrl != null)
        val channel = "interop-android/enc-${System.nanoTime()}"
        val alice: VestaIdentity = VestaIdentity.generate()
        val bob: VestaIdentity = VestaIdentity.generate()
        val aliceConnection: VestaConnection = connection(alice, "interop-android/none-a")
        val bobConnection: VestaConnection = connection(bob, "interop-android/none-b")
        try {
            for (connection: VestaConnection in listOf(aliceConnection, bobConnection)) {
                val welcome = async(start = CoroutineStart.UNDISPATCHED) { connection.connected.first() }
                connection.connect()
                withTimeout(10_000) { welcome.await() }
            }
            val aliceChannel: EncryptedChannel = aliceConnection.createEncryptedChannel(channel)
            aliceConnection.grantAccess(channel, bob.clientId)
            delay(500)
            val bobChannel: EncryptedChannel =
                bobConnection.openEncryptedChannel(channel, EncryptedChannelOptions(adminPublicKeys = listOf(alice.publicKey)))
            bobChannel.waitForKey(15_000)

            val received = async(start = CoroutineStart.UNDISPATCHED) { bobChannel.events.first() }
            delay(200)
            aliceChannel.publish("interop.secret", JsonObject(mapOf("text" to JsonPrimitive("for members only"))))
            val decrypted: DecryptedEvent = withTimeout(10_000) { received.await() }
            assertEquals("for members only", (decrypted.event.event.payload as JsonObject).getValue("text").jsonPrimitive.content)

            val stored: List<SequencedEvent> = bobConnection.fetchAll(channel)
            val sealedAppEvent: SequencedEvent = stored.first { it.event.eventType == "interop.secret" }
            assertTrue("the relay must only hold the envelope", ChannelCrypto.isEnvelope(sealedAppEvent.event.payload))
            aliceChannel.close()
            bobChannel.close()
        } finally {
            aliceConnection.dispose()
            bobConnection.dispose()
        }
    }

    @Test
    fun publish_unsignedEvent_isRejectedByStrictRelay() = runBlocking {
        assumeTrue("VESTA_RELAY_URL not set", relayUrl != null)
        val channel = "interop-android/strict-${System.nanoTime()}"
        val identity: VestaIdentity = VestaIdentity.generate()
        val connection: VestaConnection = connection(identity, channel)
        try {
            val welcome = async(start = CoroutineStart.UNDISPATCHED) { connection.connected.first() }
            connection.connect()
            withTimeout(10_000) { welcome.await() }
            val error = async(start = CoroutineStart.UNDISPATCHED) { connection.errors.first() }
            delay(200)
            connection.publish(createUnsignedEvent(channel, identity.clientId, "interop.message"))
            assertEquals("SIGNATURE_REQUIRED", withTimeout(10_000) { error.await() }.code)
        } finally {
            connection.dispose()
        }
    }
}
