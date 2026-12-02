package io.github.jesperandersson89.timecapsule.data

import io.github.jesperandersson89.vesta.AckMessage
import io.github.jesperandersson89.vesta.Base64Url
import io.github.jesperandersson89.vesta.ChannelKeyPair
import io.github.jesperandersson89.vesta.ChannelVisibility
import io.github.jesperandersson89.vesta.ClientEventStore
import io.github.jesperandersson89.vesta.ConnectionState
import io.github.jesperandersson89.vesta.DeviceGroups
import io.github.jesperandersson89.vesta.ErrorMessage
import io.github.jesperandersson89.vesta.OkHttpSocketFactory
import io.github.jesperandersson89.vesta.RecoveryPhrase
import io.github.jesperandersson89.vesta.RecoveryPhraseException
import io.github.jesperandersson89.vesta.SequencedEvent
import io.github.jesperandersson89.vesta.ServerMessage
import io.github.jesperandersson89.vesta.VestaConnection
import io.github.jesperandersson89.vesta.VestaConnectionOptions
import io.github.jesperandersson89.vesta.VestaEvent
import io.github.jesperandersson89.vesta.VestaIdentity
import io.github.jesperandersson89.vesta.VestaNotConnectedException
import io.github.jesperandersson89.vesta.VestaSocketFactory
import io.github.jesperandersson89.vesta.createEvent
import java.security.SecureRandom
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject

/**
 * Everything the app does with Vesta, free of Android classes so it runs in JVM tests against a real relay.
 *
 * While an account exists on this phone one [Runtime] runs: a [VestaConnection] (as this phone's own key) with an
 * offline-first local store, an in-memory copy of every followed channel, and [CapsuleBook] recomputed whenever an
 * event arrives or the clock ticks. The book says which channels to follow next and which shares are due, and the
 * runtime acts on that.
 */
class CapsuleRepository(
    private val scope: CoroutineScope,
    private val vault: AccountVault,
    private val storeFactory: (clientId: String) -> ClientEventStore,
    private val discardStore: (clientId: String) -> Unit = {},
    private val socketFactory: VestaSocketFactory = OkHttpSocketFactory(),
    private val clock: () -> Instant = Instant::now,
    private val reminders: Reminders = Reminders.None,
    private val tickMs: Long = 15_000,
) {
    private val uiState: MutableStateFlow<CapsuleUiState> = MutableStateFlow(CapsuleUiState())
    val state: StateFlow<CapsuleUiState> = uiState.asStateFlow()

    private val messageFlow: MutableSharedFlow<String> = MutableSharedFlow(extraBufferCapacity = 16)

    /** One-off notices for the UI (relay limits, unexpected relay errors). */
    val messages: SharedFlow<String> = messageFlow.asSharedFlow()

    @Volatile
    private var runtime: Runtime? = null
    private val lifecycle: Mutex = Mutex()
    private val random: SecureRandom = SecureRandom()

    // ── Account ──────────────────────────────────────────────────────────────

    /** Resumes the account saved on this phone, if any. Works offline: cached capsules show straight away. */
    suspend fun restoreSession(): Boolean = lifecycle.withLock {
        val account: Account = vault.load() ?: return false
        start(account)
        true
    }

    /** Step 1 of setup, offline: a phone key and a recovery seed, shown as 24 words. Nothing is published yet. */
    fun beginSetup(name: String): PendingSetup {
        val clean: String = validName(name)
        val seed = ByteArray(32).also { random.nextBytes(it) }
        try {
            return PendingSetup(clean, seed, VestaIdentity.generate())
        } finally {
            seed.fill(0)
        }
    }

    /**
     * Step 2, once the phrase is written down: the recovery identity founds my device group and vouches for this
     * phone, signs my contact card, and is then forgotten. Needs the server once.
     */
    suspend fun finishSetup(relayUrl: String, pending: PendingSetup) {
        lifecycle.withLock {
            stop(discard = false)
            val seed: ByteArray = pending.seed()
            try {
                val paper: VestaIdentity = VestaIdentity.fromPrivateKey(seed)
                val groupId: String = CapsuleProtocol.groupIdOf(seed)
                val inbox: ChannelKeyPair = CapsuleProtocol.inboxOf(seed)
                asIdentity(relayUrl, paper) { session: OneShot ->
                    if (session.fetch(DeviceGroups.deviceGroupChannel(groupId)).isNotEmpty()) {
                        throw CapsuleException("This recovery phrase is already in use. Use \"I have a recovery phrase\" instead.")
                    }
                    session.publish(DeviceGroups.buildAnnounce(paper, groupId, "Recovery phrase"))
                    session.publish(DeviceGroups.buildLink(paper, groupId, pending.phone.publicKey, "phone"))
                    session.claimPublic(CapsuleProtocol.mailboxChannel(groupId))
                }
                val person = Person(groupId, pending.name, Base64Url.encode(inbox.publicKey), paper.publicKeyB64)
                val account = Account(relayUrl, person, pending.phone, inbox.exportPrivateKey(), CapsuleProtocol.encodeCard(person, paper))
                vault.save(account)
                pending.wipe()
                start(account)
            } finally {
                seed.fill(0)
            }
        }
    }

    /**
     * A new phone from the recovery phrase: the recovery identity comes back (same seed, still the group's founder),
     * vouches for this phone and removes every other phone, which is how a lost phone stops counting. My contacts
     * and capsules come back from my mailbox.
     */
    suspend fun restore(relayUrl: String, phrase: String, name: String) {
        lifecycle.withLock {
            val clean: String = validName(name)
            val seed: ByteArray = try {
                RecoveryPhrase.toSeed(phrase)
            } catch (e: RecoveryPhraseException) {
                throw CapsuleException(e.message ?: "That is not a valid recovery phrase.")
            }
            stop(discard = false)
            try {
                val paper: VestaIdentity = VestaIdentity.fromPrivateKey(seed)
                val groupId: String = CapsuleProtocol.groupIdOf(seed)
                val inbox: ChannelKeyPair = CapsuleProtocol.inboxOf(seed)
                val phone: VestaIdentity = VestaIdentity.generate()
                asIdentity(relayUrl, paper) { session: OneShot ->
                    val members: Map<String, GroupMember> = GroupVerifier.members(groupId, paper.publicKey, session.fetch(DeviceGroups.deviceGroupChannel(groupId)))
                        ?: throw CapsuleException("No time capsule account uses this recovery phrase on this server.")
                    session.publish(DeviceGroups.buildLink(paper, groupId, phone.publicKey, "restored phone"))
                    for ((clientId: String, member: GroupMember) in members) {
                        if (clientId != paper.clientId && member.removedAt == null) {
                            session.publish(DeviceGroups.buildUnlink(paper, groupId, member.publicKey, "replaced by a restored phone"))
                        }
                    }
                    session.claimPublic(CapsuleProtocol.mailboxChannel(groupId))
                }
                val person = Person(groupId, clean, Base64Url.encode(inbox.publicKey), paper.publicKeyB64)
                val account = Account(relayUrl, person, phone, inbox.exportPrivateKey(), CapsuleProtocol.encodeCard(person, paper))
                vault.save(account)
                start(account)
            } finally {
                seed.fill(0)
            }
        }
    }

    /** Removes the account from this phone. Only the recovery phrase can bring it back. */
    suspend fun forgetThisPhone() {
        lifecycle.withLock {
            stop(discard = true)
            vault.clear()
            reminders.cancelAll()
        }
    }

    // ── Contacts ─────────────────────────────────────────────────────────────

    /** Adds a friend from their card. Kept as a sealed note in my own mailbox, so my phrase restores it. */
    suspend fun addContact(code: String): Person {
        val rt: Runtime = active()
        val person: Person = CapsuleProtocol.decodeCard(code) ?: throw CapsuleException("That is not a valid contact card.")
        if (person.groupId == rt.me.groupId) throw CapsuleException("That is your own card.")
        rt.emit(
            CapsuleProtocol.mailboxChannel(rt.me.groupId),
            CapsuleProtocol.NOTE,
            CapsuleProtocol.notePayload(Note.ContactSaved(code.trim()), rt.me.person),
        )
        return person
    }

    // ── Capsules ─────────────────────────────────────────────────────────────

    /**
     * Seals and sends a capsule: a random content key encrypts the letter, the key is split into one Shamir share per
     * recipient, and each recipient's envelope (date, title, recipients, their share) is sealed to their inbox key.
     * Needs the server: the capsule channel must be created and the capsule confirmed before anyone is told.
     */
    suspend fun sendCapsule(draft: Draft): String {
        val rt: Runtime = active()
        val title: String = draft.title.trim().ifEmpty { throw CapsuleException("Give the capsule a title.") }
        if (title.length > CapsuleProtocol.MAX_TITLE) throw CapsuleException("Keep the title under ${CapsuleProtocol.MAX_TITLE} characters.")
        val text: String = draft.text.trim().ifEmpty { throw CapsuleException("Write something first.") }
        if (text.length > CapsuleProtocol.MAX_TEXT) throw CapsuleException("A letter can be at most ${CapsuleProtocol.MAX_TEXT} characters.")
        if (draft.openAt.isBefore(clock().plusSeconds(CapsuleProtocol.MIN_OPEN_DELAY_SECONDS))) {
            throw CapsuleException("Pick an opening time at least a minute from now.")
        }
        val contacts: Map<String, Contact> = rt.contacts().associateBy { it.person.groupId }
        val others: List<Person> = draft.recipients.distinct().map { groupId: String ->
            val contact: Contact = contacts[groupId] ?: throw CapsuleException("Unknown recipient.")
            if (contact.verified != true) throw CapsuleException("${contact.person.name}'s card is not verified yet. Try again once you are online.")
            contact.person
        }
        val recipients: List<Person> = (if (draft.includeMe) listOf(rt.me.person) else emptyList()) + others
        if (recipients.isEmpty()) throw CapsuleException("Choose at least one recipient.")
        if (recipients.size == 1 && !draft.includeMe) {
            // With one share the share *is* the key: that friend could open it any time. Two key holders, at least.
            throw CapsuleException("Include yourself or a second friend: with a single recipient they could open it alone.")
        }
        val n: Int = recipients.size
        if (draft.threshold !in 1..n || (n > 1 && draft.threshold < 2)) {
            throw CapsuleException("With $n recipients, between 2 and $n of them must come together to open it.")
        }

        val capsuleId: String = UUID.randomUUID().toString()
        val payload: JsonObject = CapsuleProtocol.buildCapsule(capsuleId, title, text, draft.openAt, rt.me.person, recipients, draft.threshold)

        val channel: String = CapsuleProtocol.capsuleChannel(capsuleId)
        rt.control(channel) { rt.conn.createChannel(channel, ChannelVisibility.BROADCAST) }
        // Created now as public (anyone may release into it), so nobody who learns the id can lock it for years.
        val releases: String = CapsuleProtocol.releaseChannel(capsuleId)
        rt.control(releases) { rt.conn.createChannel(releases, ChannelVisibility.PUBLIC) }
        rt.publishConfirmed(createEvent(channel, rt.account.phone, CapsuleProtocol.CAPSULE, payload))
        for (person: Person in recipients) {
            rt.emit(CapsuleProtocol.mailboxChannel(person.groupId), CapsuleProtocol.NOTE, CapsuleProtocol.notePayload(Note.CapsuleArrived(capsuleId), person))
        }
        return capsuleId
    }

    // ── Internals ────────────────────────────────────────────────────────────

    /** Re-evaluates dates now (the app came to the foreground): due shares are released, open capsules open. */
    fun refresh() {
        runtime?.recompute()
    }

    private fun active(): Runtime = runtime ?: throw CapsuleException("Set up the app first.")

    private fun validName(name: String): String {
        val clean: String = name.trim()
        if (clean.isEmpty()) throw CapsuleException("Enter your name: it is how friends see you.")
        if (clean.length > CapsuleProtocol.MAX_NAME) throw CapsuleException("Keep your name under ${CapsuleProtocol.MAX_NAME} characters.")
        return clean
    }

    private fun start(account: Account): Runtime {
        val rt = Runtime(account)
        runtime = rt
        rt.begin()
        return rt
    }

    private suspend fun stop(discard: Boolean) {
        val rt: Runtime = runtime ?: return
        runtime = null
        rt.close()
        (rt.store as? AutoCloseable)?.close()
        if (discard) discardStore(rt.account.phone.clientId)
        uiState.value = CapsuleUiState()
    }

    /** A short-lived connection as another identity (the recovery key), for setup and restore. */
    private suspend fun <T> asIdentity(relayUrl: String, identity: VestaIdentity, block: suspend (OneShot) -> T): T {
        val conn = VestaConnection(
            VestaConnectionOptions(channels = emptyList(), serverUrl = relayUrl, identity = identity, socketFactory = socketFactory, autoReconnect = false),
        )
        val replies = Replies(scope, conn)
        try {
            conn.connect()
            try {
                withTimeout(CONNECT_TIMEOUT_MS) { conn.state.first { it == ConnectionState.CONNECTED } }
            } catch (_: TimeoutCancellationException) {
                throw CapsuleException("Could not reach the server. Check your internet connection and try again.")
            }
            return block(OneShot(conn, replies))
        } finally {
            replies.close()
            conn.dispose()
        }
    }

    private class OneShot(val conn: VestaConnection, val replies: Replies) {
        suspend fun fetch(channel: String): List<SequencedEvent> = try {
            conn.fetchAll(channel)
        } catch (_: TimeoutCancellationException) {
            throw CapsuleException("The server did not answer in time. Try again.")
        }

        suspend fun publish(event: VestaEvent) = replies.publishConfirmed(event)

        /** Creates [channel] as public before anyone else can create it as private or broadcast and lock us out. */
        suspend fun claimPublic(channel: String) = replies.control(channel, ignore = setOf("CHANNEL_EXISTS")) {
            conn.createChannel(channel, ChannelVisibility.PUBLIC)
        }
    }

    /** Relay replies collected from the moment a connection exists, so a request cannot miss its ACK. */
    private class Replies(scope: CoroutineScope, private val conn: VestaConnection) {
        private val flow: MutableSharedFlow<ServerMessage> = MutableSharedFlow(extraBufferCapacity = 64)
        private val scope: CoroutineScope = scope
        private val jobs: List<Job> = listOf(
            scope.launch(start = CoroutineStart.UNDISPATCHED) { conn.acks.collect { flow.emit(it) } },
            scope.launch(start = CoroutineStart.UNDISPATCHED) { conn.errors.collect { flow.emit(it) } },
        )

        fun close() = jobs.forEach { it.cancel() }

        suspend fun publishConfirmed(event: VestaEvent) {
            val reply: ServerMessage = request({ (it is AckMessage && it.eventId == event.id) || (it is ErrorMessage && it.eventId == event.id) }) {
                conn.publish(event)
            }
            if (reply is ErrorMessage) throw CapsuleException("The server refused it (${reply.code}): ${reply.message}")
        }

        /** A control request (create channel): waits for the relay's ACK or its error for that channel. */
        suspend fun control(channel: String, ignore: Set<String> = emptySet(), send: () -> Unit) {
            val reply: ServerMessage = request(
                { (it is AckMessage && it.isControl && it.channelId == channel) || (it is ErrorMessage && (it.channelId == null || it.channelId == channel)) },
            ) { send() }
            if (reply is ErrorMessage && reply.code !in ignore) throw CapsuleException("The server refused it (${reply.code}): ${reply.message}")
        }

        private suspend fun request(match: (ServerMessage) -> Boolean, send: suspend () -> Unit): ServerMessage {
            if (!conn.isConnected) throw CapsuleException("You are offline. Try again once you are connected.")
            val result: CompletableDeferred<ServerMessage> = CompletableDeferred()
            val listener: Job = scope.launch(start = CoroutineStart.UNDISPATCHED) { result.complete(flow.first { match(it) }) }
            try {
                send()
                return withTimeout(REQUEST_TIMEOUT_MS) { result.await() }
            } catch (_: TimeoutCancellationException) {
                throw CapsuleException("The server did not answer in time. Try again.")
            } finally {
                listener.cancel()
            }
        }
    }

    private inner class Runtime(val account: Account) {
        val me: Me = Me(account.person, ChannelKeyPair.fromPrivateKey(account.inboxPrivateKey))
        val store: ClientEventStore = storeFactory(account.phone.clientId)
        val conn: VestaConnection = VestaConnection(
            VestaConnectionOptions(
                channels = emptyList(),
                serverUrl = account.relayUrl,
                identity = account.phone,
                localStore = store,
                socketFactory = socketFactory,
            ),
        )
        private val replies: Replies = Replies(scope, conn)
        val jobs: MutableList<Job> = java.util.concurrent.CopyOnWriteArrayList()

        fun close() {
            jobs.forEach { it.cancel() }
            replies.close()
            conn.dispose()
        }

        private val lock = Any()

        // Serialises computations so an older book can never be published after a newer one.
        private val computeLock = Any()
        private val channels: MutableMap<String, LinkedHashMap<String, SequencedEvent>> = HashMap()
        private val followed: MutableSet<String> = ConcurrentHashMap.newKeySet()
        private val releasing: MutableSet<String> = ConcurrentHashMap.newKeySet()
        private val reminded: MutableSet<String> = ConcurrentHashMap.newKeySet()

        @Volatile
        private var book: Book = Book(emptyList(), emptyList(), emptySet(), emptyList())

        fun contacts(): List<Contact> = book.contacts

        fun begin() {
            jobs += scope.launch { conn.events.collect { add(SequencedEvent(it.event, it.sequence, it.receivedAt)) } }
            jobs += scope.launch { conn.eventBatches.collect { batch -> batch.events.forEach { add(it, recompute = false) }; recompute() } }
            jobs += scope.launch { conn.errors.collect { onError(it) } }
            jobs += scope.launch { conn.limits.collect { messageFlow.tryEmit("The server is limiting this app right now (${it.code}).") } }
            jobs += scope.launch { conn.state.collect { publishState() } }
            jobs += scope.launch {
                while (isActive) {
                    delay(tickMs)
                    recompute()
                }
            }
            recompute()
            conn.connect()
        }

        /** Holds the channel: replays what this phone already has, then follows it from there. */
        private fun follow(channel: String) {
            if (!followed.add(channel)) return
            jobs += scope.launch {
                var from = 0L
                while (true) {
                    val page: List<SequencedEvent> = store.getEvents(channel, from, REPLAY_PAGE)
                    if (page.isEmpty()) break
                    page.forEach { add(it, recompute = false) }
                    from = page.last().sequence + 1
                }
                val last: Long = store.getLatestSequence(channel)
                conn.updateSequence(channel, last)
                try {
                    conn.subscribe(channel, last + 1)
                } catch (_: VestaNotConnectedException) {
                    // The channel is in the connection's list now; the next handshake catches it up.
                }
                recompute()
            }
        }

        private fun add(event: SequencedEvent, recompute: Boolean = true) {
            synchronized(lock) {
                val events: LinkedHashMap<String, SequencedEvent> = channels.getOrPut(event.event.channelId) { LinkedHashMap() }
                val known: SequencedEvent? = events[event.event.id]
                // A local copy (not yet sequenced) is replaced by the relay's; a relay copy is never replaced.
                if (known == null || known.sequence == LOCAL) events[event.event.id] = event
            }
            if (recompute) recompute()
        }

        private fun events(channel: String): List<SequencedEvent> = synchronized(lock) {
            channels[channel]?.values?.sortedBy { it.sequence } ?: emptyList()
        }

        fun recompute() = synchronized(computeLock) {
            val next: Book = CapsuleBook.compute(me, ::events, clock())
            book = next
            next.channels.forEach { follow(it) }
            for (envelope: Envelope in next.dueReleases) {
                if (!releasing.add(envelope.capsuleId)) continue
                scope.launch {
                    emit(CapsuleProtocol.releaseChannel(envelope.capsuleId), CapsuleProtocol.RELEASE, CapsuleProtocol.releasePayload(envelope, me.groupId))
                }
            }
            val now: Instant = clock()
            for (capsule: CapsuleView in next.capsules) {
                if (capsule.status == CapsuleStatus.SEALED && capsule.openAt.isAfter(now) && reminded.add(capsule.id)) reminders.schedule(capsule)
            }
            publishState()
        }

        /** Signs an event, keeps it locally straight away, and publishes it (or queues it in the outbox when offline). */
        suspend fun emit(channel: String, type: String, payload: JsonObject): VestaEvent {
            val event: VestaEvent = createEvent(channel, account.phone, type, payload)
            add(SequencedEvent(event, LOCAL, ""))
            conn.publish(event)
            return event
        }

        suspend fun publishConfirmed(event: VestaEvent) {
            replies.publishConfirmed(event)
            add(SequencedEvent(event, LOCAL, ""))
        }

        suspend fun control(channel: String, send: () -> Unit) = replies.control(channel, send = send)

        private fun onError(error: ErrorMessage) {
            when (error.code) {
                "CHANNEL_EXISTS" -> Unit
                // Someone else's capsule channel I cannot write to, or a stale subscription: nothing for the user.
                "ACCESS_DENIED" -> if (error.eventId != null) messageFlow.tryEmit("The server refused an update: ${error.message}")
                else -> messageFlow.tryEmit("${error.code}: ${error.message}")
            }
        }

        fun publishState() {
            if (runtime !== this) return
            val current: Book = book
            uiState.value = CapsuleUiState(
                me = account.person,
                card = account.card,
                connection = conn.state.value,
                contacts = current.contacts,
                capsules = current.capsules,
            )
        }
    }

    private companion object {
        /** Sequence of an event this phone wrote that the relay has not echoed yet: sorts after everything it has. */
        const val LOCAL: Long = Long.MAX_VALUE
        const val CONNECT_TIMEOUT_MS: Long = 15_000
        const val REQUEST_TIMEOUT_MS: Long = 10_000
        const val REPLAY_PAGE: Int = 500
    }
}
