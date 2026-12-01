package io.github.jesperandersson89.vestatodo.data

import io.github.jesperandersson89.vesta.AckMessage
import io.github.jesperandersson89.vesta.ChannelRole
import io.github.jesperandersson89.vesta.ChannelVisibility
import io.github.jesperandersson89.vesta.ClientEventStore
import io.github.jesperandersson89.vesta.ConnectionState
import io.github.jesperandersson89.vesta.ErrorMessage
import io.github.jesperandersson89.vesta.IdentityBackupOptions
import io.github.jesperandersson89.vesta.OkHttpSocketFactory
import io.github.jesperandersson89.vesta.RelayBackup
import io.github.jesperandersson89.vesta.SequencedEvent
import io.github.jesperandersson89.vesta.ServerMessage
import io.github.jesperandersson89.vesta.VestaConnection
import io.github.jesperandersson89.vesta.VestaConnectionOptions
import io.github.jesperandersson89.vesta.VestaEvent
import io.github.jesperandersson89.vesta.VestaException
import io.github.jesperandersson89.vesta.VestaIdentity
import io.github.jesperandersson89.vesta.VestaNotConnectedException
import io.github.jesperandersson89.vesta.VestaSocketFactory
import io.github.jesperandersson89.vesta.createEvent
import io.github.jesperandersson89.vesta.recoverIdentity
import io.github.jesperandersson89.vesta.restoreIdentity
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** What survives an app restart: where to connect, who I am and my key. The password is never stored. */
data class StoredSession(val relayUrl: String, val username: String, val identity: VestaIdentity)

interface IdentityVault {
    fun load(): StoredSession?

    fun save(session: StoredSession)

    fun clear()
}

/**
 * Everything the app does with Vesta, free of Android classes so it can be unit-tested on the JVM.
 *
 * One [Runtime] exists while someone is signed in: a [VestaConnection] with an offline-first local store, the
 * projections that turn channel events into lists, and the glue that keeps them subscribed.
 */
class TodoRepository(
    private val scope: CoroutineScope,
    private val vault: IdentityVault,
    private val storeFactory: (clientId: String) -> ClientEventStore,
    private val discardStore: (clientId: String) -> Unit = {},
    private val socketFactory: VestaSocketFactory = OkHttpSocketFactory(),
    private val backupOptions: IdentityBackupOptions = IdentityBackupOptions(),
) {
    private val uiState: MutableStateFlow<TodoUiState> = MutableStateFlow(TodoUiState())
    val state: StateFlow<TodoUiState> = uiState.asStateFlow()

    private val messageFlow: MutableSharedFlow<String> = MutableSharedFlow(extraBufferCapacity = 16)

    /** One-off notices for the UI (relay limits, refused requests). */
    val messages: SharedFlow<String> = messageFlow.asSharedFlow()

    @Volatile
    private var runtime: Runtime? = null
    private val lifecycle: Mutex = Mutex()

    // ── Account ──────────────────────────────────────────────────────────────

    /** Resumes the saved session, if any. Works offline: the UI shows cached lists straight away. */
    suspend fun restoreSession(): Boolean = lifecycle.withLock {
        val saved: StoredSession = vault.load() ?: return false
        start(Session(saved.relayUrl, saved.username, saved.identity.clientId), saved.identity).show()
        true
    }

    /**
     * Creates an account: a fresh identity whose key is stored encrypted on the relay under (username, password),
     * so the same login works on any other device. The relay never sees the password or the key.
     */
    suspend fun signUp(relayUrl: String, username: String, password: String) {
        lifecycle.withLock {
            val url: String = validRelay(relayUrl)
            val name: String = validUsername(username)
            if (password.length < MIN_PASSWORD) throw TodoException("Use a password of at least $MIN_PASSWORD characters: it is the only thing protecting your account.")
            stop(discard = false)
            val identity: VestaIdentity = VestaIdentity.generate()
            val backup: RelayBackup = RelayBackup.derive(TodoProtocol.APP_ID, name, password, backupOptions)
            val rt: Runtime = start(Session(url, name, identity.clientId), identity)
            try {
                rt.awaitConnected()
                val existing: VestaIdentity? = try {
                    rt.conn.restoreIdentity(backup)
                } catch (e: TimeoutCancellationException) {
                    throw TodoException("The server did not answer in time. Try again.")
                }
                if (existing != null) throw TodoException("An account with this username and password already exists. Sign in instead.")
                rt.publishConfirmed(backup.createEvent(identity))
                vault.save(StoredSession(url, name, identity))
                rt.show()
            } catch (e: Throwable) {
                stop(discard = true)
                throw e
            }
        }
    }

    /** Recovers the identity stored under (username, password), then opens the account on this device. */
    suspend fun signIn(relayUrl: String, username: String, password: String) {
        lifecycle.withLock {
            val url: String = validRelay(relayUrl)
            val name: String = validUsername(username)
            stop(discard = false)
            val identity: VestaIdentity = try {
                recoverIdentity(
                    username = name,
                    password = password,
                    connection = VestaConnectionOptions(channels = emptyList(), serverUrl = url, socketFactory = socketFactory),
                    appId = TodoProtocol.APP_ID,
                    backupOptions = backupOptions,
                )
            } catch (e: VestaException) {
                throw TodoException("Could not connect. Check your internet connection and try again.")
            } catch (e: TimeoutCancellationException) {
                throw TodoException("The server did not answer in time. Try again.")
            } ?: throw TodoException("No account matches that username and password.")
            vault.save(StoredSession(url, name, identity))
            start(Session(url, name, identity.clientId), identity).show()
        }
    }

    suspend fun signOut() {
        lifecycle.withLock {
            stop(discard = true)
            vault.clear()
        }
    }

    // ── Lists ────────────────────────────────────────────────────────────────

    /** Creates a private list channel and adds it to my home channel. Needs the relay: it must confirm the channel. */
    suspend fun createList(title: String): String {
        val rt: Runtime = signedIn()
        val clean: String = title.trim().ifEmpty { throw TodoException("Give the list a name.") }
        val listId: String = UUID.randomUUID().toString()
        val channel: String = TodoProtocol.listChannel(listId)
        rt.control(channel, emptySet()) { rt.conn.createChannel(channel, ChannelVisibility.PRIVATE) }
        rt.lists[listId] = ListProjection(rt.me)
        rt.emit(rt.homeChannel, TodoProtocol.LIST_ENTRY, TodoProtocol.listEntryPayload(ListEntry(listId, clean, rt.me, ListStatus.ACTIVE)))
        rt.subscribed.add(listId)
        rt.subscribeFromCache(channel)
        rt.emit(channel, TodoProtocol.MEMBER_ADDED, TodoProtocol.memberAddedPayload(Member(rt.me, rt.session.username)))
        return listId
    }

    /** Takes the list out of my lists (the list itself and the other members' copies are untouched). */
    suspend fun leaveList(listId: String) {
        val rt: Runtime = signedIn()
        val entry: ListEntry = rt.home.state[listId] ?: return
        rt.emit(rt.homeChannel, TodoProtocol.LIST_ENTRY, TodoProtocol.listEntryPayload(entry.copy(status = ListStatus.DISMISSED)))
    }

    /** Asks to be let into the list an invite code points at; the owner's approval is what grants access. */
    suspend fun joinWithCode(codeText: String) {
        val rt: Runtime = signedIn()
        val code: InviteCode = InviteCode.parse(codeText) ?: throw TodoException("That is not a valid invite code.")
        if (code.ownerId == rt.me) throw TodoException("That is your own list.")
        when (rt.home.state[code.listId]?.status) {
            ListStatus.ACTIVE -> throw TodoException("You are already in \"${code.title}\".")
            ListStatus.PENDING -> throw TodoException("You already asked to join \"${code.title}\". Waiting for the owner.")
            else -> Unit
        }
        rt.emit(
            rt.homeChannel,
            TodoProtocol.LIST_ENTRY,
            TodoProtocol.listEntryPayload(ListEntry(code.listId, code.title, code.ownerId, ListStatus.PENDING)),
        )
        rt.emit(
            TodoProtocol.inboxChannel(code.ownerId),
            TodoProtocol.JOIN_REQUEST,
            TodoProtocol.joinRequestPayload(code.listId, code.title, rt.session.username),
        )
    }

    /** The code to hand to someone you want to invite. It is not a secret: they still need your approval. */
    fun inviteCode(listId: String): String {
        val rt: Runtime = signedIn()
        val entry: ListEntry = rt.ownedList(listId)
        return InviteCode(entry.id, entry.title, rt.me).encode()
    }

    suspend fun approve(request: JoinRequest) {
        val rt: Runtime = signedIn()
        rt.admit(request.listId, request.requesterId, request.requesterName)
        rt.emit(rt.inboxChannel, TodoProtocol.JOIN_RESOLVED, TodoProtocol.joinResolvedPayload(request.listId, request.requesterId))
    }

    suspend fun decline(request: JoinRequest) {
        val rt: Runtime = signedIn()
        rt.ownedList(request.listId)
        rt.emit(rt.inboxChannel, TodoProtocol.JOIN_RESOLVED, TodoProtocol.joinResolvedPayload(request.listId, request.requesterId))
    }

    /** Invites someone straight from their member id, for when they cannot (or did not) send a join request. */
    suspend fun addMemberById(listId: String, memberId: String) {
        val rt: Runtime = signedIn()
        val id: String = memberId.trim()
        if (!isValidMemberId(id)) throw TodoException("A member id is 22 characters long. Ask them to copy it from their account menu.")
        if (id == rt.me) throw TodoException("That is your own id.")
        rt.admit(listId, id, id.take(6) + "…")
    }

    suspend fun acceptInvitation(invitation: Invitation) {
        val rt: Runtime = signedIn()
        rt.emit(
            rt.homeChannel,
            TodoProtocol.LIST_ENTRY,
            TodoProtocol.listEntryPayload(ListEntry(invitation.listId, invitation.title, invitation.ownerId, ListStatus.ACTIVE)),
        )
    }

    suspend fun dismissInvitation(invitation: Invitation) {
        val rt: Runtime = signedIn()
        rt.emit(
            rt.homeChannel,
            TodoProtocol.LIST_ENTRY,
            TodoProtocol.listEntryPayload(ListEntry(invitation.listId, invitation.title, invitation.ownerId, ListStatus.DISMISSED)),
        )
    }

    /** Subscribes again after the relay refused access (for instance once the owner approved). */
    fun retryList(listId: String) {
        val rt: Runtime = signedIn()
        rt.denied.remove(listId)
        rt.subscribed.remove(listId)
        rt.subscribeList(listId)
        rt.publishState()
    }

    // ── Items ────────────────────────────────────────────────────────────────

    /** Items are applied locally first and queued in the outbox when offline, so they never wait for the network. */
    suspend fun addItem(listId: String, title: String) {
        val clean: String = title.trim()
        if (clean.isEmpty()) return
        val rt: Runtime = signedIn()
        rt.emit(TodoProtocol.listChannel(listId), TodoProtocol.ITEM_SET, TodoProtocol.itemSetPayload(Todo(UUID.randomUUID().toString(), clean, false)))
    }

    suspend fun setDone(listId: String, itemId: String, done: Boolean) {
        val rt: Runtime = signedIn()
        val todo: Todo = rt.lists[listId]?.todos?.firstOrNull { it.id == itemId } ?: return
        rt.emit(TodoProtocol.listChannel(listId), TodoProtocol.ITEM_SET, TodoProtocol.itemSetPayload(todo.copy(done = done)))
    }

    suspend fun removeItem(listId: String, itemId: String) {
        val rt: Runtime = signedIn()
        rt.emit(TodoProtocol.listChannel(listId), TodoProtocol.ITEM_REMOVED, TodoProtocol.itemRemovedPayload(itemId))
    }

    // ── Internals ────────────────────────────────────────────────────────────

    private fun signedIn(): Runtime = runtime ?: throw TodoException("You are not signed in.")

    private fun validRelay(url: String): String {
        val trimmed: String = url.trim()
        if (!trimmed.startsWith("ws://") && !trimmed.startsWith("wss://")) throw TodoException("This build has no valid relay address. Developers: pass -PvestaRelay=wss://your-relay/ws.")
        return trimmed
    }

    private fun validUsername(name: String): String = name.trim().ifEmpty { throw TodoException("Enter a username.") }

    private fun start(session: Session, identity: VestaIdentity): Runtime {
        val rt = Runtime(session, identity)
        runtime = rt
        rt.begin()
        return rt
    }

    private suspend fun stop(discard: Boolean) {
        val rt: Runtime = runtime ?: return
        runtime = null
        rt.jobs.forEach { it.cancel() }
        rt.conn.dispose()
        (rt.store as? AutoCloseable)?.close()
        if (discard) discardStore(rt.me)
        uiState.value = TodoUiState()
    }

    private inner class Runtime(val session: Session, val identity: VestaIdentity) {
        val me: String = identity.clientId
        val homeChannel: String = TodoProtocol.homeChannel(me)
        val inboxChannel: String = TodoProtocol.inboxChannel(me)
        val store: ClientEventStore = storeFactory(me)
        val conn: VestaConnection = VestaConnection(
            VestaConnectionOptions(
                channels = emptyList(),
                serverUrl = session.relayUrl,
                identity = identity,
                localStore = store,
                socketFactory = socketFactory,
            ),
        )
        val home: HomeProjection = HomeProjection(me)
        val inbox: InboxProjection = InboxProjection(me)
        val lists: ConcurrentHashMap<String, ListProjection> = ConcurrentHashMap()
        val subscribed: MutableSet<String> = ConcurrentHashMap.newKeySet()
        val denied: MutableSet<String> = ConcurrentHashMap.newKeySet()
        val approvals: ConcurrentHashMap<String, Invitation> = ConcurrentHashMap()
        private val loading: MutableSet<String> = ConcurrentHashMap.newKeySet()
        private val activating: MutableSet<String> = ConcurrentHashMap.newKeySet()
        private val replies: MutableSharedFlow<ServerMessage> = MutableSharedFlow(extraBufferCapacity = 64)
        private val bootstrapLock: Mutex = Mutex()
        val jobs: MutableList<Job> = java.util.concurrent.CopyOnWriteArrayList()

        @Volatile
        private var bootstrapped: Boolean = false

        /** The UI only learns about this account once sign-up or sign-in has succeeded, not while it is still in doubt. */
        @Volatile
        private var visible: Boolean = false

        @Volatile
        private var lastFailure: String? = null

        fun show() {
            visible = true
            publishState()
        }

        fun begin() {
            jobs += scope.launch { conn.events.collect { onSequenced(SequencedEvent(it.event, it.sequence, it.receivedAt)) } }
            jobs += scope.launch { conn.eventBatches.collect { batch -> batch.events.forEach { onSequenced(it) } } }
            jobs += scope.launch { conn.acks.collect { replies.tryEmit(it) } }
            jobs += scope.launch {
                conn.errors.collect {
                    replies.tryEmit(it)
                    onError(it)
                }
            }
            jobs += scope.launch { conn.limits.collect { messageFlow.tryEmit("The server is limiting this app right now (${it.code}).") } }
            jobs += scope.launch { conn.relayAttemptFailed.collect { lastFailure = it.reason } }
            jobs += scope.launch { conn.state.collect { publishState() } }
            jobs += scope.launch { conn.connected.collect { launchBootstrap() } }
            // Show what is cached right away; the relay catches up afterwards.
            jobs += scope.launch {
                replay(homeChannel) { home.apply(it) }
                replay(inboxChannel) { applyInbox(it) }
                reconcile()
                publishState()
            }
            conn.connect()
        }

        suspend fun awaitConnected() {
            try {
                withTimeout(CONNECT_TIMEOUT_MS) { conn.state.first { it == ConnectionState.CONNECTED } }
            } catch (e: TimeoutCancellationException) {
                throw TodoException("Could not connect. Check your internet connection and try again." + (lastFailure?.let { " ($it)" } ?: ""))
            }
        }

        private fun launchBootstrap() {
            jobs += scope.launch {
                try {
                    bootstrap()
                } catch (e: TodoException) {
                    messageFlow.tryEmit(e.message ?: "Could not set up your lists.")
                }
            }
        }

        /** My home channel is private (created once, a repeat is harmless); the inbox is public and created on first use. */
        private suspend fun bootstrap() {
            bootstrapLock.withLock {
                if (bootstrapped) return@withLock
                control(homeChannel, setOf("CHANNEL_EXISTS")) { conn.createChannel(homeChannel, ChannelVisibility.PRIVATE) }
                subscribeFromCache(homeChannel)
                subscribeFromCache(inboxChannel)
                bootstrapped = true
                reconcile()
                lists.keys.forEach { subscribeList(it) }
            }
        }

        /** Catches up from what is already cached, so only newer events cross the network. */
        fun subscribeFromCache(channel: String) {
            scope.launch {
                val last: Long = store.getLatestSequence(channel)
                conn.updateSequence(channel, last)
                try {
                    conn.subscribe(channel, last + 1)
                } catch (_: VestaNotConnectedException) {
                    // The next handshake carries the channel list and sequences.
                }
            }
        }

        fun subscribeList(listId: String) {
            if (!bootstrapped || denied.contains(listId) || !subscribed.add(listId)) return
            subscribeFromCache(TodoProtocol.listChannel(listId))
        }

        private suspend fun replay(channel: String, apply: (SequencedEvent) -> Unit) {
            var from = 0L
            while (true) {
                val page: List<SequencedEvent> = store.getEvents(channel, from, REPLAY_PAGE)
                if (page.isEmpty()) return
                page.forEach(apply)
                from = page.last().sequence + 1
            }
        }

        private fun applyInbox(event: SequencedEvent) {
            inbox.apply(event)
            if (event.event.eventType != TodoProtocol.JOIN_APPROVED) return
            val payload: JsonObject = event.event.payload as? JsonObject ?: return
            val listId: String = (payload["listId"] as? JsonPrimitive)?.content ?: return
            val title: String = (payload["title"] as? JsonPrimitive)?.content ?: return
            approvals[listId] = Invitation(listId, title, event.event.clientId)
        }

        private fun onSequenced(event: SequencedEvent) {
            val channel: String = event.event.channelId
            when {
                channel == homeChannel -> {
                    home.apply(event)
                    reconcile()
                }
                channel == inboxChannel -> {
                    applyInbox(event)
                    reconcile()
                }
                else -> TodoProtocol.listIdOf(channel)?.let { lists[it]?.apply(event) }
            }
            publishState()
        }

        /**
         * Brings subscriptions in line with my home channel: active lists get a projection and a subscription, and
         * a pending join whose owner approved it (their approval must come from the owner I asked) becomes active.
         */
        private fun reconcile() {
            val entries: Map<String, ListEntry> = home.state
            for ((listId: String, invitation: Invitation) in approvals) {
                val entry: ListEntry? = entries[listId]
                if (entry == null || entry.status != ListStatus.PENDING) {
                    activating.remove(listId)
                    continue
                }
                if (entry.ownerId == invitation.ownerId && activating.add(listId)) {
                    scope.launch { emit(homeChannel, TodoProtocol.LIST_ENTRY, TodoProtocol.listEntryPayload(entry.copy(status = ListStatus.ACTIVE))) }
                }
            }
            for (entry: ListEntry in entries.values) if (entry.status == ListStatus.ACTIVE) ensureList(entry)
        }

        private fun ensureList(entry: ListEntry) {
            if (lists.containsKey(entry.id)) {
                subscribeList(entry.id)
                return
            }
            if (!loading.add(entry.id)) return
            scope.launch {
                val projection = ListProjection(entry.ownerId)
                replay(TodoProtocol.listChannel(entry.id)) { projection.apply(it) }
                lists[entry.id] = projection
                loading.remove(entry.id)
                subscribeList(entry.id)
                publishState()
            }
        }

        private fun onError(error: ErrorMessage) {
            val listId: String? = error.channelId?.let { TodoProtocol.listIdOf(it) }
            when {
                error.code == "CHANNEL_EXISTS" -> Unit
                error.code == "ACCESS_DENIED" && listId != null -> {
                    denied.add(listId)
                    subscribed.remove(listId)
                    try {
                        conn.unsubscribe(TodoProtocol.listChannel(listId))
                    } catch (_: VestaNotConnectedException) {
                    }
                    publishState()
                }
                else -> messageFlow.tryEmit("${error.code}: ${error.message}")
            }
        }

        fun ownedList(listId: String): ListEntry =
            home.state[listId]?.takeIf { it.ownerId == me && it.status == ListStatus.ACTIVE }
                ?: throw TodoException("Only the owner of a list can do that.")

        /** Lets [memberId] into the list: the relay's ACL grants access, the list records who, the person is told. */
        suspend fun admit(listId: String, memberId: String, name: String) {
            val entry: ListEntry = ownedList(listId)
            val channel: String = TodoProtocol.listChannel(listId)
            control(channel, emptySet()) { conn.grantAccess(channel, memberId, ChannelRole.MEMBER) }
            emit(channel, TodoProtocol.MEMBER_ADDED, TodoProtocol.memberAddedPayload(Member(memberId, name)))
            emit(TodoProtocol.inboxChannel(memberId), TodoProtocol.JOIN_APPROVED, TodoProtocol.joinApprovedPayload(listId, entry.title))
        }

        /** Signs an event, applies it to my own projection straight away, and publishes (or queues it when offline). */
        suspend fun emit(channel: String, type: String, payload: JsonObject): VestaEvent {
            val event: VestaEvent = createEvent(channel, identity, type, payload)
            when {
                channel == homeChannel -> {
                    home.applyLocal(event)
                    reconcile()
                }
                channel == inboxChannel -> {
                    inbox.applyLocal(event)
                    reconcile()
                }
                else -> TodoProtocol.listIdOf(channel)?.let { lists[it]?.applyLocal(event) }
            }
            publishState()
            conn.publish(event)
            return event
        }

        suspend fun publishConfirmed(event: VestaEvent) {
            val reply: ServerMessage = request({ (it is AckMessage && it.eventId == event.id) || (it is ErrorMessage && it.eventId == event.id) }) {
                conn.publish(event)
            }
            if (reply is ErrorMessage) throw TodoException("${reply.code}: ${reply.message}")
        }

        /** A control request (create channel, grant access): waits for the relay's ACK, or its error for that channel. */
        suspend fun control(channel: String, ignore: Set<String>, send: () -> Unit) {
            val reply: ServerMessage = request(
                { (it is AckMessage && it.isControl && it.channelId == channel) || (it is ErrorMessage && (it.channelId == null || it.channelId == channel)) },
            ) { send() }
            if (reply is ErrorMessage && reply.code !in ignore) throw TodoException(friendly(reply))
        }

        private suspend fun request(match: (ServerMessage) -> Boolean, send: suspend () -> Unit): ServerMessage {
            if (!conn.isConnected) throw TodoException("You are offline. Try again once you are connected.")
            val result: CompletableDeferred<ServerMessage> = CompletableDeferred()
            val listener: Job = scope.launch(start = CoroutineStart.UNDISPATCHED) { result.complete(replies.first { match(it) }) }
            try {
                send()
                return withTimeout(REQUEST_TIMEOUT_MS) { result.await() }
            } catch (e: TimeoutCancellationException) {
                throw TodoException("The server did not answer in time. Try again.")
            } finally {
                listener.cancel()
            }
        }

        private fun friendly(error: ErrorMessage): String = when (error.code) {
            "ACCESS_DENIED" -> "You do not have access to that."
            else -> "${error.code}: ${error.message}"
        }

        fun publishState() {
            if (!visible) return
            val entries: Collection<ListEntry> = home.state.values
            val visible: List<ListEntry> = entries.filter { it.status != ListStatus.DISMISSED }.sortedBy { it.title.lowercase() }
            val requests: Collection<JoinRequest> = inbox.state
            val details = LinkedHashMap<String, ListDetail>()
            for (entry: ListEntry in visible) {
                if (entry.status != ListStatus.ACTIVE) continue
                val projection: ListProjection? = lists[entry.id]
                val isOwner: Boolean = entry.ownerId == me
                details[entry.id] = ListDetail(
                    entry = entry,
                    items = projection?.todos ?: emptyList(),
                    members = projection?.people ?: emptyList(),
                    requests = if (isOwner) requests.filter { it.listId == entry.id } else emptyList(),
                    isOwner = isOwner,
                    accessDenied = denied.contains(entry.id),
                )
            }
            uiState.value = TodoUiState(
                session = session,
                connection = conn.state.value,
                lists = visible,
                invitations = approvals.values.filter { entries.none { e -> e.id == it.listId } }.sortedBy { it.title.lowercase() },
                details = details,
            )
        }
    }

    private companion object {
        const val MIN_PASSWORD: Int = 8
        const val CONNECT_TIMEOUT_MS: Long = 15_000
        const val REQUEST_TIMEOUT_MS: Long = 10_000
        const val REPLAY_PAGE: Int = 500
    }
}
