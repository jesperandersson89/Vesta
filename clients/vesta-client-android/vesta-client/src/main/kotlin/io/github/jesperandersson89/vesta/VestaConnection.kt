package io.github.jesperandersson89.vesta

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/** Pacing of the history copy; it leaves most of the per-client rate limit to live events. Variable for tests. */
internal var historyCopyIntervalMs: Long = 200
internal var historyCopyRetryMs: Long = 5_000
private const val COPY_MAX_RETRY_MS: Long = 300_000
private const val COPY_REPLY_TIMEOUT_MS: Long = 30_000
private const val MAX_REFUSED_COPIES: Int = 3

/** Where a [VestaConnection] currently is. */
public enum class ConnectionState { DISCONNECTED, CONNECTING, CONNECTED }

/** How long a freshly adopted relay must stay free of namespace errors before the choice is committed. */
public const val RELAY_ADOPT_PROBATION_MS: Long = 1_500

/** Error codes that mean "the relay does not accept this app namespace". */
public val NAMESPACE_ERROR_CODES: Set<String> = setOf(
    "APP_NOT_ALLOWED",
    "UNKNOWN_APP",
    "APP_MISMATCH",
    "INVALID_APP",
    "APPS_NOT_SUPPORTED",
    "INVALID_CHANNEL",
    "ACCESS_DENIED",
)

internal class ListenerSet<T> {
    private val listeners: CopyOnWriteArrayList<(T) -> Unit> = CopyOnWriteArrayList()

    /** Registers [listener]; the returned function unregisters it. */
    fun add(listener: (T) -> Unit): () -> Unit {
        listeners.add(listener)
        return { listeners.remove(listener) }
    }

    fun emit(value: T) {
        for (listener: (T) -> Unit in listeners) {
            try {
                listener(value)
            } catch (_: Exception) {
                // A listener's failure must never break the connection.
            }
        }
    }

    fun clear() = listeners.clear()

    /** A cold flow: every collector gets every value emitted after it starts collecting, never dropped. */
    fun asFlow(): Flow<T> = callbackFlow {
        val remove: () -> Unit = add { value: T -> trySend(value) }
        awaitClose { remove() }
    }.buffer(Channel.UNLIMITED)
}

/**
 * A connection to a Vesta relay: handshake (HELLO / key proof), per-channel catch-up by sequence,
 * publish / subscribe / fetch, automatic reconnect with relay failover, the offline outbox and
 * owner-signed relay manifests.
 *
 * Observe it through the flows ([events], [acks], [limits], [connected], ...); each flow delivers everything
 * that happens after you start collecting. Call [connect] to open it and [dispose] (or [close]) when done.
 */
public class VestaConnection(options: VestaConnectionOptions) : RelayRecoveryHost, AutoCloseable {
    private sealed interface Frame {
        object Open : Frame

        data class Message(val text: String) : Frame

        data class Closed(val reason: String) : Frame
    }

    private class Attempt(val relay: String) {
        @Volatile var socket: VestaSocket? = null

        @Volatile var open: Boolean = false

        @Volatile var retired: Boolean = false
    }

    private class Inbound(val attempt: Attempt, val frame: Frame)

    private val lock: Any = Any()
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + options.coroutineContext)
    private val inbound: Channel<Inbound> = Channel(Channel.UNLIMITED)
    private val socketFactory: VestaSocketFactory = options.socketFactory

    private var current: Attempt? = null
    private var reconnectJob: Job? = null
    private var reconnectAttempt: Int = 0
    private var disposed: Boolean = false
    private var serverIdValue: String? = null
    private var featuresValue: List<String> = emptyList()
    private var hasReachedWelcomeOnce: Boolean = false
    private var channelList: MutableList<String>
    private var relayCandidates: List<String>
    private var activeRelayIndex: Int = 0
    private var notifiedRelayIndex: Int = -1
    private var attemptReachedWelcome: Boolean = false
    private var attemptHandshakeError: String? = null
    private var attemptSocketError: String? = null
    private var consecutiveFailures: Int = 0
    private var exhaustionRaised: Boolean = false
    private val lastAttempts: MutableMap<String, String> = LinkedHashMap()
    private var federation: FederationClient? = null
    private var remoteAppId: String? = null
    private var registerOnConnect: Boolean = false
    private var namespaceConfirmed: Boolean = false
    private var probationFail: ((String) -> Unit)? = null
    private var registration: CompletableDeferred<Unit>? = null
    private var directory: RelayDirectory?
    private val pendingPublishes: MutableMap<String, VestaEvent> = LinkedHashMap()
    private val lastSequences: MutableMap<String, Long> = HashMap()
    private val sequences: SequenceTranslator = SequenceTranslator()
    private var timelinesLoaded: Boolean = false
    private val timelineMutex: Mutex = Mutex()
    private var copyJob: Job? = null
    private val heldChannels: MutableSet<String> = ConcurrentHashMap.newKeySet()

    private class CopyInFlight(val event: VestaEvent, val reply: CompletableDeferred<ErrorMessage?>)

    @Volatile private var copyInFlight: CopyInFlight? = null

    private val stateFlow: MutableStateFlow<ConnectionState> = MutableStateFlow(ConnectionState.DISCONNECTED)

    override val autoReconnect: Boolean = options.autoReconnect
    private val clientId: String
    private val relayExhaustionPasses: Int = maxOf(1, options.relayExhaustionPasses)
    private val initialReconnectDelayMs: Long = options.initialReconnectDelayMs
    private val maxReconnectDelayMs: Long = options.maxReconnectDelayMs
    private val publicKey: String?
    private val identity: VestaIdentity? = options.identity
    private val localStore: ClientEventStore? = options.localStore

    private val eventListeners: ListenerSet<EventMessage> = ListenerSet()
    private val batchListeners: ListenerSet<EventsBatchMessage> = ListenerSet()
    private val ackListeners: ListenerSet<AckMessage> = ListenerSet()
    private val errorListeners: ListenerSet<ErrorMessage> = ListenerSet()
    private val limitListeners: ListenerSet<VestaLimitNotice> = ListenerSet()
    private val connectedListeners: ListenerSet<WelcomeMessage> = ListenerSet()
    private val reconnectedListeners: ListenerSet<WelcomeMessage> = ListenerSet()
    private val disconnectedListeners: ListenerSet<String> = ListenerSet()
    private val reconnectingListeners: ListenerSet<Int> = ListenerSet()
    private val relaySwitchedListeners: ListenerSet<String> = ListenerSet()
    private val manifestListeners: ListenerSet<RelayManifest> = ListenerSet()
    private val attemptFailedListeners: ListenerSet<RelayAttempt> = ListenerSet()
    private val exhaustedListeners: ListenerSet<RelaysExhaustedInfo> = ListenerSet()
    private val recoveryListeners: CopyOnWriteArrayList<RelayRecoveryListener> = CopyOnWriteArrayList()

    init {
        val resolved: RelayDirectory? = options.relayDirectory
            ?: options.appConfig?.let { RelayDirectory.createDefault(it, options.relayStateDirectory) }
        val candidates: List<String> = when {
            !options.relays.isNullOrEmpty() -> options.relays.toList()
            options.serverUrl != null -> listOf(options.serverUrl)
            else -> resolved?.resolveCandidates() ?: emptyList()
        }
        require(candidates.isNotEmpty()) {
            "VestaConnection requires an 'appConfig' (or 'relayDirectory') with default relays, a 'serverUrl', or a non-empty 'relays' list."
        }
        clientId = options.clientId ?: options.identity?.clientId ?: throw IllegalArgumentException("VestaConnection requires a 'clientId' or an 'identity'.")
        relayCandidates = candidates
        directory = resolved
        publicKey = options.publicKey ?: options.identity?.publicKeyB64
        channelList = options.channels.toMutableList()
        lastSequences.putAll(options.lastSequences)
        for (channel: String in channelList) lastSequences.putIfAbsent(channel, 0L)

        scope.launch {
            for (item: Inbound in inbound) {
                try {
                    process(item)
                } catch (error: kotlinx.coroutines.CancellationException) {
                    throw error
                } catch (_: Exception) {
                    // A malformed frame or a store failure must not stop the connection.
                }
            }
        }
    }

    // State

    /** Whether the socket is open and the relay has sent WELCOME. */
    public val isConnected: Boolean get() = stateFlow.value == ConnectionState.CONNECTED

    public val state: StateFlow<ConnectionState> get() = stateFlow

    /** The relay's id from WELCOME. */
    public val serverId: String? get() = synchronized(lock) { serverIdValue }

    /** Optional relay capabilities from WELCOME (see [RelayFeatures]). */
    public val features: List<String> get() = synchronized(lock) { featuresValue }

    public fun supportsFeature(feature: String): Boolean = features.contains(feature)

    /** The channels the connection subscribes to. */
    public val channels: List<String> get() = synchronized(lock) { channelList.toList() }

    override val activeRelay: String get() = synchronized(lock) { relayCandidates[activeRelayIndex] }

    /** The ordered relay candidates tried on connect and failover. */
    override val relays: List<String> get() = synchronized(lock) { relayCandidates }

    override val relayDirectory: RelayDirectory? get() = synchronized(lock) { directory }

    // Observation

    public val events: Flow<EventMessage> get() = eventListeners.asFlow()

    public val eventBatches: Flow<EventsBatchMessage> get() = batchListeners.asFlow()

    /** A publish was stored, or (nil event id, see [AckMessage.isControl]) a control request succeeded. */
    public val acks: Flow<AckMessage> get() = ackListeners.asFlow()

    public val errors: Flow<ErrorMessage> get() = errorListeners.asFlow()

    /** The relay is limiting the app; see [classifyErrorCode]. */
    public val limits: Flow<VestaLimitNotice> get() = limitListeners.asFlow()

    public val connected: Flow<WelcomeMessage> get() = connectedListeners.asFlow()

    /** WELCOME on a connection that had reached WELCOME before. */
    public val reconnected: Flow<WelcomeMessage> get() = reconnectedListeners.asFlow()

    public val disconnected: Flow<String> get() = disconnectedListeners.asFlow()

    public val reconnecting: Flow<Int> get() = reconnectingListeners.asFlow()

    public val relaySwitched: Flow<String> get() = relaySwitchedListeners.asFlow()

    public val manifestApplied: Flow<RelayManifest> get() = manifestListeners.asFlow()

    /** One connection attempt against one relay failed before WELCOME. */
    public val relayAttemptFailed: Flow<RelayAttempt> get() = attemptFailedListeners.asFlow()

    /**
     * Fires once per outage when every candidate has failed [VestaConnectionOptions.relayExhaustionPasses]
     * full passes. Reconnecting continues in the background; drive a [RelayRecoverySession] to let the user choose.
     */
    public val relaysExhausted: Flow<RelaysExhaustedInfo> get() = exhaustedListeners.asFlow()

    internal fun onEvent(listener: (EventMessage) -> Unit): () -> Unit = eventListeners.add(listener)

    internal fun onBatch(listener: (EventsBatchMessage) -> Unit): () -> Unit = batchListeners.add(listener)

    internal fun onAck(listener: (AckMessage) -> Unit): () -> Unit = ackListeners.add(listener)

    internal fun onError(listener: (ErrorMessage) -> Unit): () -> Unit = errorListeners.add(listener)

    internal fun onConnected(listener: (WelcomeMessage) -> Unit): () -> Unit = connectedListeners.add(listener)

    internal fun onDisconnected(listener: (String) -> Unit): () -> Unit = disconnectedListeners.add(listener)

    override fun addRecoveryListener(listener: RelayRecoveryListener) {
        recoveryListeners.add(listener)
    }

    override fun removeRecoveryListener(listener: RelayRecoveryListener) {
        recoveryListeners.remove(listener)
    }

    // Relay candidates

    /** Attaches a relay directory so manifests are verified and adopted. Call before [connect]. */
    public fun attachRelayDirectory(relayDirectory: RelayDirectory) {
        synchronized(lock) { directory = relayDirectory }
    }

    /** Replaces the candidate list (e.g. after a newer manifest), keeping the active relay if still listed. Does not reconnect. */
    public fun updateRelayCandidates(relays: List<String>) {
        require(relays.isNotEmpty()) { "At least one relay URL is required." }
        synchronized(lock) {
            val active: String = relayCandidates[activeRelayIndex]
            relayCandidates = relays.toList()
            val index: Int = relayCandidates.indexOf(active)
            activeRelayIndex = if (index >= 0) index else 0
            if (index < 0) notifiedRelayIndex = -1
        }
    }

    /** Switches to a relay from the candidate list and reconnects immediately. */
    public fun switchRelay(url: String) {
        synchronized(lock) {
            val index: Int = relayCandidates.indexOf(url)
            require(index >= 0) { "Relay '$url' is not in the current candidate list." }
            activeRelayIndex = index
        }
        restart()
    }

    // Lifecycle

    /** Opens the socket (a no-op when one is already open or connecting). Reconnects on its own when [autoReconnect]. */
    public fun connect() {
        val attempt: Attempt
        synchronized(lock) {
            check(!disposed) { "Connection has been disposed" }
            if (current != null) return
            attemptReachedWelcome = false
            attemptHandshakeError = null
            attemptSocketError = null
            val relay: String = relayCandidates[activeRelayIndex]
            resolveActiveNamespace(relay)
            attempt = Attempt(relay)
            current = attempt
        }
        stateFlow.value = ConnectionState.CONNECTING
        val listener: VestaSocketListener = object : VestaSocketListener {
            override fun onOpen() {
                inbound.trySend(Inbound(attempt, Frame.Open))
            }

            override fun onMessage(text: String) {
                inbound.trySend(Inbound(attempt, Frame.Message(text)))
            }

            override fun onClosed(code: Int, reason: String) {
                inbound.trySend(Inbound(attempt, Frame.Closed(reason)))
            }

            override fun onFailure(message: String) {
                attemptSocketError = message
                inbound.trySend(Inbound(attempt, Frame.Closed(message)))
            }
        }
        try {
            attempt.socket = socketFactory.create(attempt.relay, listener)
        } catch (error: Exception) {
            listener.onFailure(error.message ?: error.javaClass.simpleName)
        }
    }

    /**
     * Closes the current socket and connects again right now, walking the candidate list. Returns true once
     * WELCOME arrives, false once a full pass (one attempt when [autoReconnect] is off) has failed.
     */
    override suspend fun reconnect(): Boolean {
        if (synchronized(lock) { disposed }) return false
        if (isConnected) return true
        val outcome: CompletableDeferred<Boolean> = waitForOutcome(if (autoReconnect) relays.size else 1)
        restart()
        return outcome.await()
    }

    /** Closes the connection without triggering auto-reconnect; [connect] opens it again. */
    public fun disconnect() {
        cancelReconnect()
        stopHistoryCopy()
        val attempt: Attempt? = synchronized(lock) {
            current.also {
                current = null
                it?.retired = true
            }
        }
        stateFlow.value = ConnectionState.DISCONNECTED
        if (attempt != null) {
            attempt.socket?.close(1000, "Client disconnecting")
            disconnectedListeners.emit("Client disconnecting")
            for (listener: RelayRecoveryListener in recoveryListeners) listener.onDisconnected("Client disconnecting")
        }
    }

    /** Disposes the connection for good: it cannot be reused afterwards. */
    public fun dispose() {
        synchronized(lock) { disposed = true }
        disconnect()
        inbound.close()
        scope.cancel()
        listOf(
            eventListeners, batchListeners, ackListeners, errorListeners, limitListeners, connectedListeners, reconnectedListeners,
            disconnectedListeners, reconnectingListeners, relaySwitchedListeners, manifestListeners, attemptFailedListeners, exhaustedListeners,
        ).forEach { it.clear() }
        recoveryListeners.clear()
    }

    override fun close(): Unit = dispose()

    private fun restart() {
        cancelReconnect()
        stopHistoryCopy()
        val previous: Attempt? = synchronized(lock) {
            current.also {
                current = null
                it?.retired = true
            }
        }
        previous?.socket?.close(1000, "Reconnecting")
        stateFlow.value = ConnectionState.DISCONNECTED
        connect()
    }

    // Publishing

    /**
     * Publishes [event] to its channel. Connected: sends at once and, with a local store, caches it on ACK.
     * Disconnected with a local store: queues it in the outbox, flushed on the next WELCOME (appends are
     * idempotent on event id). Disconnected without one: throws [VestaNotConnectedException].
     */
    public suspend fun publish(event: VestaEvent) {
        if (isConnected) {
            if (localStore != null) synchronized(lock) { pendingPublishes[event.id] = event }
            try {
                sendRaw(toPublish(event))
                return
            } catch (error: VestaNotConnectedException) {
                synchronized(lock) { pendingPublishes.remove(event.id) }
                if (localStore == null) throw error
            }
        }
        val store: ClientEventStore = localStore
            ?: throw VestaNotConnectedException("Not connected and no localStore configured for offline publishing")
        store.enqueueOutbox(event)
    }

    /**
     * Accepts that a channel this device knows as private is public from now on. Without this, events for it are
     * held back from every relay where the channel is not private. Sends what was held.
     */
    public suspend fun allowPublicChannel(channelId: String) {
        sequences.forgetPrivate(channelId)
        saveTimelines()
        heldChannels -= channelId
        if (isConnected) flushOutbox()
    }

    private fun toPublish(event: VestaEvent): PublishMessage = PublishMessage(event.channelId, event, sequences.isPrivate(event.channelId))

    private fun notPrivate(channelId: String, eventId: String? = null): ErrorMessage = ErrorMessage(
        code = VestaErrorCodes.CHANNEL_NOT_PRIVATE,
        message = "Channel '$channelId' is private, but not on this relay. Its events are held back until it is.",
        eventId = eventId,
        channelId = channelId,
    )

    // Subscriptions

    /** Subscribes to another channel; with [fromSequence] the relay replays from there. */
    public fun subscribe(channelId: String, fromSequence: Long? = null) {
        synchronized(lock) { if (!channelList.contains(channelId)) channelList.add(channelId) }
        sendRaw(SubscribeMessage(channelId, fromSequence))
    }

    public fun unsubscribe(channelId: String) {
        synchronized(lock) { channelList.remove(channelId) }
        sendRaw(UnsubscribeMessage(channelId))
    }

    /** Requests one page of history; the answer arrives on [eventBatches]. */
    public fun fetch(channelId: String, fromSequence: Long, toSequence: Long? = null, limit: Int? = null) {
        sendRaw(FetchMessage(channelId, fromSequence, toSequence, limit))
    }

    /**
     * Fetches every event of [channelId] from [fromSequence] (through [toSequence]), one page at a time, in
     * sequence order. Paging ends on an empty page, because the relay's `MaxFetchLimit` clamp is invisible to
     * the client. Batches are matched by channel id: do not run it beside another fetch or a catch-up
     * subscribe on the same channel. Throws [VestaRelayException] on a relay error and
     * [kotlinx.coroutines.TimeoutCancellationException] when a page does not arrive within [pageTimeoutMs].
     */
    public suspend fun fetchAll(
        channelId: String,
        fromSequence: Long = 0,
        toSequence: Long? = null,
        pageSize: Int = 1000,
        pageTimeoutMs: Long = 10_000,
    ): List<SequencedEvent> {
        require(pageSize >= 1) { "pageSize must be at least 1" }
        val all: MutableList<SequencedEvent> = ArrayList()
        var next: Long = fromSequence
        while (toSequence == null || next <= toSequence) {
            val page: List<SequencedEvent> = fetchPage(channelId, next, toSequence, pageSize, pageTimeoutMs)
            if (page.isEmpty()) break
            all += page
            next = page.last().sequence + 1
        }
        return all
    }

    private suspend fun fetchPage(channelId: String, from: Long, to: Long?, pageSize: Int, timeoutMs: Long): List<SequencedEvent> {
        val result: CompletableDeferred<List<SequencedEvent>> = CompletableDeferred()
        val removeBatch: () -> Unit = batchListeners.add { batch: EventsBatchMessage ->
            if (batch.channelId == channelId) result.complete(batch.events)
        }
        val removeError: () -> Unit = errorListeners.add { error: ErrorMessage ->
            if (error.channelId == channelId) result.completeExceptionally(VestaRelayException(error))
        }
        try {
            fetch(channelId, from, to, pageSize)
            return withTimeout(timeoutMs) { result.await() }
        } finally {
            removeBatch()
            removeError()
        }
    }

    // Channel management (ACL)

    /**
     * Creates a channel; the caller becomes its admin and is subscribed. `PRIVATE`: only members read and
     * publish. `BROADCAST`: anyone reads, only members publish. [encrypted] (private only) makes the relay
     * refuse any app payload that is not an encrypted envelope; it throws when the relay does not advertise
     * [RelayFeatures.ENCRYPTED_CHANNELS], because such a relay would silently store plaintext.
     */
    public fun createChannel(
        channelId: String,
        visibility: ChannelVisibility = ChannelVisibility.PRIVATE,
        members: List<String> = emptyList(),
        encrypted: Boolean = false,
    ) {
        if (encrypted && !supportsFeature(RelayFeatures.ENCRYPTED_CHANNELS)) {
            throw VestaException("The connected relay does not support encrypted channels (missing '${RelayFeatures.ENCRYPTED_CHANNELS}' in WELCOME).")
        }
        sendRaw(CreateChannelMessage(channelId, visibility, members, encrypted))
    }

    /** Grants [clientId] access to a private or broadcast channel (channel admin only). */
    public fun grantAccess(channelId: String, clientId: String, role: ChannelRole = ChannelRole.MEMBER) {
        sendRaw(GrantAccessMessage(channelId, clientId, role))
    }

    /** Removes [clientId]'s access (channel admin only, not yourself; idempotent). Rotate keys afterwards on an encrypted channel. */
    public fun revokeAccess(channelId: String, clientId: String) {
        sendRaw(RevokeAccessMessage(channelId, clientId))
    }

    /** Registers an app namespace; the connecting client becomes its owner. */
    public fun registerApp(appId: String) {
        val own: AppClaim? = appClaim()
        sendRaw(RegisterAppMessage(appId, if (own?.id == appId) own.fingerprint else null))
    }

    private fun appClaim(): AppClaim? {
        val config: VestaAppConfig = relayDirectory?.config ?: return null
        return AppClaim(synchronized(lock) { remoteAppId } ?: config.appId, config.fingerprint)
    }

    /** Soft-deletes a channel; the connection's key must be on the relay's admin allow-list. */
    public fun deleteChannel(channelId: String) {
        sendRaw(DeleteChannelMessage(channelId))
    }

    /** Sends a control request and waits for the relay's nil-event-id ACK for [channelId]; throws on an error naming it (or no channel). */
    internal suspend fun awaitControlAck(channelId: String, timeoutMs: Long, send: () -> Unit) {
        val result: CompletableDeferred<Unit> = CompletableDeferred()
        val removeAck: () -> Unit = ackListeners.add { ack: AckMessage ->
            if (ack.isControl && ack.channelId == channelId) result.complete(Unit)
        }
        val removeError: () -> Unit = errorListeners.add { error: ErrorMessage ->
            if (error.channelId == null || error.channelId == channelId) result.completeExceptionally(VestaRelayException(error))
        }
        try {
            send()
            withTimeout(timeoutMs) { result.await() }
        } finally {
            removeAck()
            removeError()
        }
    }

    /** Records the latest known sequence of a channel, used for catch-up on reconnect. */
    public fun updateSequence(channelId: String, sequence: Long) {
        synchronized(lock) { lastSequences[channelId] = sequence }
    }

    // Never backwards: volatile events have no sequence, and FETCH re-reads old ones.
    private fun advanceSequence(channelId: String, sequence: Long) {
        synchronized(lock) { lastSequences[channelId] = maxOf(lastSequences[channelId] ?: 0L, sequence) }
    }

    // Relay independence

    /**
     * Moves to the relay (and app namespace) the user chose. The override is applied provisionally: it is
     * persisted only once the relay is reachable and stays free of namespace errors for a short probation;
     * otherwise the previous state is restored and the reason is returned. Needs an attached [RelayDirectory].
     */
    override suspend fun adoptRelay(override: RelayOverride): RelayAdoptResult {
        val relayDirectory: RelayDirectory = this.relayDirectory ?: throw IllegalStateException("No relayDirectory attached; cannot set a relay override.")
        val failure: CompletableDeferred<String> = CompletableDeferred()
        synchronized(lock) {
            probationFail = { reason: String -> failure.complete(reason) }
            namespaceConfirmed = false
        }
        try {
            relayDirectory.setUserOverride(override, false)
            updateRelayCandidates(relayDirectory.resolveCandidates())
            synchronized(lock) {
                val index: Int = relayCandidates.indexOf(override.relay)
                activeRelayIndex = if (index >= 0) index else 0
            }
            val outcome: CompletableDeferred<Boolean> = waitForOutcome(1)
            restart()
            val connectedNow: Boolean = outcome.await()
            val onTarget: Boolean = connectedNow && activeRelay == override.relay

            val reason: String?
            if (onTarget) {
                if (!failure.isCompleted && !synchronized(lock) { namespaceConfirmed }) {
                    withTimeoutOrNull(RELAY_ADOPT_PROBATION_MS) { failure.await() }
                }
                if (!failure.isCompleted) {
                    relayDirectory.commitPendingOverride()
                    return RelayAdoptResult(connected = true, failureReason = null)
                }
                reason = failure.await()
            } else {
                reason = synchronized(lock) { lastAttempts[override.relay] } ?: "Could not connect"
            }

            relayDirectory.discardPendingOverride()
            updateRelayCandidates(relayDirectory.resolveCandidates())
            if (onTarget && !synchronized(lock) { disposed }) {
                synchronized(lock) { activeRelayIndex = 0 }
                val again: CompletableDeferred<Boolean> = waitForOutcome(if (autoReconnect) relays.size else 1)
                restart()
                again.await()
            }
            return RelayAdoptResult(connected = false, failureReason = reason)
        } finally {
            synchronized(lock) { probationFail = null }
        }
    }

    /** Clears the user's relay override and reconnects on the freshly resolved candidates. */
    override suspend fun clearRelayOverride(): Boolean {
        val relayDirectory: RelayDirectory = this.relayDirectory ?: throw IllegalStateException("No relayDirectory attached; cannot clear a relay override.")
        relayDirectory.clearUserOverride()
        updateRelayCandidates(relayDirectory.resolveCandidates())
        return reconnect()
    }

    /**
     * Asks a reachable relay which relays host this app (federation gossip), or, with [all], which relays it
     * knows about at all. Show-only: descriptors are signature-checked and owner-matched but never adopted automatically.
     */
    public suspend fun discoverRelays(all: Boolean = false): List<DiscoveredRelay> {
        val relayDirectory: RelayDirectory = this.relayDirectory ?: throw IllegalStateException("No relayDirectory attached; pass 'appConfig' or 'relayDirectory'.")
        val baseUrl: String = FederationClient.toFederationBaseUrl(activeRelay)
            ?: throw IllegalStateException("The active relay URL cannot be used for federation discovery.")
        val client: FederationClient = synchronized(lock) { federation ?: FederationClient(relayDirectory.config).also { federation = it } }
        return if (all) client.listAllRelays(baseUrl) else client.discoverRelaysForApp(baseUrl)
    }

    /**
     * Signs and publishes a new owner relay manifest steering every client of this app to [relays] (in
     * preference order). The connection's identity must be the app owner, i.e. match `appConfig.ownerPublicKey`.
     */
    public suspend fun publishRelayManifest(relays: List<String>): RelayManifest {
        val relayDirectory: RelayDirectory = this.relayDirectory ?: throw IllegalStateException("No relayDirectory attached; pass 'appConfig' or 'relayDirectory'.")
        val owner: VestaIdentity = identity?.takeIf { it.publicKeyB64 == relayDirectory.config.ownerPublicKey }
            ?: throw IllegalStateException("Only the app owner's identity can publish a relay manifest.")
        require(relays.isNotEmpty()) { "At least one relay URL is required." }
        val appId: String = relayDirectory.config.appId
        val manifest: RelayManifest = signManifest(
            RelayManifest(
                appId = appId,
                version = (relayDirectory.currentManifest?.version ?: 0) + 1,
                issuedAt = nowTimestamp(),
                relays = relays.mapIndexed { priority: Int, url: String -> RelayEndpoint(url, priority) },
                ownerPublicKey = "",
            ),
            owner,
        )
        val event: VestaEvent = createEvent(manifestChannelFor(appId), owner, RELAY_MANIFEST_EVENT_TYPE, manifest.toJson())
        publish(event)
        // The relay does not send an event back to its publisher, and the next manifest needs a higher version.
        maybeApplyManifestEvent(event.channelId, event)
        return manifest
    }

    // Internals

    internal fun requireIdentity(methodName: String): VestaIdentity =
        identity ?: throw IllegalStateException("$methodName() requires the VestaConnection to be constructed with an 'identity' option.")

    private suspend fun process(item: Inbound) {
        val attempt: Attempt = item.attempt
        if (attempt.retired) return
        when (val frame: Frame = item.frame) {
            Frame.Open -> {
                try {
                    loadTimelines()
                } catch (error: kotlinx.coroutines.CancellationException) {
                    throw error
                } catch (error: Exception) {
                    attempt.socket?.close(1000, "Local store unavailable")
                    handleClosed(attempt, "Local store: ${error.message ?: error}")
                    return
                }
                if (attempt.retired) return
                attempt.open = true
                val registerFirst: Boolean = synchronized(lock) { registerOnConnect }
                val local: Map<String, Long> = synchronized(lock) { lastSequences.toMap() }
                sequences.observe(local)
                val seen: SequenceTranslator.Seen = sequences.forHello(local)
                sendRaw(
                    HelloMessage(
                        clientId = clientId,
                        channels = if (registerFirst) emptyList() else channels,
                        lastSequences = if (registerFirst) emptyMap() else seen.lastSequences,
                        publicKey = publicKey,
                        proofSupported = identity != null,
                        positions = if (registerFirst) emptyMap() else seen.positions,
                        client = "vesta-android/${BuildConfig.SDK_VERSION}",
                        app = if (registerFirst) null else appClaim(),
                    ),
                )
            }
            is Frame.Message -> {
                val decoded: ServerMessage = Protocol.decode(frame.text) ?: return
                if (decoded is WelcomeMessage && decoded.protocolVersion < ProtocolVersion.CURRENT) {
                    val reason: String = ProtocolVersion.describeMismatch(decoded.protocolVersion, ProtocolVersion.CURRENT)
                    attempt.socket?.close(1000, "Protocol version mismatch")
                    handleClosed(attempt, "${ProtocolVersion.MISMATCH_CODE}: $reason")
                    return
                }
                val message: ServerMessage = toLocalSequences(mapInbound(decoded))
                if (message is AckMessage && message.private != null) {
                    sequences.noteVisibility(message.channelId, message.private)
                    if (message.private && heldChannels.remove(message.channelId)) scope.launch { flushOutbox() }
                }
                if (message is WelcomeMessage) {
                    heldChannels.clear()
                    sequences.enter(message.epoch, channels, message.latestSequences, message.privateChannels)
                }
                saveTimelines()
                if (!handleCopyReply(message)) handleMessage(message)
            }
            is Frame.Closed -> handleClosed(attempt, frame.reason)
        }
    }

    private suspend fun loadTimelines() {
        val store: ClientEventStore = localStore ?: return
        if (timelinesLoaded) return
        sequences.load(store.getTimelines())
        sequences.observe(store.getChannelPositions())
        timelinesLoaded = true
    }

    private fun toRelaySequences(message: ClientMessage): ClientMessage = when (message) {
        is SubscribeMessage -> message.copy(fromSequence = message.fromSequence?.let { sequences.toRelayFrom(message.channelId, it) })
        is FetchMessage -> message.copy(
            fromSequence = sequences.toRelayFrom(message.channelId, message.fromSequence),
            toSequence = message.toSequence?.let { sequences.toRelayThrough(message.channelId, it) },
        )
        else -> message
    }

    private fun toLocalSequences(message: ServerMessage): ServerMessage = when (message) {
        is EventMessage -> message.copy(sequence = sequences.toLocal(message.channelId, message.sequence))
        is EventsBatchMessage -> message.copy(events = message.events.map { it.copy(sequence = sequences.toLocal(message.channelId, it.sequence)) })
        is AckMessage -> message.copy(sequence = sequences.toLocal(message.channelId, message.sequence))
        else -> message
    }

    private suspend fun handleClosed(attempt: Attempt, reason: String) {
        val reached: Boolean
        synchronized(lock) {
            if (current !== attempt) return
            current = null
            attempt.retired = true
            reached = attemptReachedWelcome
        }
        stopHistoryCopy()
        stateFlow.value = ConnectionState.DISCONNECTED
        val text: String = reason.ifEmpty { "Connection closed" }
        disconnectedListeners.emit(text)
        for (listener: RelayRecoveryListener in recoveryListeners) listener.onDisconnected(text)

        val disposedNow: Boolean = synchronized(lock) { disposed }
        if (!reached && !disposedNow) {
            val failure: String = synchronized(lock) { attemptSocketError ?: attemptHandshakeError } ?: reason.ifEmpty { "Connection closed before the relay accepted it" }
            recordAttemptFailure(attempt.relay, failure)
        }
        if (autoReconnect && !disposedNow) {
            synchronized(lock) {
                if (!reached && relayCandidates.size > 1) activeRelayIndex = (activeRelayIndex + 1) % relayCandidates.size
            }
            scheduleReconnect()
        }
    }

    private suspend fun handleMessage(message: ServerMessage) {
        when (message) {
            is ChallengeMessage -> {
                // Prove we hold the key behind the announced clientId; WELCOME follows on success.
                val signer: VestaIdentity = identity ?: return
                sendRaw(ProveMessage(Signing.signHelloProof(message.nonce, clientId, signer.privateKey)))
            }
            is WelcomeMessage -> onWelcome(message)
            is EventMessage -> {
                advanceSequence(message.channelId, message.sequence)
                localStore?.storeEvent(SequencedEvent(message.event, message.sequence, message.receivedAt))
                maybeApplyManifestEvent(message.channelId, message.event)
                eventListeners.emit(message)
            }
            is EventsBatchMessage -> {
                if (message.events.isNotEmpty()) advanceSequence(message.channelId, message.events.last().sequence)
                if (message.events.isNotEmpty()) localStore?.storeEvents(message.events)
                val manifestChannel: String? = relayDirectory?.manifestChannel
                if (manifestChannel != null && message.channelId == manifestChannel) {
                    for (sequenced: SequencedEvent in message.events) maybeApplyManifestEvent(message.channelId, sequenced.event)
                }
                batchListeners.emit(message)
            }
            is AckMessage -> {
                if (message.isControl) {
                    // Control ACK (REGISTER_APP, CREATE_CHANNEL, GRANT_ACCESS, DELETE_CHANNEL): no event, no sequence.
                    val pending: CompletableDeferred<Unit>? = synchronized(lock) { registration }
                    if (pending != null) pending.complete(Unit) else ackListeners.emit(message)
                    return
                }
                advanceSequence(message.channelId, message.sequence)
                cacheEventOnAck(message)
                ackListeners.emit(message)
            }
            is ErrorMessage -> onError(message)
        }
    }

    private suspend fun onWelcome(message: WelcomeMessage) {
        val wasReconnect: Boolean
        val registerFirst: Boolean
        synchronized(lock) {
            wasReconnect = hasReachedWelcomeOnce
            registerFirst = registerOnConnect
            val requested: List<String> = channelList
            namespaceConfirmed = !registerFirst && message.channels.isNotEmpty() && message.channels.any { requested.contains(it) }
            serverIdValue = message.serverId
            featuresValue = message.features.toList()
            if (!registerFirst) channelList = message.channels.toMutableList()
            reconnectAttempt = 0
            attemptReachedWelcome = true
            hasReachedWelcomeOnce = true
            consecutiveFailures = 0
            exhaustionRaised = false
            lastAttempts.clear()
        }
        stateFlow.value = ConnectionState.CONNECTED
        val switched: String? = synchronized(lock) {
            if (activeRelayIndex != notifiedRelayIndex) {
                notifiedRelayIndex = activeRelayIndex
                relayCandidates[activeRelayIndex]
            } else {
                null
            }
        }
        if (switched != null) relaySwitchedListeners.emit(switched)
        connectedListeners.emit(message)
        if (wasReconnect) {
            reconnectedListeners.emit(message)
            for (listener: RelayRecoveryListener in recoveryListeners) listener.onReconnected()
        } else {
            for (listener: RelayRecoveryListener in recoveryListeners) listener.onReconnected()
        }

        if (registerFirst) {
            scope.launch { registerThenSubscribe() }
            scope.launch { refreshPeerCache(activeRelay) }
            return
        }
        val manifestChannel: String? = relayDirectory?.manifestChannel
        if (manifestChannel != null && !synchronized(lock) { channelList.contains(manifestChannel) }) {
            subscribe(manifestChannel, 0)
        }
        if (localStore != null) {
            scope.launch {
                flushOutbox()
                startHistoryCopy()
            }
        }
        scope.launch { refreshPeerCache(activeRelay) }
    }

    private suspend fun onError(message: ErrorMessage) {
        val registrationPending: CompletableDeferred<Unit>?
        synchronized(lock) {
            if (!attemptReachedWelcome) attemptHandshakeError = "${message.code}: ${message.message}"
            registrationPending = registration
        }
        if (registrationPending != null) {
            if (message.code == "DUPLICATE_APP") {
                registrationPending.complete(Unit)
            } else {
                registrationPending.completeExceptionally(VestaRelayException(message))
            }
            return
        }
        val fail: ((String) -> Unit)? = synchronized(lock) { probationFail }
        if (fail != null && NAMESPACE_ERROR_CODES.contains(message.code)) fail("${message.code}: ${message.message}")
        errorListeners.emit(message)
        handlePossibleLimit(message)
    }

    private suspend fun handlePossibleLimit(message: ErrorMessage) {
        val classification: ErrorClassification = classifyErrorCode(message.code)
        if (classification.isLimit) {
            limitListeners.emit(VestaLimitNotice(message.code, message.message, message.channelId, message.eventId, classification.isTransient))
        }
        val store: ClientEventStore? = localStore
        val eventId: String? = message.eventId
        if (classification.isHeld && store != null) {
            // Not lost: wait in the outbox until the channel is private here, or for a relay that hosts the app.
            for (held: VestaEvent in takeRefused(message)) {
                if (held.volatile == true) continue
                store.enqueueOutbox(held)
                if (message.code == VestaErrorCodes.CHANNEL_NOT_PRIVATE) heldChannels += held.channelId
            }
        }
        if (classification.isEventFatal && eventId != null && store != null) {
            synchronized(lock) { pendingPublishes.remove(eventId) }
            store.markOutboxRejected(eventId, message.code)
        }
    }

    /**
     * The unconfirmed events an error is about. A relay that refuses the whole app names only the channel, or nothing.
     * Taking one too many is harmless: relays ignore an event id they already have.
     */
    private fun takeRefused(message: ErrorMessage): List<VestaEvent> = synchronized(lock) {
        val refused: List<VestaEvent> = pendingPublishes.values.filter {
            if (message.eventId != null) it.id == message.eventId else message.channelId == null || it.channelId == message.channelId
        }
        refused.forEach { pendingPublishes.remove(it.id) }
        refused
    }

    private suspend fun cacheEventOnAck(ack: AckMessage) {
        val store: ClientEventStore = localStore ?: return
        val event: VestaEvent? = synchronized(lock) { pendingPublishes.remove(ack.eventId) }
        if (event != null) store.storeOwnEvent(SequencedEvent(event, ack.sequence, nowTimestamp()))
        store.markOutboxConfirmed(ack.eventId)
    }

    private suspend fun saveTimelines(): Unit = timelineMutex.withLock {
        for ((channelId: String, segments: List<TimelineSegment>) in sequences.takeChanges()) localStore?.saveTimeline(channelId, segments)
    }

    private fun stopHistoryCopy() {
        synchronized(lock) { copyJob.also { copyJob = null } }?.cancel()
    }

    /**
     * Re-publishes this device's own events that came from other relays ([VestaAppConfig.historyCopy]). Progress is
     * saved per event, and appends are idempotent on event id, so an interrupted copy continues on the next connect.
     */
    private fun startHistoryCopy() {
        val config: VestaAppConfig = relayDirectory?.config ?: return
        val store: ClientEventStore = localStore ?: return
        if (config.historyCopy != HistoryCopy.OWN_EVENTS || !supportsFeature(RelayFeatures.HISTORY_COPY)) return
        val epoch: String = sequences.currentEpoch
        synchronized(lock) {
            if (current == null || copyJob?.isActive == true) return
            copyJob = scope.launch {
                try {
                    for (channelId: String in channels) copyChannel(channelId, epoch, store, config)
                } catch (error: kotlinx.coroutines.CancellationException) {
                    throw error
                } catch (_: Exception) {
                    // Connection or store went away: the next connect resumes from the saved position.
                }
            }
        }
    }

    private suspend fun copyChannel(channelId: String, epoch: String, store: ClientEventStore, config: VestaAppConfig) {
        var refused = 0
        for (range: SequenceTranslator.Range in sequences.copyRanges(channelId, epoch)) {
            var cursor: Long = range.after
            while (true) {
                val page: List<SequencedEvent> = store.getOwnEvents(channelId, cursor, range.through)
                if (page.isEmpty()) break
                for (own: SequencedEvent in page) {
                    cursor = own.sequence
                    if (own.event.clientId == clientId && config.historyCopyFilter?.invoke(own.event) != false) {
                        val refusal: ErrorMessage? = copyEvent(own.event)
                        if (refusal != null) {
                            // QUOTA_EXCEEDED can mean this one event is too big, or that nothing fits any more.
                            // Anything else is about the channel or the app, so trying further events is pointless.
                            refused++
                            if (refusal.code != VestaErrorCodes.QUOTA_EXCEEDED || refused >= MAX_REFUSED_COPIES) return
                            continue
                        }
                        refused = 0
                    }
                    if (refused > 0) continue
                    sequences.markCopied(channelId, epoch, own.sequence)
                    saveTimelines()
                }
            }
            if (refused > 0) return
            sequences.markCopied(channelId, epoch, range.through)
            saveTimelines()
        }
    }

    /** Returns null once the relay has the event, or the error if it will never take it. */
    private suspend fun copyEvent(event: VestaEvent): ErrorMessage? {
        // Sent without replace: it would remove a newer event of this type published here already.
        val plain: VestaEvent = event.copy(replace = false, metadata = null, volatile = null)
        var retryMs: Long = historyCopyRetryMs
        while (true) {
            val copy = CopyInFlight(event, CompletableDeferred())
            copyInFlight = copy
            val error: ErrorMessage? = try {
                sendRaw(toPublish(plain))
                withTimeoutOrNull(COPY_REPLY_TIMEOUT_MS) { copy.reply.join() } ?: throw VestaException("No reply to a copied event")
                copy.reply.await()
            } finally {
                if (copyInFlight === copy) copyInFlight = null
            }
            if (error == null) {
                delay(historyCopyIntervalMs)
                return null
            }
            if (error.code == VestaErrorCodes.CHANNEL_NOT_PRIVATE || !classifyErrorCode(error.code).isTransient) return error
            delay(retryMs)
            retryMs = minOf(retryMs * 2, COPY_MAX_RETRY_MS)
        }
    }

    /** Replies to copied events are the SDK's own business: the app never published them now. */
    private suspend fun handleCopyReply(message: ServerMessage): Boolean {
        val copy: CopyInFlight = copyInFlight ?: return false
        when {
            message is AckMessage && message.eventId == copy.event.id -> {
                // Already stored under its original sequence; this records the position on the new relay.
                advanceSequence(message.channelId, message.sequence)
                localStore?.storeEvent(SequencedEvent(copy.event, message.sequence, nowTimestamp()))
                copy.reply.complete(null)
            }
            message is ErrorMessage && message.eventId == copy.event.id -> copy.reply.complete(message)
            else -> return false
        }
        return true
    }

    private suspend fun flushOutbox() {
        val store: ClientEventStore = localStore ?: return
        for (entry: OutboxEntry in store.getPendingOutbox()) {
            val channelId: String = entry.event.channelId
            if (sequences.isPrivate(channelId) && !sequences.mayBePrivateHere(channelId)) {
                // One notice per channel and connection, so the app learns that the channel must be re-created.
                if (heldChannels.add(channelId)) errorListeners.emit(notPrivate(channelId))
                continue
            }
            synchronized(lock) { pendingPublishes[entry.event.id] = entry.event }
            try {
                sendRaw(toPublish(entry.event))
                if (entry.event.volatile == true) {
                    // Relayed, never stored, never ACKed: there is nothing to wait for.
                    synchronized(lock) { pendingPublishes.remove(entry.event.id) }
                    store.markOutboxConfirmed(entry.event.id)
                } else {
                    store.markOutboxSent(entry.event.id)
                }
            } catch (_: VestaNotConnectedException) {
                // Socket dropped mid-flush: the rest stays in the outbox for the next WELCOME.
                synchronized(lock) { pendingPublishes.remove(entry.event.id) }
                return
            }
        }
    }

    private fun maybeApplyManifestEvent(channelId: String, event: VestaEvent) {
        val relayDirectory: RelayDirectory = relayDirectory ?: return
        if (channelId != relayDirectory.manifestChannel || event.eventType != RELAY_MANIFEST_EVENT_TYPE) return
        val manifest: RelayManifest = RelayManifest.fromJson(event.payload) ?: return
        if (!relayDirectory.tryApplyManifest(manifest)) return
        updateRelayCandidates(relayDirectory.resolveCandidates())
        manifestListeners.emit(manifest)
    }

    /** Decides which app namespace (if any) applies to [candidate], from the active override. */
    private fun resolveActiveNamespace(candidate: String) {
        val localAppId: String? = directory?.config?.appId
        val active: RelayOverride? = directory?.activeOverride
        val applies: Boolean = active != null && active.relay == candidate
        val namespace: String? = if (applies) active?.appId else null
        remoteAppId = if (namespace.isNullOrEmpty() || namespace == localAppId) null else namespace
        registerOnConnect = applies && active?.registerApp == true
    }

    /** After a register-first handshake: claim the namespace, then subscribe and flush as usual. */
    private suspend fun registerThenSubscribe() {
        val appId: String? = synchronized(lock) { remoteAppId } ?: relayDirectory?.config?.appId
        try {
            if (appId == null) throw VestaException("No app id to register")
            val pending: CompletableDeferred<Unit> = CompletableDeferred()
            synchronized(lock) { registration = pending }
            registerApp(appId)
            pending.await()
        } catch (error: kotlinx.coroutines.CancellationException) {
            throw error
        } catch (error: Exception) {
            val reason: String = error.message ?: error.toString()
            val fail: ((String) -> Unit)? = synchronized(lock) {
                registration = null
                probationFail
            }
            if (fail != null) fail(reason) else errorListeners.emit(ErrorMessage("REGISTER_APP_FAILED", reason))
            return
        }
        synchronized(lock) { registration = null }
        try {
            for (channelId: String in channels) {
                val last: Long = synchronized(lock) { lastSequences[channelId] ?: 0L }
                sendRaw(SubscribeMessage(channelId, last + 1))
            }
            val manifestChannel: String? = relayDirectory?.manifestChannel
            if (manifestChannel != null && !channels.contains(manifestChannel)) sendRaw(SubscribeMessage(manifestChannel, 0))
            synchronized(lock) { namespaceConfirmed = true }
            flushOutbox()
            startHistoryCopy()
        } catch (_: VestaNotConnectedException) {
            // Socket dropped mid-setup; the next connect repeats the handshake.
        }
    }

    private fun mapOutbound(message: ClientMessage): ClientMessage {
        val remote: String = synchronized(lock) { remoteAppId } ?: return message
        val local: String = relayDirectory?.config?.appId ?: return message
        val map: (String) -> String = { channelId: String -> remapChannel(channelId, local, remote) }
        return when (message) {
            is HelloMessage -> message.copy(
                channels = message.channels.map(map),
                lastSequences = message.lastSequences.mapKeys { map(it.key) },
                positions = message.positions.mapValues { epoch -> epoch.value.mapKeys { map(it.key) } },
            )
            is PublishMessage -> {
                val channelId: String = map(message.channelId)
                if (channelId == message.event.channelId) {
                    message.copy(channelId = channelId)
                } else {
                    var event: VestaEvent = message.event.copy(channelId = channelId, signature = null)
                    identity?.let { event = Signing.signEvent(event, it.privateKey) }
                    message.copy(channelId = channelId, event = event)
                }
            }
            is SubscribeMessage -> message.copy(channelId = map(message.channelId))
            is UnsubscribeMessage -> message.copy(channelId = map(message.channelId))
            is FetchMessage -> message.copy(channelId = map(message.channelId))
            is CreateChannelMessage -> message.copy(channelId = map(message.channelId))
            is GrantAccessMessage -> message.copy(channelId = map(message.channelId))
            is RevokeAccessMessage -> message.copy(channelId = map(message.channelId))
            is DeleteChannelMessage -> message.copy(channelId = map(message.channelId))
            is ProveMessage, is RegisterAppMessage -> message
        }
    }

    private fun mapInbound(message: ServerMessage): ServerMessage {
        val remote: String = synchronized(lock) { remoteAppId } ?: return message
        val local: String = relayDirectory?.config?.appId ?: return message
        val map: (String) -> String = { channelId: String -> remapChannel(channelId, remote, local) }
        return when (message) {
            is WelcomeMessage -> message.copy(
                channels = message.channels.map(map),
                latestSequences = message.latestSequences.mapKeys { map(it.key) },
                privateChannels = message.privateChannels.map(map),
            )
            is EventMessage -> message.copy(channelId = map(message.channelId), event = message.event.copy(channelId = map(message.event.channelId)))
            is EventsBatchMessage -> message.copy(
                channelId = map(message.channelId),
                events = message.events.map { it.copy(event = it.event.copy(channelId = map(it.event.channelId))) },
            )
            is AckMessage -> message.copy(channelId = map(message.channelId))
            is ErrorMessage -> if (message.channelId != null) message.copy(channelId = map(message.channelId)) else message
            is ChallengeMessage -> message
        }
    }

    private fun sendRaw(message: ClientMessage) {
        val attempt: Attempt? = synchronized(lock) { current }
        val socket: VestaSocket? = attempt?.socket
        if (attempt == null || !attempt.open || socket == null) throw VestaNotConnectedException()
        if (!socket.send(Protocol.encode(mapOutbound(toRelaySequences(message))))) throw VestaNotConnectedException()
    }

    private fun waitForOutcome(maxFailures: Int): CompletableDeferred<Boolean> {
        val outcome: CompletableDeferred<Boolean> = CompletableDeferred()
        var failures = 0
        lateinit var removeConnected: () -> Unit
        lateinit var removeFailed: () -> Unit
        val finish: (Boolean) -> Unit = { ok: Boolean ->
            removeConnected()
            removeFailed()
            outcome.complete(ok)
        }
        removeConnected = connectedListeners.add { finish(true) }
        removeFailed = attemptFailedListeners.add {
            failures++
            if (failures >= maxFailures) finish(false)
        }
        return outcome
    }

    private fun recordAttemptFailure(relay: String, reason: String) {
        val info: RelaysExhaustedInfo?
        synchronized(lock) {
            lastAttempts[relay] = reason
            consecutiveFailures++
            val threshold: Int = relayExhaustionPasses * relayCandidates.size
            info = if (autoReconnect && !exhaustionRaised && consecutiveFailures >= threshold) {
                exhaustionRaised = true
                RelaysExhaustedInfo(
                    attempts = relayCandidates.filter { lastAttempts.containsKey(it) }.map { RelayAttempt(it, lastAttempts.getValue(it)) },
                    passes = consecutiveFailures / relayCandidates.size,
                )
            } else {
                null
            }
        }
        attemptFailedListeners.emit(RelayAttempt(relay, reason))
        if (info != null) {
            exhaustedListeners.emit(info)
            for (listener: RelayRecoveryListener in recoveryListeners) listener.onRelaysExhausted(info)
        }
    }

    /** Best effort: remember verified federation peers so recovery has hints if every known relay dies. */
    private suspend fun refreshPeerCache(relay: String) {
        val relayDirectory: RelayDirectory = this.relayDirectory ?: return
        val cache: PeerCacheStore = relayDirectory.peerCache ?: return
        val baseUrl: String = FederationClient.toFederationBaseUrl(relay) ?: return
        try {
            val client: FederationClient = synchronized(lock) { federation ?: FederationClient(relayDirectory.config).also { federation = it } }
            val peers: List<DiscoveredRelay> = client.listAllRelays(baseUrl)
            if (peers.isNotEmpty()) cache.save(peers)
        } catch (error: kotlinx.coroutines.CancellationException) {
            throw error
        } catch (_: Exception) {
            // Cache refresh must never disturb a healthy connection.
        }
    }

    private fun scheduleReconnect() {
        cancelReconnect()
        val attempt: Int
        synchronized(lock) {
            reconnectAttempt++
            attempt = reconnectAttempt
        }
        val delayMs: Long = minOf(initialReconnectDelayMs * (1L shl minOf(attempt - 1, 30)), maxReconnectDelayMs)
        reconnectingListeners.emit(attempt)
        val job: Job = scope.launch {
            delay(delayMs)
            if (!synchronized(lock) { disposed }) connect()
        }
        synchronized(lock) { reconnectJob = job }
    }

    private fun cancelReconnect() {
        val job: Job? = synchronized(lock) { reconnectJob.also { reconnectJob = null } }
        job?.cancel()
    }
}
