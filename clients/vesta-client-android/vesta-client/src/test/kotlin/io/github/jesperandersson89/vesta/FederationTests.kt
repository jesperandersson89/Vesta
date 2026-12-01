package io.github.jesperandersson89.vesta

import java.time.Instant
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class FederationTests {
    private val owner: VestaIdentity = VestaIdentity.generate()
    private val config: VestaAppConfig = VestaAppConfig("chess", owner.publicKeyB64, emptyList())
    private val ownerClientId: String = owner.clientId
    private val server: MockWebServer = MockWebServer()
    private val bodies: MutableMap<String, String> = mutableMapOf()
    private val statuses: MutableMap<String, Int> = mutableMapOf()
    private val requestedPaths: MutableList<String> = mutableListOf()

    @Before
    fun startServer() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path: String = request.url.encodedPath
                synchronized(requestedPaths) { requestedPaths.add(path) }
                return MockResponse.Builder().code(statuses[path] ?: 200).body(bodies[path] ?: "[]").build()
            }
        }
        server.start()
    }

    @After
    fun stopServer() {
        server.close()
    }

    private fun base(): String = server.url("/").toString().trimEnd('/')

    private fun makeDescriptor(
        apps: List<DiscoverableApp> = emptyList(),
        issuedAt: String = Instant.now().toString(),
        urls: List<String> = listOf("wss://relay-a.example/ws"),
        acceptsUnregisteredApps: Boolean? = null,
    ): ServerDescriptor = ServerDescriptor("", urls, apps, issuedAt, 300, acceptsUnregisteredApps)

    private fun serve(path: String, vararg descriptors: ServerDescriptor) {
        bodies[path] = JsonArray(descriptors.map { it.toJson() }).toString()
    }

    private fun hostsChess(): List<DiscoverableApp> = listOf(DiscoverableApp("chess", ownerClientId))

    // sign / verify

    @Test
    fun verifyDescriptor_validSelfSignature_verifies() {
        assertTrue(verifyDescriptor(signDescriptor(makeDescriptor(), VestaIdentity.generate())))
    }

    @Test
    fun verifyDescriptor_tamperedUrls_returnsFalse() {
        val signed: ServerDescriptor = signDescriptor(makeDescriptor(), VestaIdentity.generate())

        assertFalse(verifyDescriptor(signed.copy(urls = listOf("wss://evil.example/ws"))))
    }

    @Test
    fun verifyDescriptor_signatureFromDifferentKey_returnsFalse() {
        val signed: ServerDescriptor = signDescriptor(makeDescriptor(), VestaIdentity.generate())

        assertFalse(verifyDescriptor(signed.copy(relayPublicKey = VestaIdentity.generate().publicKeyB64)))
    }

    @Test
    fun verifyDescriptor_unsignedOrMalformed_returnsFalse() {
        val signed: ServerDescriptor = signDescriptor(makeDescriptor(), VestaIdentity.generate())

        assertFalse(verifyDescriptor(signed.copy(signature = null)))
        assertFalse(verifyDescriptor(signed.copy(signature = "***")))
        assertFalse(verifyDescriptor(signed.copy(issuedAt = "yesterday")))
    }

    @Test
    fun buildDescriptorSigningInput_withAndWithoutOpenFlag_matchesCanonicalJcsBytes() {
        val descriptor: ServerDescriptor = ServerDescriptor(
            "KEY", listOf("wss://a/ws", "wss://b/ws"), listOf(DiscoverableApp("chess", "cid")), "2026-01-01T00:00:00.5Z", 300,
        )

        assertEquals(
            """{"apps":[{"appId":"chess","ownerClientId":"cid"}],"issuedAt":"2026-01-01T00:00:00Z","relayPublicKey":"KEY",""" +
                """"ttlSeconds":300,"urls":["wss://a/ws","wss://b/ws"]}""",
            buildDescriptorSigningInput(descriptor).toString(Charsets.UTF_8),
        )
        assertEquals(
            """{"acceptsUnregisteredApps":true,"apps":[{"appId":"chess","ownerClientId":"cid"}],"issuedAt":"2026-01-01T00:00:00Z",""" +
                """"relayPublicKey":"KEY","ttlSeconds":300,"urls":["wss://a/ws","wss://b/ws"]}""",
            buildDescriptorSigningInput(descriptor.copy(acceptsUnregisteredApps = true)).toString(Charsets.UTF_8),
        )
    }

    @Test
    fun signDescriptor_otherRelayKeyDeclared_throws() {
        val descriptor: ServerDescriptor = makeDescriptor().copy(relayPublicKey = VestaIdentity.generate().publicKeyB64)

        val failure: Result<ServerDescriptor> = runCatching { signDescriptor(descriptor, VestaIdentity.generate()) }

        assertTrue(failure.exceptionOrNull() is IllegalArgumentException)
    }

    @Test
    fun isDescriptorExpired_afterTtl_isTrueAndBeforeIsFalse() {
        val descriptor: ServerDescriptor = makeDescriptor(issuedAt = "2020-01-01T00:00:00Z")

        assertTrue(isDescriptorExpired(descriptor, Instant.parse("2020-01-01T00:10:00Z").toEpochMilli()))
        assertFalse(isDescriptorExpired(descriptor, Instant.parse("2020-01-01T00:00:01Z").toEpochMilli()))
    }

    @Test
    fun descriptorToJsonFromJson_signedDescriptor_roundTripsAndStillVerifies() {
        val signed: ServerDescriptor = signDescriptor(makeDescriptor(hostsChess(), acceptsUnregisteredApps = true), VestaIdentity.generate())

        val parsed: ServerDescriptor? = ServerDescriptor.fromJson(signed.toJson())

        assertEquals(signed, parsed)
        assertTrue(verifyDescriptor(parsed!!))
    }

    // FederationClient

    @Test
    fun discoverRelaysForApp_mixedDescriptors_keepsOnlyVerifiedOwnerMatchingRelays() = runBlocking {
        val relay: VestaIdentity = VestaIdentity.generate()
        val spoofer: VestaIdentity = VestaIdentity.generate()
        val genuine: ServerDescriptor = signDescriptor(makeDescriptor(hostsChess()), relay)
        val spoofed: ServerDescriptor =
            signDescriptor(makeDescriptor(listOf(DiscoverableApp("chess", spoofer.clientId))), spoofer)
        val unsigned: ServerDescriptor = makeDescriptor(hostsChess()).copy(relayPublicKey = relay.publicKeyB64)
        serve("/federation/apps/chess", genuine, spoofed, unsigned)

        val discovered: List<DiscoveredRelay> = FederationClient(config).discoverRelaysForApp(base())

        assertEquals(1, discovered.size)
        assertEquals(relay.publicKeyB64, discovered[0].relayPublicKey)
        assertTrue(discovered[0].hostsRequestedApp)
        assertEquals(listOf("/federation/apps/chess"), requestedPaths)
    }

    @Test
    fun listAllRelays_hostingAndNonHostingRelays_areFlagged() = runBlocking {
        val hostingRelay: VestaIdentity = VestaIdentity.generate()
        val otherRelay: VestaIdentity = VestaIdentity.generate()
        serve(
            "/federation/peers",
            signDescriptor(makeDescriptor(hostsChess(), acceptsUnregisteredApps = true), hostingRelay),
            signDescriptor(makeDescriptor(), otherRelay),
        )

        val all: List<DiscoveredRelay> = FederationClient(config).listAllRelays(base())

        assertEquals(2, all.size)
        val hosting: DiscoveredRelay = all.single { it.relayPublicKey == hostingRelay.publicKeyB64 }
        val other: DiscoveredRelay = all.single { it.relayPublicKey == otherRelay.publicKeyB64 }
        assertTrue(hosting.hostsRequestedApp)
        assertEquals(true, hosting.acceptsUnregisteredApps)
        assertFalse(other.hostsRequestedApp)
        assertNull(other.acceptsUnregisteredApps)
    }

    @Test
    fun listAllRelays_severalRelays_areOrderedNewestFirst() = runBlocking {
        val older: ServerDescriptor = signDescriptor(makeDescriptor(issuedAt = Instant.now().minusSeconds(60).toString()), VestaIdentity.generate())
        val newer: ServerDescriptor = signDescriptor(makeDescriptor(issuedAt = Instant.now().minusSeconds(5).toString()), VestaIdentity.generate())
        serve("/federation/peers", older, newer)

        val all: List<DiscoveredRelay> = FederationClient(config).listAllRelays(base())

        assertEquals(listOf(newer.relayPublicKey, older.relayPublicKey), all.map { it.relayPublicKey })
    }

    @Test
    fun listAllRelays_expiredDescriptor_isDropped() = runBlocking {
        serve("/federation/peers", signDescriptor(makeDescriptor(issuedAt = "2020-01-01T00:00:00Z"), VestaIdentity.generate()))

        assertEquals(emptyList<DiscoveredRelay>(), FederationClient(config).listAllRelays(base()))
        val later: Long = Instant.parse("2020-01-01T00:01:00Z").toEpochMilli()
        assertEquals(1, FederationClient(config, now = { later }).listAllRelays(base()).size)
    }

    @Test
    fun discoverRelaysForApp_serverErrorOrGarbageBody_yieldsNothing() = runBlocking {
        statuses["/federation/apps/chess"] = 500
        bodies["/federation/peers"] = "{ not json"
        bodies["/federation/apps/chess"] = "[]"
        val client: FederationClient = FederationClient(config)

        assertEquals(emptyList<DiscoveredRelay>(), client.discoverRelaysForApp(base()))
        assertEquals(emptyList<DiscoveredRelay>(), client.listAllRelays(base()))
        bodies["/federation/peers"] = """{"not":"an array"}"""
        assertEquals(emptyList<DiscoveredRelay>(), client.listAllRelays(base()))
    }

    @Test
    fun discoverRelaysForApp_malformedEntriesAmongValidOnes_areSkipped() = runBlocking {
        val genuine: ServerDescriptor = signDescriptor(makeDescriptor(hostsChess()), VestaIdentity.generate())
        bodies["/federation/apps/chess"] = """[42,{"urls":"nope"},${genuine.toJson()}]"""

        assertEquals(1, FederationClient(config).discoverRelaysForApp(base()).size)
    }

    @Test
    fun discoverRelaysForApp_unreachableRelayOrBadBaseUrl_yieldsNothing() = runBlocking {
        val client: FederationClient = FederationClient(config)
        val deadBase: String = base()
        server.close()

        assertEquals(emptyList<DiscoveredRelay>(), client.discoverRelaysForApp(deadBase))
        assertEquals(emptyList<DiscoveredRelay>(), client.discoverRelaysForApp("not a url"))
    }

    @Test
    fun toFederationBaseUrl_wsAndWss_mapToHttpAndStripPath() {
        assertEquals("http://relay.example:8080/", FederationClient.toFederationBaseUrl("ws://relay.example:8080/ws"))
        assertEquals("https://relay.example/", FederationClient.toFederationBaseUrl("wss://relay.example/ws"))
        assertEquals("https://relay.example/", FederationClient.toFederationBaseUrl("wss://Relay.Example:443/ws?x=1#f"))
        assertEquals("http://relay.example/", FederationClient.toFederationBaseUrl("http://relay.example"))
        assertNull(FederationClient.toFederationBaseUrl("not a url"))
        assertNull(FederationClient.toFederationBaseUrl("ftp://relay.example/"))
        assertNull(FederationClient.toFederationBaseUrl("wss://"))
    }
}
