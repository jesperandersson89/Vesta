package io.github.jesperandersson89.vesta

import java.util.TreeMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * Options for [createEncryptedChannel] / [openEncryptedChannel]. Channel keys are never sent to the relay:
 * members receive them from an admin they trust, sealed to their own X25519 key.
 */
public data class EncryptedChannelOptions(
    /** Where keys (and, for admins, member keys) live. Defaults to an [InMemoryChannelKeyStore]; use a persistent store for anything real. */
    val keyStore: ChannelKeyStore? = null,
    /**
     * Ed25519 public keys of the admins whose `vesta.channel-key` events this client trusts (no trust on first
     * use: compile them into the app or carry them in an invite). An admin's own key is added automatically
     * when [isAdmin] is set; a member must supply at least one.
     */
    val adminPublicKeys: List<ByteArray> = emptyList(),
    /** This identity is a channel admin: it answers key requests and can rotate the key. */
    val isAdmin: Boolean = false,
    /**
     * Admin-only hook to approve a key request. The relay already restricts publishing on a private channel to
     * members, so the default accepts every request; return false to hold a request back.
     */
    val approveKeyRequest: (suspend (ChannelKeyRequest) -> Boolean)? = null,
    /** Catch-up position for the subscription. Defaults to 0 so historical key grants are replayed. */
    val fromSequence: Long = 0,
    /** Always publish a key request on open, even when the store already holds keys. */
    val alwaysRequestKeys: Boolean = false,
    /** How long [createEncryptedChannel] waits for the relay's control ACK. */
    val createTimeoutMs: Long = 10_000,
    /** Client ids to grant access to when creating the channel; only used by [createEncryptedChannel]. */
    val members: List<String> = emptyList(),
)

/** A decrypted event: [event] carries the plaintext payload, [sealed] the original ciphertext event. */
public data class DecryptedEvent(
    val event: SequencedEvent,
    val sealed: SequencedEvent,
)

/** An event that could not be decrypted with the key it names (tampering, a stale key or a malformed envelope). */
public class DecryptFailure(public val sealed: SequencedEvent, public val error: Throwable) {
    override fun toString(): String = "DecryptFailure(sequence=${sealed.sequence}, error=${error.message})"
}

/**
 * An end-to-end encrypted channel on a [VestaConnection] (PLANNING #33 phase C; see `docs/encryption.md`).
 * Encrypts on [publish], decrypts incoming events into [events] (payload replaced by the plaintext; the original
 * ciphertext event is [DecryptedEvent.sealed]), requests keys from an admin when it has none, buffers events
 * whose epoch key has not arrived and, when opened as admin, answers key requests and rotates keys. The relay
 * never sees a key.
 *
 * Create one with [createEncryptedChannel] or [openEncryptedChannel]. Every flow delivers everything that
 * happens after you start collecting and never drops; it does not replay what was decrypted earlier, so start
 * collecting [events] right after opening (history is delivered as the keys arrive).
 */
public class EncryptedChannel internal constructor(
    private val connection: VestaConnection,
    private val identity: VestaIdentity,
    public val channelId: String,
    private val options: EncryptedChannelOptions,
) : AutoCloseable {
    private class Inbound(val events: List<SequencedEvent>, val live: Boolean)

    private val lock: Any = Any()
    private val adminLock: Mutex = Mutex()
    private val store: ChannelKeyStore = options.keyStore ?: InMemoryChannelKeyStore()
    private val keyPair: ChannelKeyPair = ChannelKeyPair.fromIdentity(identity)
    private val adminKeys: List<ByteArray>
    private val keys: MutableMap<Int, ChannelKey> = HashMap()
    private val pending: MutableMap<Int, TreeMap<Long, SequencedEvent>> = HashMap()
    private val grantedEpochs: MutableMap<String, Int> = HashMap()
    private val keyReady: CompletableDeferred<Unit> = CompletableDeferred()

    private val eventListeners: ListenerSet<DecryptedEvent> = ListenerSet()
    private val failureListeners: ListenerSet<DecryptFailure> = ListenerSet()
    private val keyAvailableListeners: ListenerSet<Int> = ListenerSet()
    private val keyGrantedListeners: ListenerSet<ChannelKeyRequest> = ListenerSet()

    private val inbound: Channel<Inbound> = Channel(Channel.UNLIMITED)
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val removeEventHook: () -> Unit
    private val removeBatchHook: () -> Unit

    init {
        val trusted: MutableList<ByteArray> = options.adminPublicKeys.toMutableList()
        if (options.isAdmin && trusted.none { it.contentEquals(identity.publicKey) }) trusted += identity.publicKey
        require(options.isAdmin || trusted.isNotEmpty()) { "A member must be given at least one admin public key to trust." }
        adminKeys = trusted

        scope.launch {
            for (item: Inbound in inbound) {
                try {
                    process(item.events, item.live)
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    if (!item.live) failureListeners.emit(DecryptFailure(item.events[0], error))
                }
            }
        }
        removeEventHook = connection.onEvent { message: EventMessage ->
            if (message.channelId == channelId) {
                inbound.trySend(Inbound(listOf(SequencedEvent(message.event, message.sequence, message.receivedAt)), true))
            }
        }
        removeBatchHook = connection.onBatch { message: EventsBatchMessage ->
            if (message.channelId == channelId && message.events.isNotEmpty()) inbound.trySend(Inbound(message.events, false))
        }
    }

    /** Whether this client acts as a channel admin. */
    public val isAdmin: Boolean get() = options.isAdmin

    /** The newest epoch this client holds a key for, or null before the first key arrives. */
    public val currentEpoch: Int? get() = synchronized(lock) { keys.keys.maxOrNull() }

    /** True once at least one epoch key is held. */
    public val hasKeys: Boolean get() = synchronized(lock) { keys.isNotEmpty() }

    /** Every app event on the channel once decrypted, in sequence order per epoch. */
    public val events: Flow<DecryptedEvent> get() = eventListeners.asFlow()

    /** An event could not be decrypted with the key it names. */
    public val decryptFailures: Flow<DecryptFailure> get() = failureListeners.asFlow()

    /** A new epoch key became available (received from an admin, or created locally). */
    public val keyAvailable: Flow<Int> get() = keyAvailableListeners.asFlow()

    /** Admin only: a key request was answered. */
    public val keyGranted: Flow<ChannelKeyRequest> get() = keyGrantedListeners.asFlow()

    internal fun onEvent(listener: (DecryptedEvent) -> Unit): () -> Unit = eventListeners.add(listener)

    internal fun onDecryptFailed(listener: (DecryptFailure) -> Unit): () -> Unit = failureListeners.add(listener)

    internal fun onKeyAvailable(listener: (Int) -> Unit): () -> Unit = keyAvailableListeners.add(listener)

    internal fun onKeyGranted(listener: (ChannelKeyRequest) -> Unit): () -> Unit = keyGrantedListeners.add(listener)

    /** Waits until a key is available (returns at once when one already is); throws [VestaException] on timeout. */
    public suspend fun waitForKey(timeoutMs: Long = 10_000) {
        if (hasKeys) return
        withTimeoutOrNull(timeoutMs) { keyReady.await() } ?: throw VestaException("Timed out waiting for a channel key.")
    }

    internal suspend fun initialize() {
        for (key: ChannelKey in store.loadKeys(channelId)) addKey(key, false)
        connection.subscribe(channelId, options.fromSequence)
        if (!isAdmin && (options.alwaysRequestKeys || !hasKeys)) {
            connection.publish(ChannelKeyEvents.buildKeyRequest(identity, channelId, keyPair))
        }
    }

    /** Admin only: creates and stores the first epoch key. */
    internal suspend fun createInitialKey() {
        val key: ChannelKey = ChannelCrypto.generateChannelKey(1)
        store.saveKey(channelId, key)
        addKey(key, true)
    }

    /**
     * Encrypts [payload] under the newest key and publishes it; the signature covers the ciphertext envelope.
     * Application event types must not start with the reserved `vesta.` prefix. Throws when no key is held yet.
     */
    public suspend fun publish(
        eventType: String,
        payload: JsonElement,
        replace: Boolean = false,
        metadata: JsonObject? = null,
        parentId: String? = null,
    ): VestaEvent {
        require(!eventType.startsWith("vesta.")) { "Application events on an encrypted channel must not use the reserved 'vesta.' prefix." }
        val key: ChannelKey = synchronized(lock) { keys.maxByOrNull { it.key }?.value }
            ?: throw IllegalStateException("No channel key yet; await waitForKey() before publishing.")
        val id: String = newEventId()
        val envelope: JsonObject = ChannelCrypto.encryptPayload(key, channelId, id, eventType, payload)
        val event: VestaEvent = Signing.signEvent(
            VestaEvent(
                id = id,
                channelId = channelId,
                timestamp = nowTimestamp(),
                clientId = identity.clientId,
                eventType = eventType,
                payload = envelope,
                parentId = parentId,
                replace = replace,
                metadata = metadata,
            ),
            identity.privateKey,
        )
        connection.publish(event)
        return event
    }

    /** Admin only: starts a new epoch and seals it (only it) to every member in the store. */
    public suspend fun rotateKey() {
        requireAdmin()
        adminLock.withLock {
            val key: ChannelKey = ChannelCrypto.generateChannelKey((currentEpoch ?: 0) + 1)
            store.saveKey(channelId, key)
            addKey(key, true)
            for ((clientId: String, x25519: ByteArray) in store.loadMembers(channelId)) publishGrant(clientId, x25519, listOf(key))
        }
    }

    /**
     * Admin only: revokes the member on the relay (fire and forget, like the other SDKs: a refusal arrives on
     * [VestaConnection.errors]), forgets its key and rotates so it cannot read new events.
     */
    public suspend fun removeMember(clientId: String) {
        requireAdmin()
        connection.revokeAccess(channelId, clientId)
        store.removeMember(channelId, clientId)
        synchronized(lock) { grantedEpochs.remove(clientId) }
        rotateKey()
    }

    /** Stops listening on the connection; keys stay in the store. */
    override fun close() {
        removeEventHook()
        removeBatchHook()
        inbound.close()
        scope.cancel()
    }

    private suspend fun process(events: List<SequencedEvent>, live: Boolean) {
        // Pass 1: grants first, so a historical request that was already answered is not answered again.
        for (sequenced: SequencedEvent in events) {
            if (sequenced.event.eventType != ChannelKeyEvents.KEY_GRANT_EVENT_TYPE) continue
            val grant: ChannelKeyGrant = ChannelKeyEvents.tryParseKeyGrant(sequenced.event, adminKeys) ?: continue
            noteGranted(grant.recipientClientId, grant.keys.maxOf { it.epoch })
            if (grant.recipientClientId == identity.clientId) openGrant(grant.keys)
        }
        // Pass 2: requests (admin only).
        if (isAdmin) {
            for (sequenced: SequencedEvent in events) {
                if (sequenced.event.eventType != ChannelKeyEvents.KEY_REQUEST_EVENT_TYPE) continue
                val request: ChannelKeyRequest = ChannelKeyEvents.tryParseKeyRequest(sequenced.event) ?: continue
                if (request.clientId == identity.clientId) continue
                answerRequest(request)
            }
        }
        // Pass 3: app events, in order.
        for (sequenced: SequencedEvent in events) {
            if (sequenced.event.eventType.startsWith("vesta.")) continue
            deliver(sequenced)
        }
    }

    private suspend fun openGrant(sealedKeys: List<SealedChannelKey>) {
        for (sealedKey: SealedChannelKey in sealedKeys) {
            if (synchronized(lock) { keys.containsKey(sealedKey.epoch) }) continue
            val key: ChannelKey = try {
                ChannelCrypto.openKey(sealedKey, channelId, identity.clientId, keyPair)
            } catch (_: ChannelCryptoException) {
                continue
            }
            store.saveKey(channelId, key)
            addKey(key, true)
        }
    }

    private suspend fun answerRequest(request: ChannelKeyRequest) {
        val approve: (suspend (ChannelKeyRequest) -> Boolean)? = options.approveKeyRequest
        if (approve != null && !approve(request)) return
        adminLock.withLock {
            store.saveMember(channelId, request.clientId, request.x25519PublicKey)
            val current: Int = currentEpoch ?: return
            if (synchronized(lock) { grantedEpochs[request.clientId] ?: -1 } >= current) return
            val held: List<ChannelKey> = synchronized(lock) { keys.values.sortedBy { it.epoch } }
            publishGrant(request.clientId, request.x25519PublicKey, held)
            keyGrantedListeners.emit(request)
        }
    }

    private suspend fun publishGrant(recipientClientId: String, recipientX25519: ByteArray, held: List<ChannelKey>) {
        val sealedKeys: List<SealedChannelKey> = held.map { ChannelCrypto.sealKey(it, channelId, recipientClientId, recipientX25519) }
        noteGranted(recipientClientId, held.maxOf { it.epoch })
        connection.publish(ChannelKeyEvents.buildKeyGrant(identity, channelId, recipientClientId, sealedKeys))
    }

    private fun noteGranted(recipientClientId: String, epoch: Int) {
        synchronized(lock) {
            if ((grantedEpochs[recipientClientId] ?: -1) < epoch) grantedEpochs[recipientClientId] = epoch
        }
    }

    // Decrypting and emitting happen under the lock, so concurrent key arrivals cannot reorder delivery.
    private fun deliver(sequenced: SequencedEvent) {
        val epoch: Int = try {
            ChannelCrypto.readEpoch(sequenced.event.payload)
        } catch (error: ChannelCryptoException) {
            failureListeners.emit(DecryptFailure(sequenced, error))
            return
        }
        synchronized(lock) {
            val key: ChannelKey? = keys[epoch]
            if (key == null) {
                pending.getOrPut(epoch) { TreeMap() }[sequenced.sequence] = sequenced
            } else {
                decrypt(sequenced, key)
            }
        }
    }

    private fun decrypt(sequenced: SequencedEvent, key: ChannelKey) {
        val plaintext: JsonElement = try {
            ChannelCrypto.decryptPayload(key, channelId, sequenced.event.id, sequenced.event.eventType, sequenced.event.payload)
        } catch (error: Exception) {
            failureListeners.emit(DecryptFailure(sequenced, error))
            return
        }
        val event: SequencedEvent = sequenced.copy(event = sequenced.event.copy(payload = plaintext))
        eventListeners.emit(DecryptedEvent(event, sequenced))
    }

    private fun addKey(key: ChannelKey, announce: Boolean) {
        synchronized(lock) {
            keys[key.epoch] = key
            keyReady.complete(Unit)
            if (announce) keyAvailableListeners.emit(key.epoch)
            pending.remove(key.epoch)?.values?.forEach { decrypt(it, key) }
        }
    }

    private fun requireAdmin() {
        check(isAdmin) { "Only a channel admin (EncryptedChannelOptions.isAdmin) can do this." }
    }
}
