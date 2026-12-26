import Foundation

public struct EncryptedChannelOptions: Sendable {
    /// Where keys are kept. In memory when nil, which loses access to the channel when the app closes.
    public var keyStore: (any ChannelKeyStore)?
    /// The Ed25519 public keys of the admins whose key events are trusted. Compile them into the app or carry them in an
    /// invite: there is no trust on first use. A member needs at least one.
    public var adminPublicKeys: [Data]
    /// This identity is a channel admin, so it answers key requests and can rotate the key.
    public var isAdmin: Bool
    /// Lets an admin hold a key request back by returning false. The relay already lets only members ask.
    public var approveKeyRequest: (@Sendable (ChannelKeyRequest) async -> Bool)?
    /// Where to read the channel from. 0 also replays the events that carry keys.
    public var fromSequence: Int64
    /// Ask for keys on opening even when the store has some.
    public var alwaysRequestKeys: Bool
    /// Client ids to give access to when creating the channel.
    public var members: [String]

    public init(
        keyStore: (any ChannelKeyStore)? = nil, adminPublicKeys: [Data] = [], isAdmin: Bool = false,
        approveKeyRequest: (@Sendable (ChannelKeyRequest) async -> Bool)? = nil, fromSequence: Int64 = 0, alwaysRequestKeys: Bool = false,
        members: [String] = []
    ) {
        self.keyStore = keyStore
        self.adminPublicKeys = adminPublicKeys
        self.isAdmin = isAdmin
        self.approveKeyRequest = approveKeyRequest
        self.fromSequence = fromSequence
        self.alwaysRequestKeys = alwaysRequestKeys
        self.members = members
    }
}

public struct DecryptedEvent: Sendable, Equatable {
    /// The event with its readable payload.
    public var event: SequencedEvent
    /// The event as the relay has it. Verify signatures on this one.
    public var sealed: SequencedEvent
}

public struct DecryptFailure: Sendable {
    public var sealed: SequencedEvent
    public var error: any Error
}

/// An end-to-end encrypted channel. The relay never sees a key.
///
/// Get ``events`` right after opening: a stream does not repeat what was decrypted before it was asked for. Events whose key
/// has not arrived yet are kept back and delivered when it does.
public actor EncryptedChannel {
    private struct Inbound: Sendable {
        let events: [SequencedEvent]
    }

    public nonisolated let channelId: String
    public nonisolated let isAdmin: Bool

    private let connection: VestaConnection
    private let identity: VestaIdentity
    private let options: EncryptedChannelOptions
    private let store: any ChannelKeyStore
    private let keyPair: ChannelKeyPair
    private let trustedAdmins: [Data]
    private let adminMutex = AsyncMutex()

    private var keys: [Int: ChannelKey] = [:]
    private var pending: [Int: [Int64: SequencedEvent]] = [:]
    private var grantedEpochs: [String: Int] = [:]
    private let keyReady = Deferred<Void>()

    private nonisolated let eventHub = Hub<DecryptedEvent>()
    private nonisolated let failureHub = Hub<DecryptFailure>()
    private nonisolated let keyHub = Hub<Int>()
    private nonisolated let grantHub = Hub<ChannelKeyRequest>()

    private let inboundContinuation: AsyncStream<Inbound>.Continuation
    private let removeListeners: [@Sendable () -> Void]

    fileprivate init(connection: VestaConnection, channelId: String, options: EncryptedChannelOptions) throws {
        var trusted: [Data] = options.adminPublicKeys
        if options.isAdmin { trusted.append(connection.identity.publicKey) }
        guard !trusted.isEmpty else { throw VestaError.invalidArgument("A member must be given at least one admin public key to trust.") }

        self.connection = connection
        self.channelId = channelId
        self.options = options
        isAdmin = options.isAdmin
        identity = connection.identity
        store = options.keyStore ?? InMemoryChannelKeyStore()
        keyPair = try ChannelKeyPair(identity: connection.identity)
        trustedAdmins = trusted

        let (stream, continuation) = AsyncStream<Inbound>.makeStream()
        inboundContinuation = continuation
        removeListeners = [
            connection.eventHub.add { message in
                guard message.channelId == channelId else { return }
                continuation.yield(
                    Inbound(events: [SequencedEvent(event: message.event, sequence: message.sequence, receivedAt: message.receivedAt)]))
            },
            connection.batchHub.add { batch in
                if batch.channelId == channelId && !batch.events.isEmpty { continuation.yield(Inbound(events: batch.events)) }
            },
        ]
        Task { [weak self] in
            for await item in stream { await self?.process(item.events) }
        }
    }

    deinit {
        for remove in removeListeners { remove() }
        inboundContinuation.finish()
        finishStreams()
    }

    /// App events once decrypted.
    public nonisolated var events: AsyncStream<DecryptedEvent> { eventHub.stream() }

    public nonisolated var decryptFailures: AsyncStream<DecryptFailure> { failureHub.stream() }

    /// The epoch of each key that arrives or is made.
    public nonisolated var keyAvailable: AsyncStream<Int> { keyHub.stream() }

    /// For admins: the key requests that were answered.
    public nonisolated var keyGranted: AsyncStream<ChannelKeyRequest> { grantHub.stream() }

    /// The newest key's epoch, or nil without a key.
    public var currentEpoch: Int? { keys.keys.max() }

    public var hasKeys: Bool { !keys.isEmpty }

    /// Waits until an admin has answered with a key.
    public func waitForKey(timeout: Duration = .seconds(10)) async throws {
        if hasKeys { return }
        guard try await keyReady.value(within: timeout) != nil else { throw VestaError.timeout("Timed out waiting for a channel key.") }
    }

    /// Encrypts and publishes an event. Types that start with `vesta.` are reserved.
    @discardableResult
    public func publish(
        _ eventType: String, _ payload: JSONValue, replace: Bool = false, parentId: String? = nil, metadata: [String: JSONValue]? = nil
    ) async throws -> VestaEvent {
        guard !eventType.hasPrefix("vesta.") else { throw VestaError.invalidArgument("Event types starting with 'vesta.' are reserved.") }
        guard let key = currentEpoch.flatMap({ keys[$0] }) else {
            throw VestaError.invalidState("No channel key yet: call waitForKey() before publishing.")
        }
        // The event id is authenticated by the encryption, so it has to exist first.
        var event = VestaEvent(
            id: newEventId(), channelId: channelId, timestamp: Timestamps.now(), clientId: identity.clientId, eventType: eventType,
            parentId: parentId, replace: replace, metadata: metadata)
        event.payload = try ChannelCrypto.encrypt(payload, key: key, channelId: channelId, eventId: event.id, eventType: eventType)
        event = try Signing.signEvent(event, seed: identity.privateKey)
        try await connection.publish(event)
        return event
    }

    /// Makes a new key and hands it to every member. Only for admins.
    public func rotateKey() async throws {
        try requireAdmin()
        try await adminMutex.withLock {
            let key: ChannelKey = try .generate(epoch: (currentEpoch ?? 0) + 1)
            try await store.save(key, for: channelId)
            add(key)
            for (clientId, x25519) in try await store.members(of: channelId) { try await grant([key], to: clientId, x25519) }
        }
    }

    /// Takes a member's access away and rotates the key, so it cannot read what comes after. Only for admins.
    public func removeMember(_ clientId: String) async throws {
        try requireAdmin()
        try await connection.revokeAccess(from: clientId, on: channelId)
        try await store.removeMember(clientId, of: channelId)
        grantedEpochs[clientId] = nil
        try await rotateKey()
    }

    /// Stops decrypting and ends the streams. The keys stay in the store.
    public func close() {
        for remove in removeListeners { remove() }
        inboundContinuation.finish()
        finishStreams()
    }

    private nonisolated func finishStreams() {
        eventHub.finish()
        failureHub.finish()
        keyHub.finish()
        grantHub.finish()
    }

    fileprivate func open(creatingFirstKey: Bool) async throws {
        if creatingFirstKey {
            let key: ChannelKey = try .generate(epoch: 1)
            try await store.save(key, for: channelId)
            add(key)
        } else {
            for key in try await store.keys(for: channelId) { add(key) }
        }
        try await connection.subscribe(to: channelId, from: options.fromSequence)
        if !isAdmin && (options.alwaysRequestKeys || !hasKeys) {
            try await connection.publish(ChannelKeyEvents.request(from: identity, channelId: channelId, keyPair: keyPair))
        }
    }

    private func process(_ events: [SequencedEvent]) async {
        // Grants first, so an old request that was already answered is not answered again.
        for item in events {
            guard let grant = ChannelKeyEvents.parseGrant(item.event, trusting: trustedAdmins) else { continue }
            noteGranted(grant.recipientClientId, epoch: grant.keys.map(\.epoch).max() ?? 0)
            if grant.recipientClientId == identity.clientId { await accept(grant.keys) }
        }
        if isAdmin {
            for item in events {
                guard let request = ChannelKeyEvents.parseRequest(item.event), request.clientId != identity.clientId else { continue }
                // Unanswered when it fails: the member asks again the next time it opens the channel.
                try? await answer(request)
            }
        }
        for item in events where !item.event.isProtocolEvent { deliver(item) }
    }

    private func accept(_ sealedKeys: [SealedChannelKey]) async {
        for sealed in sealedKeys where keys[sealed.epoch] == nil {
            guard
                let key = try? ChannelCrypto.open(
                    sealed, channelId: channelId, recipientClientId: identity.clientId, recipient: keyPair)
            else { continue }
            // The key still works in this session when it cannot be saved, and the relay has the grant.
            try? await store.save(key, for: channelId)
            add(key)
        }
    }

    private func answer(_ request: ChannelKeyRequest) async throws {
        if let approve = options.approveKeyRequest, await !approve(request) { return }
        try await adminMutex.withLock {
            try await store.saveMember(request.clientId, x25519PublicKey: request.x25519PublicKey, of: channelId)
            guard let currentEpoch, grantedEpochs[request.clientId] ?? -1 < currentEpoch else { return }
            try await grant(keys.values.sorted { $0.epoch < $1.epoch }, to: request.clientId, request.x25519PublicKey)
            grantHub.emit(request)
        }
    }

    private func grant(_ keys: [ChannelKey], to clientId: String, _ x25519PublicKey: Data) async throws {
        let sealed: [SealedChannelKey] = try keys.map {
            try ChannelCrypto.seal($0, channelId: channelId, recipientClientId: clientId, recipientPublicKey: x25519PublicKey)
        }
        try await connection.publish(
            ChannelKeyEvents.grant(from: identity, channelId: channelId, recipientClientId: clientId, keys: sealed))
        noteGranted(clientId, epoch: keys.map(\.epoch).max() ?? 0)
    }

    private func noteGranted(_ clientId: String, epoch: Int) { grantedEpochs[clientId] = max(grantedEpochs[clientId] ?? -1, epoch) }

    private func deliver(_ item: SequencedEvent) {
        guard let epoch = ChannelCrypto.epoch(of: item.event.payload) else {
            failureHub.emit(DecryptFailure(sealed: item, error: ChannelCryptoError(message: "The payload is not encrypted.")))
            return
        }
        if let key = keys[epoch] { decrypt(item, with: key) } else { pending[epoch, default: [:]][item.sequence] = item }
    }

    private func decrypt(_ item: SequencedEvent, with key: ChannelKey) {
        do {
            var readable: SequencedEvent = item
            readable.event.payload = try ChannelCrypto.decrypt(
                item.event.payload, key: key, channelId: channelId, eventId: item.event.id, eventType: item.event.eventType)
            eventHub.emit(DecryptedEvent(event: readable, sealed: item))
        } catch {
            failureHub.emit(DecryptFailure(sealed: item, error: error))
        }
    }

    private func add(_ key: ChannelKey) {
        let isNew: Bool = keys.updateValue(key, forKey: key.epoch) == nil
        keyReady.complete(())
        if isNew { keyHub.emit(key.epoch) }
        for (_, item) in (pending.removeValue(forKey: key.epoch) ?? [:]).sorted(by: { $0.key < $1.key }) { decrypt(item, with: key) }
    }

    private func requireAdmin() throws {
        guard isAdmin else { throw VestaError.invalidState("Only a channel admin can do this.") }
    }
}

extension VestaConnection {
    /// Creates an encrypted channel with this identity as its admin. Give members access with
    /// ``grantAccess(to:on:role:)`` or the `members` option; they get the key when they open the channel.
    public func createEncryptedChannel(
        _ channelId: String, options: EncryptedChannelOptions = EncryptedChannelOptions(), timeout: Duration = .seconds(10)
    ) async throws -> EncryptedChannel {
        // Another relay would store what is published in the clear.
        guard supportsFeature(RelayFeatures.encryptedChannels) else {
            throw VestaError.unsupported("The connected relay does not support encrypted channels.")
        }
        var options: EncryptedChannelOptions = options
        options.isAdmin = true
        try await request(
            .createChannel(channelId: channelId, visibility: .private, members: options.members, encrypted: true), channelId: channelId,
            timeout: timeout)
        let channel = try EncryptedChannel(connection: self, channelId: channelId, options: options)
        try await channel.open(creatingFirstKey: true)
        return channel
    }

    /// Opens an encrypted channel. A member passes the admins it trusts and then waits for a key with
    /// ``EncryptedChannel/waitForKey(timeout:)``. An admin sets `isAdmin` and brings the key store it created the channel with.
    public func openEncryptedChannel(_ channelId: String, options: EncryptedChannelOptions) async throws -> EncryptedChannel {
        let channel = try EncryptedChannel(connection: self, channelId: channelId, options: options)
        try await channel.open(creatingFirstKey: false)
        return channel
    }
}
