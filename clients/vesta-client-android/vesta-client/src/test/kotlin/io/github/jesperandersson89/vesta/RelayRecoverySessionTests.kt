package io.github.jesperandersson89.vesta

import java.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlinx.serialization.json.JsonArray
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class RelayRecoverySessionTests {
    private val deadRelay: String = "wss://dead.example/ws"
    private val owner: VestaIdentity = VestaIdentity.generate()
    private val config: VestaAppConfig = VestaAppConfig("chess", owner.publicKeyB64, listOf(deadRelay))
    private val server: MockWebServer = MockWebServer()
    private val served: MutableMap<String, String> = mutableMapOf()
    private val requestedPaths: MutableList<String> = mutableListOf()

    @Before
    fun startServer() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path: String = request.url.encodedPath
                synchronized(requestedPaths) { requestedPaths.add(path) }
                return MockResponse.Builder().body(served[path] ?: "[]").build()
            }
        }
        server.start()
    }

    @After
    fun stopServer() {
        server.close()
    }

    private class FakeHost(override val relayDirectory: RelayDirectory?, var connectSucceeds: Boolean = true) : RelayRecoveryHost {
        private val listeners: MutableList<RelayRecoveryListener> = mutableListOf()
        val adopted: MutableList<String> = mutableListOf()
        val overrides: MutableList<RelayOverride> = mutableListOf()
        var adoptFailure: Throwable? = null
        var clearConnects: Boolean = true
        var adoptGate: CompletableDeferred<Unit>? = null
        override var relays: List<String> = listOf("wss://dead.example/ws")
        override val activeRelay: String? = null
        override var autoReconnect: Boolean = true

        override fun addRecoveryListener(listener: RelayRecoveryListener) {
            listeners.add(listener)
        }

        override fun removeRecoveryListener(listener: RelayRecoveryListener) {
            listeners.remove(listener)
        }

        val listenerCount: Int get() = listeners.size

        fun emitDisconnected(reason: String) = listeners.toList().forEach { it.onDisconnected(reason) }

        fun emitReconnected() = listeners.toList().forEach { it.onReconnected() }

        fun emitExhausted(info: RelaysExhaustedInfo) = listeners.toList().forEach { it.onRelaysExhausted(info) }

        override suspend fun reconnect(): Boolean = connectSucceeds

        override suspend fun adoptRelay(override: RelayOverride): RelayAdoptResult {
            adoptFailure?.let { throw it }
            adoptGate?.await()
            adopted.add(override.relay)
            overrides.add(override)
            return if (connectSucceeds) RelayAdoptResult(true, null) else RelayAdoptResult(false, "refused")
        }

        override suspend fun clearRelayOverride(): Boolean = clearConnects
    }

    private fun exhausted(): RelaysExhaustedInfo =
        RelaysExhaustedInfo(listOf(RelayAttempt(deadRelay, "connection refused")), passes = 3)

    private fun descriptor(url: String, hostsApp: Boolean): ServerDescriptor = signDescriptor(
        ServerDescriptor(
            "",
            listOf(url),
            if (hostsApp) listOf(DiscoverableApp("chess", owner.clientId)) else emptyList(),
            Instant.now().toString(),
            300,
        ),
        VestaIdentity.generate(),
    )

    private fun serve(vararg descriptors: ServerDescriptor) {
        val body: String = JsonArray(descriptors.map { it.toJson() }).toString()
        served["/federation/apps/chess"] = body
        served["/federation/peers"] = body
    }

    private fun setup(
        peerCache: PeerCacheStore? = null,
        connectSucceeds: Boolean = true,
        federation: FederationClient = FederationClient(config),
    ): Pair<FakeHost, RelayRecoverySession> {
        val directory: RelayDirectory = RelayDirectory(config, InMemoryRelayOverrideStore(), null, peerCache)
        val host: FakeHost = FakeHost(directory, connectSucceeds)
        return host to RelayRecoverySession(host, federation)
    }

    private fun liveServerConfig(): VestaAppConfig = config.copy(discoverySeeds = listOf("ws://${server.hostName}:${server.port}/ws"))

    private fun setupLive(
        peerCache: PeerCacheStore? = null,
        vararg descriptors: ServerDescriptor,
    ): Pair<FakeHost, RelayRecoverySession> {
        serve(*descriptors)
        val directory: RelayDirectory = RelayDirectory(liveServerConfig(), InMemoryRelayOverrideStore(), null, peerCache)
        val host: FakeHost = FakeHost(directory)
        return host to RelayRecoverySession(host, FederationClient(liveServerConfig()))
    }

    @Test
    fun constructor_hostWithoutDirectory_throws() {
        assertThrows(IllegalArgumentException::class.java) { RelayRecoverySession(FakeHost(null)) }
    }

    @Test
    fun session_exhaustionSignal_movesToExhaustedWithAttempts() {
        val (host: FakeHost, session: RelayRecoverySession) = setup()

        host.emitDisconnected("lost")
        assertEquals(RelayRecoveryPhase.DEGRADED, session.snapshot.phase)

        host.emitExhausted(exhausted())
        assertEquals(RelayRecoveryPhase.EXHAUSTED, session.snapshot.phase)
        assertEquals("connection refused", session.snapshot.triedRelays[0].reason)
        assertEquals(3, session.snapshot.failedPasses)
        assertTrue(session.snapshot.backgroundRetrying)
    }

    @Test
    fun session_initialState_isHealthyAndNotRetrying() {
        val (_: FakeHost, session: RelayRecoverySession) = setup()

        assertEquals(RelayRecoveryPhase.HEALTHY, session.state.value.phase)
        assertFalse(session.snapshot.backgroundRetrying)
        assertEquals("chess", session.appId)
    }

    @Test
    fun session_disconnectWhileExhausted_keepsThePrompt() {
        val (host: FakeHost, session: RelayRecoverySession) = setup()
        host.emitExhausted(exhausted())

        host.emitDisconnected("again")

        assertEquals(RelayRecoveryPhase.EXHAUSTED, session.snapshot.phase)
    }

    @Test
    fun reportExhausted_withoutPriorOutage_opensThePrompt() {
        val (_: FakeHost, session: RelayRecoverySession) = setup()

        session.reportExhausted(exhausted())

        assertEquals(RelayRecoveryPhase.EXHAUSTED, session.snapshot.phase)
        assertEquals("connection refused", session.snapshot.triedRelays[0].reason)
    }

    @Test
    fun discover_appHostingRelaysSortFirstAndNothingIsAdopted() = runBlocking {
        val (host: FakeHost, session: RelayRecoverySession) = setupLive(
            null,
            descriptor("wss://other.example/ws", false),
            descriptor("wss://hosts.example/ws", true),
        )

        host.emitExhausted(exhausted())
        session.discover()

        assertEquals(RelayRecoveryPhase.CHOICES, session.snapshot.phase)
        assertEquals("wss://hosts.example/ws", session.snapshot.choices[0].url)
        assertTrue(session.snapshot.choices[0].hostsRequestedApp)
        assertFalse(session.snapshot.choices[0].fromCache)
        assertTrue(session.snapshot.choices.any { !it.hostsRequestedApp })
        assertEquals(0, host.adopted.size)
    }

    @Test
    fun discover_failedRelaysAreNotOffered() = runBlocking {
        val (host: FakeHost, session: RelayRecoverySession) = setupLive(
            null,
            descriptor(deadRelay, true),
            descriptor("wss://fresh.example/ws", true),
        )

        host.emitExhausted(exhausted())
        session.discover()

        assertEquals(listOf("wss://fresh.example/ws"), session.snapshot.choices.map { it.url })
    }

    @Test
    fun discover_nothingReachable_reportsNothingFound() = runBlocking {
        val (host: FakeHost, session: RelayRecoverySession) = setupLive()
        host.emitExhausted(exhausted())

        session.discover()

        assertEquals(RelayRecoveryPhase.NOTHING_FOUND, session.snapshot.phase)
        assertTrue(session.snapshot.choices.isEmpty())
        assertEquals(2, requestedPaths.size)
    }

    @Test
    fun discover_persistedPeerCache_isOfferedAsFromCache() = runBlocking {
        val peerCache: InMemoryPeerCacheStore = InMemoryPeerCacheStore()
        peerCache.save(listOf(DiscoveredRelay("k", listOf("wss://remembered.example/ws"), true, Instant.now().toString())))
        val (host: FakeHost, session: RelayRecoverySession) = setup(peerCache)

        host.emitExhausted(exhausted())
        session.discover()

        assertEquals(1, session.snapshot.choices.size)
        assertTrue(session.snapshot.choices[0].fromCache)
        assertEquals("wss://remembered.example/ws", session.snapshot.choices[0].url)
    }

    @Test
    fun discover_liveResultOverridesCacheEntryForTheSameUrl() = runBlocking {
        val peerCache: InMemoryPeerCacheStore = InMemoryPeerCacheStore()
        peerCache.save(listOf(DiscoveredRelay("k", listOf("wss://both.example/ws"), false, Instant.now().toString())))
        val (host: FakeHost, session: RelayRecoverySession) = setupLive(peerCache, descriptor("wss://both.example/ws", true))

        host.emitExhausted(exhausted())
        session.discover()

        val choice: RelayChoice = session.snapshot.choices.single()
        assertFalse(choice.fromCache)
        assertTrue(choice.hostsRequestedApp)
    }

    @Test
    fun discover_queriesSeedsRelaysAndDefaultsOncePerBase() = runBlocking {
        val (host: FakeHost, session: RelayRecoverySession) = setupLive(null, descriptor("wss://x.example/ws", true))
        host.relays = listOf("ws://${server.hostName}:${server.port}/other")

        session.discover()

        assertEquals(setOf("/federation/apps/chess", "/federation/peers"), requestedPaths.toSet())
        assertEquals(2, requestedPaths.size)
    }

    @Test
    fun adopt_success_returnsToHealthy() = runBlocking {
        val (host: FakeHost, session: RelayRecoverySession) = setup()
        host.emitExhausted(exhausted())

        session.adopt(RelayChoice("wss://new.example/ws", "k", hostsRequestedApp = true, fromCache = false))

        assertEquals(RelayRecoveryPhase.HEALTHY, session.snapshot.phase)
        assertEquals(listOf("wss://new.example/ws"), host.adopted)
        assertFalse(session.snapshot.backgroundRetrying)
    }

    @Test
    fun adopt_whileConnecting_publishesAdoptingPhaseThroughTheStateFlow() = runBlocking {
        val (host: FakeHost, session: RelayRecoverySession) = setup()
        val gate: CompletableDeferred<Unit> = CompletableDeferred()
        host.adoptGate = gate
        host.emitExhausted(exhausted())

        val adopting = launch { session.adopt(RelayChoice("wss://new.example/ws", null, hostsRequestedApp = false, fromCache = false)) }
        while (session.state.value.phase != RelayRecoveryPhase.ADOPTING) yield()

        assertEquals("wss://new.example/ws", session.state.value.adopting)
        assertFalse(session.state.value.backgroundRetrying)
        gate.complete(Unit)
        adopting.join()
        assertEquals(RelayRecoveryPhase.HEALTHY, session.state.value.phase)
        assertNull(session.state.value.adopting)
    }

    @Test
    fun useManual_failure_reportsFailedAndKeepsRetrying() = runBlocking {
        val (host: FakeHost, session: RelayRecoverySession) = setup(connectSucceeds = false)
        host.emitExhausted(exhausted())

        session.useManual("https://typed.example")

        assertEquals(RelayRecoveryPhase.FAILED, session.snapshot.phase)
        assertEquals(listOf("wss://typed.example/"), host.adopted)
        assertEquals("refused", session.snapshot.failureReason)
        assertEquals("wss://typed.example/", session.snapshot.failedRelay)
        assertEquals(RelayAdoptOptions(null, false), session.snapshot.failedOptions)
        assertNull(session.snapshot.adopting)
        assertTrue(session.snapshot.backgroundRetrying)
    }

    @Test
    fun useManual_invalidUrl_failsWithoutAdopting() = runBlocking {
        val (host: FakeHost, session: RelayRecoverySession) = setup()

        session.useManual("ftp://nope.example")

        assertEquals(RelayRecoveryPhase.FAILED, session.snapshot.phase)
        assertNotNull(session.snapshot.failureReason)
        assertEquals(0, host.adopted.size)
    }

    @Test
    fun adopt_hostThrows_failsWithTheExceptionMessage() = runBlocking {
        val (host: FakeHost, session: RelayRecoverySession) = setup()
        host.adoptFailure = IllegalStateException("boom")

        session.useManual("wss://x.example/ws")

        assertEquals(RelayRecoveryPhase.FAILED, session.snapshot.phase)
        assertEquals("boom", session.snapshot.failureReason)
    }

    @Test
    fun dismiss_exhaustedPrompt_hidesItButKeepsRetrying() {
        val (host: FakeHost, session: RelayRecoverySession) = setup()
        host.emitExhausted(exhausted())

        session.dismiss()

        assertEquals(RelayRecoveryPhase.DEGRADED, session.snapshot.phase)
        assertTrue(session.snapshot.backgroundRetrying)
        assertTrue(session.snapshot.choices.isEmpty())
    }

    @Test
    fun session_backgroundReconnect_returnsToHealthy() {
        val (host: FakeHost, session: RelayRecoverySession) = setup()
        host.emitExhausted(exhausted())

        host.emitReconnected()

        assertEquals(RelayRecoveryPhase.HEALTHY, session.snapshot.phase)
        assertFalse(session.snapshot.backgroundRetrying)
    }

    @Test
    fun session_autoReconnectOff_neverReportsBackgroundRetrying() {
        val (host: FakeHost, session: RelayRecoverySession) = setup()
        host.autoReconnect = false

        host.emitExhausted(exhausted())

        assertFalse(session.snapshot.backgroundRetrying)
    }

    @Test
    fun adopt_namespaceAndRegistration_areForwardedToTheHost() = runBlocking {
        val (host: FakeHost, session: RelayRecoverySession) = setup()
        val choice: RelayChoice = RelayChoice("wss://new.example/ws", "k", false, false, acceptsUnregisteredApps = true)
        host.emitExhausted(exhausted())

        session.adopt(choice, RelayAdoptOptions(appId = " chess-2 ", registerApp = true))

        assertEquals(RelayOverride("wss://new.example/ws", "chess-2", true), host.overrides[0])
    }

    @Test
    fun adopt_namespaceEqualToCanonicalAppId_isForwardedAsNull() = runBlocking {
        val (host: FakeHost, session: RelayRecoverySession) = setup()

        session.adopt(RelayChoice("wss://new.example/ws", "k", false, false), RelayAdoptOptions(appId = "chess"))

        assertNull(host.overrides[0].appId)
    }

    @Test
    fun adopt_invalidNamespace_failsWithoutAdoptingAndKeepsTheInputs() = runBlocking {
        val (host: FakeHost, session: RelayRecoverySession) = setup()

        session.adopt(RelayChoice("wss://new.example/ws", "k", false, false), RelayAdoptOptions(appId = "Not Valid!", registerApp = true))

        assertEquals(RelayRecoveryPhase.FAILED, session.snapshot.phase)
        assertEquals(0, host.adopted.size)
        assertEquals("wss://new.example/ws", session.snapshot.failedRelay)
        assertEquals(RelayAdoptOptions("Not Valid!", true), session.snapshot.failedOptions)
    }

    @Test
    fun retry_reconnectSucceeds_returnsToHealthyAndFailureKeepsThePrompt() = runBlocking {
        val (host: FakeHost, session: RelayRecoverySession) = setup(connectSucceeds = false)
        host.emitExhausted(exhausted())

        session.retry()
        assertEquals(RelayRecoveryPhase.EXHAUSTED, session.snapshot.phase)

        host.connectSucceeds = true
        session.retry()
        assertEquals(RelayRecoveryPhase.HEALTHY, session.snapshot.phase)
    }

    @Test
    fun clearOverride_connected_returnsToHealthyWithNoOverride() = runBlocking {
        val (host: FakeHost, session: RelayRecoverySession) = setup()
        host.emitExhausted(exhausted())

        session.clearOverride()

        assertEquals(RelayRecoveryPhase.HEALTHY, session.snapshot.phase)
        assertNull(session.snapshot.activeOverride)
    }

    @Test
    fun clearOverride_stillOffline_keepsThePromptWithoutAFailedChoice() = runBlocking {
        val (host: FakeHost, session: RelayRecoverySession) = setup()
        host.clearConnects = false
        host.emitExhausted(exhausted())

        session.clearOverride()

        assertEquals(RelayRecoveryPhase.EXHAUSTED, session.snapshot.phase)
        assertNull(session.snapshot.failedRelay)
    }

    @Test
    fun dispose_removesTheHostListener() {
        val (host: FakeHost, session: RelayRecoverySession) = setup()
        assertEquals(1, host.listenerCount)

        session.dispose()

        assertEquals(0, host.listenerCount)
    }

    @Test
    fun normalize_urls_mapHttpToWsAndRejectOtherSchemes() {
        assertEquals("wss://typed.example/", RelayRecoverySession.normalize("https://typed.example"))
        assertEquals("ws://typed.example:8080/ws?x=1", RelayRecoverySession.normalize(" http://Typed.example:8080/ws?x=1#frag "))
        assertEquals("wss://typed.example/ws", RelayRecoverySession.normalize("wss://typed.example:443/ws"))
        assertNull(RelayRecoverySession.normalize("ftp://nope.example"))
        assertNull(RelayRecoverySession.normalize("not a url"))
        assertNull(RelayRecoverySession.normalize("wss://host:notaport/ws"))
    }
}
