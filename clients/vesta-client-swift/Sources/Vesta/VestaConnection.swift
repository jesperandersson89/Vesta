import Foundation

/// A connection to a Vesta relay: handshake, catch-up, publish and fetch, reconnecting with relay failover, the offline
/// outbox and owner-signed relay manifests.
///
/// Observe it through its streams (``events``, ``limits``, ``states`` and so on). A stream delivers everything that happens
/// after you ask for it, so get it before calling ``connect()``. Call ``close()`` when done, which also ends the streams.
public actor VestaConnection {
    private struct Attempt {
        let id: Int
        let relay: String
        var socket: (any VestaSocket)?
        var isOpen = false
    }

    private struct Inbound: Sendable {
        let attemptId: Int
        let event: VestaSocketEvent
    }

    struct CopyInFlight {
        let event: VestaEvent
        /// Nil once the relay has the event.
        let reply: Deferred<ErrorMessage?>
    }

    /// How long a freshly adopted relay must stay free of namespace errors before the choice is saved.
    private static let adoptProbation: Duration = .milliseconds(1500)

    /// Codes that mean the relay does not accept this app namespace.
    private static let namespaceErrorCodes: Set<String> = [
        "APP_NOT_ALLOWED", "UNKNOWN_APP", "APP_MISMATCH", "INVALID_APP", "APPS_NOT_SUPPORTED", "INVALID_CHANNEL", "ACCESS_DENIED",
    ]

    public nonisolated let identity: VestaIdentity
    public nonisolated let relayDirectory: RelayDirectory?
    public nonisolated let autoReconnect: Bool

    let localStore: (any ClientEventStore)?
    private let options: VestaConnectionOptions
    private let inbound: AsyncStream<Inbound>
    private let inboundContinuation: AsyncStream<Inbound>.Continuation
    private var inboundLoop: Task<Void, Never>?

    private var current: Attempt?
    private var nextAttemptId = 0
    private var reconnectTask: Task<Void, Never>?
    private var handshakeTimer: Task<Void, Never>?
    /// Callers waiting to hear whether a connection attempt worked.
    private var outcomes: [Deferred<Bool>] = []
    private var reconnectAttempt = 0
    private var isClosed = false

    /// The relay's id from `WELCOME`.
    public private(set) var serverId: String?
    /// Optional relay capabilities from `WELCOME`, see ``RelayFeatures``.
    public private(set) var features: [String] = []
    /// The channels the connection subscribes to.
    public private(set) var channels: [String]
    /// The relays tried on connect and failover, in order.
    public private(set) var relays: [String]
    private var activeRelayIndex = 0
    private var notifiedRelay: String?

    private var hasBeenWelcomed = false
    private var attemptWelcomed = false
    private var attemptError: String?
    private var consecutiveFailures = 0
    private var exhaustionRaised = false
    private var lastFailures: [String: String] = [:]

    // The namespace on the active relay, when it differs from the app's own.
    private var remoteAppId: String?
    private var registerOnConnect = false
    private var namespaceConfirmed = false
    private var probation: Deferred<String>?
    private var registration: Deferred<Void>?

    /// Sent on this connection and not confirmed yet. With a local store they are in the outbox as well.
    private var unconfirmed: [VestaEvent] = []
    private var lastSequences: [String: Int64]
    var sequences = SequenceTranslator()
    private var timelinesLoaded = false
    private let timelineMutex = AsyncMutex()
    private var heldChannels: Set<String> = []

    var copyTask: Task<Void, Never>?
    var copyInFlight: CopyInFlight?
    var historyCopyPacing = HistoryCopyPacing()

    private nonisolated let stateHub = Hub<ConnectionState>(initial: .disconnected)
    nonisolated let eventHub = Hub<EventMessage>()
    nonisolated let batchHub = Hub<EventsBatchMessage>()
    nonisolated let ackHub = Hub<AckMessage>()
    nonisolated let errorHub = Hub<ErrorMessage>()
    private nonisolated let limitHub = Hub<VestaLimitNotice>()
    private nonisolated let connectedHub = Hub<WelcomeMessage>()
    private nonisolated let reconnectedHub = Hub<WelcomeMessage>()
    private nonisolated let disconnectedHub = Hub<String>()
    private nonisolated let relaySwitchedHub = Hub<String>()
    private nonisolated let manifestHub = Hub<RelayManifest>()
    private nonisolated let attemptFailedHub = Hub<RelayAttempt>()
    private nonisolated let exhaustedHub = Hub<RelaysExhaustedInfo>()
    nonisolated let recoveryHub = Hub<RelayRecoveryEvent>()

    public init(_ options: VestaConnectionOptions) throws {
        let directory: RelayDirectory? = options.appConfig.map { config in
            let store: any RelayStateStore =
                options.relayStateDirectory.map { FileRelayStateStore(directory: $0, appId: config.appId) } ?? InMemoryRelayStateStore()
            return RelayDirectory(config: config, store: store)
        }
        let candidates: [String] = options.relays.isEmpty ? directory?.resolveCandidates() ?? [] : options.relays
        guard !candidates.isEmpty else {
            throw VestaError.invalidArgument("VestaConnection needs an appConfig with default relays, or a non-empty relays list.")
        }
        self.options = options
        identity = options.identity
        relayDirectory = directory
        autoReconnect = options.autoReconnect
        localStore = options.localStore
        channels = options.channels
        relays = candidates
        lastSequences = options.lastSequences
        for channelId in options.channels where lastSequences[channelId] == nil { lastSequences[channelId] = 0 }
        (inbound, inboundContinuation) = AsyncStream.makeStream()
    }

    deinit {
        inboundContinuation.finish()
        inboundLoop?.cancel()
        reconnectTask?.cancel()
        handshakeTimer?.cancel()
        copyTask?.cancel()
        current?.socket?.close(reason: "Client disconnecting")
        finishStreams()
    }

    // MARK: State

    public nonisolated var state: ConnectionState { stateHub.latest ?? .disconnected }

    /// Whether the relay has accepted the connection.
    public nonisolated var isConnected: Bool { state == .connected }

    /// The current state, then every change.
    public nonisolated var states: AsyncStream<ConnectionState> { stateHub.stream() }

    public var activeRelay: String { relays[activeRelayIndex] }

    public func supportsFeature(_ feature: String) -> Bool { features.contains(feature) }

    // MARK: Streams

    /// Events as they are published.
    public nonisolated var events: AsyncStream<EventMessage> { eventHub.stream() }

    /// Pages of history: catch-up after connecting, and answers to ``fetch(_:from:through:limit:)``.
    public nonisolated var eventBatches: AsyncStream<EventsBatchMessage> { batchHub.stream() }

    public nonisolated var acks: AsyncStream<AckMessage> { ackHub.stream() }

    public nonisolated var errors: AsyncStream<ErrorMessage> { errorHub.stream() }

    /// The relay is limiting the app, see ``classifyErrorCode(_:)``.
    public nonisolated var limits: AsyncStream<VestaLimitNotice> { limitHub.stream() }

    public nonisolated var connected: AsyncStream<WelcomeMessage> { connectedHub.stream() }

    /// Like ``connected``, but only after an earlier successful connection.
    public nonisolated var reconnected: AsyncStream<WelcomeMessage> { reconnectedHub.stream() }

    /// The reason each time the connection is lost or closed.
    public nonisolated var disconnected: AsyncStream<String> { disconnectedHub.stream() }

    public nonisolated var relaySwitched: AsyncStream<String> { relaySwitchedHub.stream() }

    public nonisolated var manifestApplied: AsyncStream<RelayManifest> { manifestHub.stream() }

    public nonisolated var relayAttemptFailed: AsyncStream<RelayAttempt> { attemptFailedHub.stream() }

    /// Reports once per outage that every relay is failing. Reconnecting continues in the background; use a
    /// ``RelayRecoverySession`` to let the user choose another relay.
    public nonisolated var relaysExhausted: AsyncStream<RelaysExhaustedInfo> { exhaustedHub.stream() }

    nonisolated func onConnected(_ action: @escaping @Sendable () -> Void) -> @Sendable () -> Void { connectedHub.add { _ in action() } }

    nonisolated func onAttemptFailed(_ action: @escaping @Sendable (RelayAttempt) -> Void) -> @Sendable () -> Void {
        attemptFailedHub.add(action)
    }

    private nonisolated func finishStreams() {
        stateHub.finish()
        eventHub.finish()
        batchHub.finish()
        ackHub.finish()
        errorHub.finish()
        limitHub.finish()
        connectedHub.finish()
        reconnectedHub.finish()
        disconnectedHub.finish()
        relaySwitchedHub.finish()
        manifestHub.finish()
        attemptFailedHub.finish()
        exhaustedHub.finish()
        recoveryHub.finish()
    }

    // MARK: Lifecycle

    /// Opens the connection, or does nothing when it is open or opening already.
    public func connect() {
        guard !isClosed, current == nil else { return }
        startInboundLoop()
        attemptWelcomed = false
        attemptError = nil
        let relay: String = activeRelay
        resolveNamespace(for: relay)
        nextAttemptId += 1
        let id: Int = nextAttemptId
        current = Attempt(id: id, relay: relay)
        stateHub.emit(.connecting)
        let continuation = inboundContinuation
        do {
            current?.socket = try options.socketFactory.open(url: relay) { event in
                continuation.yield(Inbound(attemptId: id, event: event))
            }
        } catch {
            continuation.yield(Inbound(attemptId: id, event: .closed(reason: describe(error))))
        }
        let timeout: Duration = options.handshakeTimeout
        handshakeTimer?.cancel()
        handshakeTimer = Task { [weak self] in
            guard (try? await Task.sleep(for: timeout)) != nil else { return }
            await self?.giveUpHandshake(attemptId: id)
        }
    }

    /// Something that is not a relay can hold a socket open forever without a word.
    private func giveUpHandshake(attemptId: Int) {
        guard let attempt = current, attempt.id == attemptId, !attemptWelcomed else { return }
        attempt.socket?.close(reason: "No answer")
        handleClosed(attempt, reason: "The relay did not answer in time")
    }

    /// Connects again right now, trying each relay once. True as soon as one accepts.
    @discardableResult
    public func reconnect() async -> Bool {
        if isConnected { return true }
        return await restartAndWait(maxFailures: autoReconnect ? relays.count : 1)
    }

    /// Closes the connection until ``connect()`` is called again.
    public func disconnect() {
        // Also between two attempts, when there is no socket to close.
        for outcome in outcomes { outcome.complete(false) }
        guard dropCurrent(reason: "Client disconnecting") else { return }
        announceDisconnect("Client disconnecting")
    }

    /// Closes the connection for good and ends every stream.
    public func close() {
        isClosed = true
        disconnect()
        inboundContinuation.finish()
        finishStreams()
    }

    private func restart() {
        dropCurrent(reason: "Reconnecting")
        connect()
    }

    @discardableResult
    private func dropCurrent(reason: String) -> Bool {
        reconnectTask?.cancel()
        reconnectTask = nil
        handshakeTimer?.cancel()
        unconfirmed = []
        stopHistoryCopy()
        let dropped: Attempt? = current
        current = nil
        registration?.fail(CancellationError())
        dropped?.socket?.close(reason: reason)
        stateHub.emit(.disconnected)
        return dropped != nil
    }

    private func announceDisconnect(_ reason: String) {
        disconnectedHub.emit(reason)
        recoveryHub.emit(.disconnected(reason))
    }

    private func restartAndWait(maxFailures: Int) async -> Bool {
        if isClosed { return false }
        let outcome = Deferred<Bool>()
        outcomes.append(outcome)
        let failures = Locked(0)
        let removeConnected = connectedHub.add { _ in outcome.complete(true) }
        let removeFailed = attemptFailedHub.add { _ in
            let count: Int = failures.withLock {
                $0 += 1
                return $0
            }
            if count >= maxFailures { outcome.complete(false) }
        }
        defer {
            removeConnected()
            removeFailed()
            outcomes.removeAll { $0 === outcome }
        }
        restart()
        return (try? await outcome.value()) ?? false
    }

    private func startInboundLoop() {
        guard inboundLoop == nil else { return }
        // Frames are handled one at a time: handling suspends in the local store, and an actor alone would let the next
        // frame overtake.
        inboundLoop = Task { [weak self, inbound] in
            for await item in inbound { await self?.process(item) }
        }
    }

    // MARK: Publishing

    // A relay reads messages of at most 64 levels, and an event in a batch starts at the fourth.
    private static let maxEventDepth = 61

    /// Publishes an event. With a local store it is saved first, and sent again on the next connect until a relay confirms it.
    ///
    /// Without a local store this throws ``VestaError/notConnected`` when offline, and an event that was on its way when the
    /// connection broke is lost: only ``acks`` tells whether it arrived.
    public func publish(_ event: VestaEvent) async throws {
        // In the outbox it could never be sent, and would block what comes after it.
        guard event.json.isRepresentable else { throw VestaError.invalidArgument("The event holds a number that JSON cannot express.") }
        guard event.json.isNested(atMost: Self.maxEventDepth) else {
            throw VestaError.invalidArgument("The event's payload is nested too deeply.")
        }
        guard let localStore else { return try send(publishMessage(event), whenConnected: true) }
        // A volatile event is only for who is there now and is never confirmed, so it is saved only when offline.
        if event.volatile == true, (try? send(publishMessage(event), whenConnected: true)) != nil { return }

        // Saved before it is sent: a socket can take an event and die before the relay has it.
        try await localStore.enqueue(event)
        guard event.volatile != true, isConnected, !isUnconfirmed(event.id) else { return }
        unconfirmed.append(event)
        // If the connection just broke, the event waits in the outbox.
        do { try send(publishMessage(event)) } catch { forgetUnconfirmed(event.id) }
    }

    /// Creates, signs and publishes an event by this connection's identity.
    @discardableResult
    public func publish(
        _ eventType: String, _ payload: JSONValue = .null, to channelId: String, replace: Bool = false, parentId: String? = nil,
        metadata: [String: JSONValue]? = nil, volatile: Bool? = nil
    ) async throws -> VestaEvent {
        let event: VestaEvent = try createEvent(
            channelId: channelId, identity: identity, eventType: eventType, payload: payload, replace: replace, parentId: parentId,
            metadata: metadata, volatile: volatile)
        try await publish(event)
        return event
    }

    /// Accepts that a channel this device knows as private is public from now on, and sends what was held back. Without this,
    /// its events are kept from every relay where the channel is not private.
    public func allowPublicChannel(_ channelId: String) async throws {
        sequences.forgetPrivate(channelId)
        try await saveTimelines()
        heldChannels.remove(channelId)
        if isConnected { await flushOutbox() }
    }

    func publishMessage(_ event: VestaEvent) -> ClientMessage {
        .publish(channelId: event.channelId, event: event, isPrivate: sequences.isPrivate(event.channelId))
    }

    private func isUnconfirmed(_ eventId: String) -> Bool { unconfirmed.contains { $0.id == eventId } }

    private func forgetUnconfirmed(_ eventId: String) {
        if let index = unconfirmed.firstIndex(where: { $0.id == eventId }) { unconfirmed.remove(at: index) }
    }

    // MARK: Channels

    /// Subscribes to another channel. With `fromSequence` the relay also sends its history from there. Without it only new
    /// events come, until a reconnect: the relay then sends the history, because nobody knows what was missed.
    public func subscribe(to channelId: String, from fromSequence: Int64? = nil) throws {
        follow(channelId, after: (fromSequence ?? 1) - 1)
        try send(.subscribe(channelId: channelId, fromSequence: fromSequence))
    }

    /// Makes the channel part of the next connect, with a position so the relay catches it up.
    private func follow(_ channelId: String, after sequence: Int64) {
        if !channels.contains(channelId) { channels.append(channelId) }
        if lastSequences[channelId] == nil { lastSequences[channelId] = max(0, sequence) }
    }

    public func unsubscribe(from channelId: String) throws {
        channels.removeAll { $0 == channelId }
        try send(.unsubscribe(channelId: channelId))
    }

    /// Asks for one page of history, which arrives on ``eventBatches``.
    public func fetch(_ channelId: String, from fromSequence: Int64, through: Int64? = nil, limit: Int? = nil) throws {
        try send(.fetch(channelId: channelId, fromSequence: fromSequence, toSequence: through, limit: limit))
    }

    /// Fetches a channel's whole history, or part of it, one page at a time.
    ///
    /// Pages are matched by channel, so do not run it beside another fetch of the same channel.
    public func fetchAll(
        _ channelId: String, from fromSequence: Int64 = 0, through: Int64? = nil, pageSize: Int = 1000, pageTimeout: Duration = .seconds(10)
    ) async throws -> [SequencedEvent] {
        guard pageSize >= 1 else { throw VestaError.invalidArgument("pageSize must be at least 1.") }
        var all: [SequencedEvent] = []
        var next: Int64 = fromSequence
        // The relay may cap a page below pageSize without saying so, so only an empty page means the end.
        while through.map({ next <= $0 }) ?? true {
            let page: EventsBatchMessage = try await fetchPage(channelId, from: next, through: through, limit: pageSize, timeout: pageTimeout)
            guard let last = page.lastSequence, last >= next else { break }
            all += page.events
            next = last + 1
        }
        return all
    }

    private func fetchPage(_ channelId: String, from: Int64, through: Int64?, limit: Int, timeout: Duration) async throws -> EventsBatchMessage {
        let result = Deferred<EventsBatchMessage>()
        let removeBatch = batchHub.add { if $0.channelId == channelId { result.complete($0) } }
        let removeError = errorHub.add { if $0.channelId == channelId { result.fail(VestaError.relay($0)) } }
        defer {
            removeBatch()
            removeError()
        }
        try fetch(channelId, from: from, through: through, limit: limit)
        guard let page: EventsBatchMessage = try await result.value(within: timeout) else { throw VestaError.timeout("Timed out fetching '\(channelId)'.") }
        return page
    }

    /// Creates a channel and waits for the relay to confirm it. The caller becomes its admin and is subscribed.
    ///
    /// - Parameter encrypted: makes the relay refuse events that are not encrypted. Only for private channels. Use it to create
    ///   an encrypted channel again after a move; ``createEncryptedChannel(_:options:timeout:)`` is the way to make a new one.
    public func createChannel(
        _ channelId: String, visibility: ChannelVisibility = .private, members: [String] = [], encrypted: Bool = false,
        timeout: Duration = .seconds(10)
    ) async throws {
        // Another relay would store what is published in the clear.
        if encrypted && !supportsFeature(RelayFeatures.encryptedChannels) {
            throw VestaError.unsupported("The connected relay does not support encrypted channels.")
        }
        try await request(
            .createChannel(channelId: channelId, visibility: visibility, members: members, encrypted: encrypted), channelId: channelId,
            timeout: timeout)
        follow(channelId, after: 0)
    }

    /// Gives a client access to a private or broadcast channel. Only for channel admins.
    public func grantAccess(to clientId: String, on channelId: String, role: ChannelRole = .member) throws {
        try send(.grantAccess(channelId: channelId, clientId: clientId, role: role))
    }

    /// Takes a client's access away. Only for channel admins. On an encrypted channel, use ``EncryptedChannel/removeMember(_:)``.
    public func revokeAccess(from clientId: String, on channelId: String) throws {
        try send(.revokeAccess(channelId: channelId, clientId: clientId))
    }

    /// Registers an app namespace with this identity as its owner.
    public func registerApp(_ appId: String) throws {
        let claim: AppClaim? = appClaim
        try send(.registerApp(appId: appId, fingerprint: claim?.id == appId ? claim?.fingerprint : nil))
    }

    /// Deletes a channel. Only for keys on the relay's admin list.
    public func deleteChannel(_ channelId: String) throws { try send(.deleteChannel(channelId: channelId)) }

    /// Sends a control request and waits for its ACK, which names the channel but no event.
    func request(_ message: ClientMessage, channelId: String, timeout: Duration) async throws {
        let result = Deferred<Void>()
        let removeAck = ackHub.add { if $0.isControl && $0.channelId == channelId { result.complete(()) } }
        let removeError = errorHub.add { if $0.channelId == nil || $0.channelId == channelId { result.fail(VestaError.relay($0)) } }
        defer {
            removeAck()
            removeError()
        }
        try send(message)
        guard try await result.value(within: timeout) != nil else { throw VestaError.timeout("The relay did not answer.") }
    }

    private var appClaim: AppClaim? {
        relayDirectory.map { AppClaim(id: remoteAppId ?? $0.config.appId, fingerprint: $0.config.fingerprint) }
    }

    // MARK: Relays

    /// Replaces the relay list, staying on the active relay if it is still listed. Does not reconnect.
    public func updateRelays(_ relays: [String]) throws {
        guard !relays.isEmpty else { throw VestaError.invalidArgument("At least one relay URL is required.") }
        let active: String = activeRelay
        self.relays = relays
        activeRelayIndex = relays.firstIndex(of: active) ?? 0
    }

    /// Switches to another relay from the list right away.
    public func switchRelay(to url: String) throws {
        guard let index = relays.firstIndex(of: url) else { throw VestaError.invalidArgument("'\(url)' is not in the relay list.") }
        activeRelayIndex = index
        restart()
    }

    private func requireDirectory() throws -> RelayDirectory {
        guard let relayDirectory else { throw VestaError.invalidState("This needs a connection with an appConfig.") }
        return relayDirectory
    }

    private func refreshRelays(from directory: RelayDirectory) {
        let candidates: [String] = directory.resolveCandidates()
        if !candidates.isEmpty { try? updateRelays(candidates) }
    }

    /// Moves to the relay the user chose. The choice is saved only once the relay has accepted the app; otherwise the
    /// connection goes back to where it was and the result says why.
    public func adoptRelay(_ choice: RelayOverride) async throws -> RelayAdoptResult {
        let directory: RelayDirectory = try requireDirectory()
        if isClosed { throw VestaError.invalidState("The connection is closed.") }
        let failure = Deferred<String>()
        probation = failure
        namespaceConfirmed = false
        defer { probation = nil }

        directory.setPendingOverride(choice)
        refreshRelays(from: directory)
        activeRelayIndex = relays.firstIndex(of: choice.relay) ?? 0
        let isOnTarget: Bool = await restartAndWait(maxFailures: 1) && activeRelay == choice.relay

        let reason: String?
        if isOnTarget {
            // WELCOME alone does not prove that the relay takes this app, because refusals can follow it.
            reason =
                namespaceConfirmed && !failure.isCompleted ? nil : try? await failure.value(within: Self.adoptProbation)
            if reason == nil {
                directory.commitPendingOverride()
                return RelayAdoptResult(connected: true)
            }
        } else {
            reason = lastFailures[choice.relay] ?? "Could not connect"
        }

        directory.discardPendingOverride()
        refreshRelays(from: directory)
        if isOnTarget && !isClosed {
            activeRelayIndex = 0
            _ = await restartAndWait(maxFailures: autoReconnect ? relays.count : 1)
        }
        return RelayAdoptResult(connected: false, failureReason: reason)
    }

    /// Drops the user's relay choice and connects to the app's own relays. True once connected.
    @discardableResult
    public func clearRelayOverride() async throws -> Bool {
        let directory: RelayDirectory = try requireDirectory()
        try directory.clearOverride()
        let previous: String = activeRelay
        refreshRelays(from: directory)
        return activeRelay == previous ? await reconnect() : await restartAndWait(maxFailures: autoReconnect ? relays.count : 1)
    }

    /// Asks the active relay which relays host this app, or with `all`, which relays it knows. Nothing is adopted.
    public func discoverRelays(all: Bool = false) async throws -> [DiscoveredRelay] {
        let client = FederationClient(config: try requireDirectory().config)
        guard let baseURL = ParsedRelayURL(activeRelay)?.federationBaseURL else {
            throw VestaError.invalidState("The active relay has no federation address.")
        }
        return all ? await client.allRelays(from: baseURL) : await client.relaysHostingApp(from: baseURL)
    }

    /// Publishes a new manifest that moves every client of this app to `relays`. Only for the app owner's identity.
    @discardableResult
    public func publishRelayManifest(relays: [String]) async throws -> RelayManifest {
        let directory: RelayDirectory = try requireDirectory()
        guard identity.publicKeyB64 == directory.config.ownerPublicKey else {
            throw VestaError.invalidState("Only the app owner's identity can publish a relay manifest.")
        }
        guard !relays.isEmpty else { throw VestaError.invalidArgument("At least one relay URL is required.") }
        let manifest: RelayManifest = try RelayManifest(
            appId: directory.config.appId,
            version: (directory.currentManifest?.version ?? 0) + 1,
            issuedAt: Timestamps.now(),
            relays: relays.enumerated().map { RelayEndpoint(url: $0.element, priority: $0.offset) }
        ).signed(by: identity)
        let event: VestaEvent = try await publish(relayManifestEventType, manifest.json, to: directory.manifestChannel)
        // The relay does not send it back here, and the next manifest needs a higher version.
        applyManifest(from: event, on: directory.manifestChannel)
        return manifest
    }

    // MARK: Incoming frames

    private func process(_ item: Inbound) async {
        guard let attempt = current, attempt.id == item.attemptId else { return }
        switch item.event {
        case .opened: await sayHello(attempt)
        case .message(let text): await receive(text, on: attempt)
        case .closed(let reason): handleClosed(attempt, reason: reason)
        }
    }

    private func sayHello(_ attempt: Attempt) async {
        do {
            try await loadTimelines()
        } catch {
            attempt.socket?.close(reason: "Local store unavailable")
            handleClosed(attempt, reason: "Local store: \(describe(error))")
            return
        }
        guard current?.id == attempt.id else { return }
        current?.isOpen = true
        sequences.observe(lastSequences)
        let seen: SequenceTranslator.Seen = sequences.forHello(lastSequences)
        // A namespace that has to be registered first cannot be subscribed to yet.
        try? send(
            .hello(
                HelloMessage(
                    clientId: identity.clientId,
                    channels: registerOnConnect ? [] : channels,
                    lastSequences: registerOnConnect ? [:] : seen.lastSequences,
                    publicKey: identity.publicKeyB64,
                    proofSupported: true,
                    positions: registerOnConnect ? [:] : seen.positions,
                    client: "vesta-swift/\(vestaSDKVersion)",
                    app: registerOnConnect ? nil : appClaim)))
    }

    private func loadTimelines() async throws {
        guard let localStore, !timelinesLoaded else { return }
        let timelines: [String: [TimelineSegment]] = try await localStore.timelines()
        let positions: [String: Int64] = try await localStore.channelPositions()
        sequences.load(timelines)
        sequences.observe(positions)
        timelinesLoaded = true
    }

    func saveTimelines() async throws {
        guard let localStore else { return }
        try await timelineMutex.withLock {
            let changes: [String: [TimelineSegment]] = sequences.takeChanges()
            do {
                for (channelId, segments) in changes { try await localStore.saveTimeline(segments, for: channelId) }
            } catch {
                sequences.restoreChanges(changes.keys)
                throw error
            }
        }
    }

    private func receive(_ text: String, on attempt: Attempt) async {
        guard let decoded = ServerMessage(frame: text) else { return }
        if case .welcome(let welcome) = decoded, welcome.protocolVersion < ProtocolVersion.current {
            attempt.socket?.close(reason: "Protocol version mismatch")
            let reason: String = ProtocolVersion.describeMismatch(relay: welcome.protocolVersion)
            handleClosed(attempt, reason: "\(ProtocolVersion.mismatchCode): \(reason)")
            return
        }
        let message: ServerMessage = toLocalSequences(toLocalNamespace(decoded))
        if case .ack(let ack) = message, let isPrivate = ack.isPrivate {
            sequences.noteVisibility(ack.channelId, isPrivate: isPrivate)
            if isPrivate && heldChannels.remove(ack.channelId) != nil { Task { await self.flushOutbox() } }
        }
        if case .welcome(let welcome) = message {
            heldChannels = []
            sequences.enter(
                welcome.epoch, channelIds: channels, latestSequences: welcome.latestSequences, privateChannels: welcome.privateChannels)
        }
        do {
            try await saveTimelines()
            // Saving takes time, in which the app can have moved on to another connection.
            guard current?.id == attempt.id else { return }
            if try await handleCopyReply(message) { return }
            try await handle(message)
        } catch {
            // Without its events saved, a later position would hide the gap forever. Connecting again asks for them again.
            guard current?.id == attempt.id else { return }
            attempt.socket?.close(reason: "Local store unavailable")
            handleClosed(attempt, reason: "Local store: \(describe(error))")
        }
    }

    private func handle(_ message: ServerMessage) async throws {
        switch message {
        case .challenge(let nonce):
            try? send(.prove(signature: Signing.signHelloProof(nonce: nonce, clientId: identity.clientId, seed: identity.privateKey)))
        case .welcome(let welcome):
            handleWelcome(welcome)
        case .event(let message):
            // A volatile event has no place in the history.
            if message.event.volatile != true {
                try await localStore?.storeEvents([
                    SequencedEvent(event: message.event, sequence: message.sequence, receivedAt: message.receivedAt)
                ])
            }
            advanceSequence(message.channelId, to: message.sequence)
            applyManifest(from: message.event, on: message.channelId)
            eventHub.emit(message)
        case .eventsBatch(let batch, let unreadable):
            if !batch.events.isEmpty { try await localStore?.storeEvents(batch.events) }
            if let last = batch.lastSequence { advanceSequence(batch.channelId, to: last) }
            if unreadable > 0 { reportUnreadable(unreadable, on: batch.channelId) }
            for item in batch.events { applyManifest(from: item.event, on: batch.channelId) }
            batchHub.emit(batch)
        case .unreadableEvent(let channelId):
            reportUnreadable(1, on: channelId)
        case .ack(let ack):
            if ack.isControl {
                if let registration { registration.complete(()) } else { ackHub.emit(ack) }
                return
            }
            if let localStore {
                if let event = unconfirmed.first(where: { $0.id == ack.eventId }) {
                    try await localStore.storeOwnEvent(SequencedEvent(event: event, sequence: ack.sequence, receivedAt: Timestamps.now()))
                    forgetUnconfirmed(ack.eventId)
                }
                try await localStore.markConfirmed(ack.eventId)
            }
            advanceSequence(ack.channelId, to: ack.sequence)
            ackHub.emit(ack)
        case .error(let error):
            try await handleError(error)
        }
    }

    private func reportUnreadable(_ count: Int, on channelId: String) {
        errorHub.emit(
            ErrorMessage(code: "UNREADABLE_EVENT", message: "Left out \(count) event(s) that this client cannot read.", channelId: channelId))
    }

    private func handleWelcome(_ welcome: WelcomeMessage) {
        let isReconnect: Bool = hasBeenWelcomed
        namespaceConfirmed = !registerOnConnect && welcome.channels.contains { channels.contains($0) }
        serverId = welcome.serverId
        features = welcome.features
        if !registerOnConnect { channels = welcome.channels }
        reconnectAttempt = 0
        attemptWelcomed = true
        handshakeTimer?.cancel()
        hasBeenWelcomed = true
        consecutiveFailures = 0
        exhaustionRaised = false
        lastFailures = [:]
        stateHub.emit(.connected)
        if notifiedRelay != activeRelay {
            notifiedRelay = activeRelay
            relaySwitchedHub.emit(activeRelay)
        }
        connectedHub.emit(welcome)
        if isReconnect { reconnectedHub.emit(welcome) }
        recoveryHub.emit(.connected)
        Task { await self.refreshPeers() }

        if registerOnConnect {
            Task { await self.registerThenSubscribe() }
            return
        }
        subscribeToManifests()
        if localStore != nil {
            Task {
                await self.flushOutbox()
                self.startHistoryCopy()
            }
        }
    }

    private func subscribeToManifests() {
        guard let channelId = relayDirectory?.manifestChannel, !channels.contains(channelId) else { return }
        try? subscribe(to: channelId, from: 0)
    }

    private func handleError(_ error: ErrorMessage) async throws {
        if !attemptWelcomed { attemptError = "\(error.code): \(error.message)" }
        if let registration {
            // DUPLICATE_APP: registered on an earlier visit.
            if error.code == "DUPLICATE_APP" { registration.complete(()) } else { registration.fail(VestaError.relay(error)) }
            return
        }
        if Self.namespaceErrorCodes.contains(error.code) { probation?.complete("\(error.code): \(error.message)") }

        let classification: ErrorClassification = classifyErrorCode(error.code)
        if let localStore {
            if classification.isHeld {
                // Not lost: wait in the outbox until the channel is private here, or for a relay that hosts the app.
                for event in takeRefused(by: error) where event.volatile != true {
                    try await localStore.enqueue(event)
                    if error.code == VestaErrorCode.channelNotPrivate { heldChannels.insert(event.channelId) }
                }
            }
            if classification.isEventFatal, let eventId = error.eventId {
                forgetUnconfirmed(eventId)
                try await localStore.markRejected(eventId, code: error.code)
            }
        }
        errorHub.emit(error)
        if classification.isLimit {
            limitHub.emit(
                VestaLimitNotice(
                    code: error.code, message: error.message, channelId: error.channelId, eventId: error.eventId,
                    isTransient: classification.isTransient))
        }
    }

    /// The unconfirmed events an error is about. A relay that refuses the whole app names only the channel, or nothing. Taking
    /// one too many is harmless, because relays ignore an event id they already have.
    private func takeRefused(by error: ErrorMessage) -> [VestaEvent] {
        func isRefused(_ event: VestaEvent) -> Bool {
            if let eventId = error.eventId { return event.id == eventId }
            return error.channelId == nil || event.channelId == error.channelId
        }
        defer { unconfirmed.removeAll(where: isRefused) }
        return unconfirmed.filter(isRefused)
    }

    private func applyManifest(from event: VestaEvent, on channelId: String) {
        guard let relayDirectory, channelId == relayDirectory.manifestChannel, event.eventType == relayManifestEventType,
            let manifest = RelayManifest(json: event.payload), relayDirectory.apply(manifest)
        else { return }
        refreshRelays(from: relayDirectory)
        manifestHub.emit(manifest)
    }

    /// Tells the connection what the app has seen already, so the next connect only asks for what came after. Give it
    /// ``ClientEventStore/channelPositions()`` when the app has read its history from the local store.
    public func updateSequences(_ positions: [String: Int64]) {
        for (channelId, sequence) in positions { advanceSequence(channelId, to: sequence) }
    }

    // Never backwards: volatile events have no sequence, and a fetch reads old ones again.
    func advanceSequence(_ channelId: String, to sequence: Int64) {
        lastSequences[channelId] = max(lastSequences[channelId] ?? 0, sequence)
    }

    // MARK: Failure and reconnecting

    private func handleClosed(_ attempt: Attempt, reason: String) {
        guard current?.id == attempt.id else { return }
        current = nil
        handshakeTimer?.cancel()
        // With a local store they are still in the outbox, and go out on the next connect.
        unconfirmed = []
        stopHistoryCopy()
        registration?.fail(CancellationError())
        stateHub.emit(.disconnected)
        announceDisconnect(reason)

        if !attemptWelcomed { recordFailure(RelayAttempt(relay: attempt.relay, reason: attemptError ?? reason)) }
        guard autoReconnect, !isClosed else { return }
        if !attemptWelcomed { activeRelayIndex = (activeRelayIndex + 1) % relays.count }
        scheduleReconnect()
    }

    private func recordFailure(_ failure: RelayAttempt) {
        lastFailures[failure.relay] = failure.reason
        consecutiveFailures += 1
        attemptFailedHub.emit(failure)
        guard autoReconnect, !exhaustionRaised, consecutiveFailures >= max(1, options.relayExhaustionPasses) * relays.count else { return }
        exhaustionRaised = true
        let info = RelaysExhaustedInfo(
            attempts: relays.compactMap { relay in lastFailures[relay].map { RelayAttempt(relay: relay, reason: $0) } },
            passes: consecutiveFailures / relays.count)
        exhaustedHub.emit(info)
        recoveryHub.emit(.exhausted(info))
    }

    private func scheduleReconnect() {
        reconnectTask?.cancel()
        let delay: Duration = min(options.initialReconnectDelay * (1 << min(reconnectAttempt, 20)), options.maxReconnectDelay)
        reconnectAttempt += 1
        reconnectTask = Task { [weak self] in
            guard (try? await Task.sleep(for: delay)) != nil else { return }
            await self?.connect()
        }
    }

    /// Remembers other relays while one still answers, in case every known relay disappears.
    private func refreshPeers() async {
        guard let relayDirectory, let baseURL = ParsedRelayURL(activeRelay)?.federationBaseURL else { return }
        let peers: [DiscoveredRelay] = await FederationClient(config: relayDirectory.config).allRelays(from: baseURL)
        if !peers.isEmpty { relayDirectory.savePeers(peers) }
    }

    // MARK: Outbox

    private func flushOutbox() async {
        guard let localStore, let entries = try? await localStore.pendingOutbox() else { return }
        for entry in entries {
            let event: VestaEvent = entry.event
            if isUnconfirmed(event.id) { continue }
            if sequences.isPrivate(event.channelId) && !sequences.mayBePrivateHere(event.channelId) {
                // One error per channel and connection, so the app learns that the channel must be created again.
                if heldChannels.insert(event.channelId).inserted {
                    errorHub.emit(
                        ErrorMessage(
                            code: VestaErrorCode.channelNotPrivate,
                            message: "Channel '\(event.channelId)' is private, but not on this relay. Its events are held back until it is.",
                            channelId: event.channelId))
                }
                continue
            }
            do {
                if event.volatile != true { unconfirmed.append(event) }
                try send(publishMessage(event))
                // A volatile event is never stored or confirmed, so there is nothing to wait for.
                if event.volatile == true { try await localStore.markConfirmed(event.id) } else { try await localStore.markSent(event.id) }
            } catch {
                // The rest stays in the outbox for the next connect.
                forgetUnconfirmed(event.id)
                return
            }
        }
    }

    // MARK: Namespace on another relay

    private func resolveNamespace(for relay: String) {
        let choice: RelayOverride? = relayDirectory?.activeOverride
        let applies: Bool = choice?.relay == relay
        remoteAppId = applies && choice?.appId != relayDirectory?.config.appId ? choice?.appId : nil
        registerOnConnect = applies && choice?.registerApp == true
    }

    /// After connecting without channels: claims the namespace, then subscribes and flushes as usual.
    private func registerThenSubscribe() async {
        guard let appId = remoteAppId ?? relayDirectory?.config.appId else { return }
        let pending = Deferred<Void>()
        registration = pending
        do {
            try registerApp(appId)
            try await pending.value()
            registration = nil
        } catch {
            registration = nil
            let reason: String = error is CancellationError ? "Connection closed" : describe(error)
            if let probation {
                probation.complete(reason)
            } else if !(error is CancellationError) {
                errorHub.emit(ErrorMessage(code: "REGISTER_APP_FAILED", message: reason))
            }
            return
        }
        do {
            for channelId in channels { try send(.subscribe(channelId: channelId, fromSequence: (lastSequences[channelId] ?? 0) + 1)) }
            subscribeToManifests()
            namespaceConfirmed = true
            await flushOutbox()
            startHistoryCopy()
        } catch {
            // The connection dropped; the next one starts over.
        }
    }

    private func toRemoteNamespace(_ message: ClientMessage) throws -> ClientMessage {
        guard let remote = remoteAppId, let local = relayDirectory?.config.appId else { return message }
        func map(_ channelId: String) -> String { remapChannel(channelId, from: local, to: remote) }
        func mapKeys(_ values: [String: Int64]) -> [String: Int64] {
            Dictionary(values.map { (map($0.key), $0.value) }, uniquingKeysWith: max)
        }
        switch message {
        case .hello(var hello):
            hello.channels = hello.channels.map(map)
            hello.lastSequences = mapKeys(hello.lastSequences)
            hello.positions = hello.positions.mapValues(mapKeys)
            return .hello(hello)
        case .publish(let channelId, var event, let isPrivate):
            // The channel is part of what is signed.
            if map(event.channelId) != event.channelId {
                event.channelId = map(event.channelId)
                event = try Signing.signEvent(event, seed: identity.privateKey)
            }
            return .publish(channelId: map(channelId), event: event, isPrivate: isPrivate)
        case .subscribe(let channelId, let from): return .subscribe(channelId: map(channelId), fromSequence: from)
        case .unsubscribe(let channelId): return .unsubscribe(channelId: map(channelId))
        case .fetch(let channelId, let from, let to, let limit):
            return .fetch(channelId: map(channelId), fromSequence: from, toSequence: to, limit: limit)
        case .createChannel(let channelId, let visibility, let members, let encrypted):
            return .createChannel(channelId: map(channelId), visibility: visibility, members: members, encrypted: encrypted)
        case .grantAccess(let channelId, let clientId, let role):
            return .grantAccess(channelId: map(channelId), clientId: clientId, role: role)
        case .revokeAccess(let channelId, let clientId): return .revokeAccess(channelId: map(channelId), clientId: clientId)
        case .deleteChannel(let channelId): return .deleteChannel(channelId: map(channelId))
        case .prove, .registerApp: return message
        }
    }

    private func toLocalNamespace(_ message: ServerMessage) -> ServerMessage {
        guard let remote = remoteAppId, let local = relayDirectory?.config.appId else { return message }
        func map(_ channelId: String) -> String { remapChannel(channelId, from: remote, to: local) }
        switch message {
        case .welcome(var welcome):
            welcome.channels = welcome.channels.map(map)
            welcome.latestSequences = Dictionary(welcome.latestSequences.map { (map($0.key), $0.value) }, uniquingKeysWith: max)
            welcome.privateChannels = welcome.privateChannels.map(map)
            return .welcome(welcome)
        case .event(var message):
            message.channelId = map(message.channelId)
            message.event.channelId = map(message.event.channelId)
            return .event(message)
        case .unreadableEvent(let channelId): return .unreadableEvent(channelId: map(channelId))
        case .eventsBatch(var batch, let unreadable):
            batch.channelId = map(batch.channelId)
            for index in batch.events.indices { batch.events[index].event.channelId = map(batch.events[index].event.channelId) }
            return .eventsBatch(batch, unreadable: unreadable)
        case .ack(var ack):
            ack.channelId = map(ack.channelId)
            return .ack(ack)
        case .error(var error):
            error.channelId = error.channelId.map(map)
            return .error(error)
        case .challenge: return message
        }
    }

    // MARK: Wire

    private func toRelaySequences(_ message: ClientMessage) -> ClientMessage {
        switch message {
        case .subscribe(let channelId, let from?):
            return .subscribe(channelId: channelId, fromSequence: sequences.toRelayFrom(channelId, from))
        case .fetch(let channelId, let from, let to, let limit):
            let relayFrom: Int64 = sequences.toRelayFrom(channelId, from)
            let relayTo: Int64? = to.map { sequences.toRelayThrough(channelId, $0) }
            return .fetch(channelId: channelId, fromSequence: relayFrom, toSequence: relayTo, limit: limit)
        default: return message
        }
    }

    private func toLocalSequences(_ message: ServerMessage) -> ServerMessage {
        switch message {
        case .event(var message):
            message.sequence = sequences.toLocal(message.channelId, message.sequence)
            return .event(message)
        case .eventsBatch(var batch, let unreadable):
            batch.lastSequence = batch.lastSequence.map { sequences.toLocal(batch.channelId, $0) }
            for index in batch.events.indices { batch.events[index].sequence = sequences.toLocal(batch.channelId, batch.events[index].sequence) }
            return .eventsBatch(batch, unreadable: unreadable)
        case .ack(var ack):
            ack.sequence = sequences.toLocal(ack.channelId, ack.sequence)
            return .ack(ack)
        default: return message
        }
    }

    func send(_ message: ClientMessage, whenConnected: Bool = false) throws {
        guard let current, current.isOpen, let socket = current.socket, !whenConnected || isConnected else { throw VestaError.notConnected }
        guard socket.send(try toRemoteNamespace(toRelaySequences(message)).encoded()) else { throw VestaError.notConnected }
    }
}
