import Foundation

/// Pacing of the history copy, which leaves most of the per-client rate limit to live events.
struct HistoryCopyPacing: Sendable {
    var interval: Duration = .milliseconds(200)
    var firstRetry: Duration = .seconds(5)
    var maxRetry: Duration = .seconds(300)
    var replyTimeout: Duration = .seconds(30)
}

extension VestaConnection {
    private static let maxRefusedCopies = 3

    func stopHistoryCopy() {
        copyTask?.cancel()
        copyTask = nil
    }

    /// Re-publishes this device's own events that came from other relays, when the app turned that on. Progress is saved per
    /// event and relays ignore an event id they have, so an interrupted copy continues on the next connect.
    func startHistoryCopy() {
        guard let config = relayDirectory?.config, config.historyCopy == .ownEvents, let localStore, isConnected,
            supportsFeature(RelayFeatures.historyCopy), copyTask == nil
        else { return }
        let epoch: String = sequences.epoch
        copyTask = Task {
            // An error means the connection or the store went away; the next connect resumes from the saved position.
            for channelId in self.channels { try? await self.copyChannel(channelId, epoch: epoch, store: localStore, config: config) }
        }
    }

    private func copyChannel(_ channelId: String, epoch: String, store: any ClientEventStore, config: VestaAppConfig) async throws {
        var refused = 0
        for range in sequences.copyRanges(channelId, target: epoch) {
            var cursor: Int64 = range.after
            while true {
                try Task.checkCancellation()
                let page: [SequencedEvent] = try await store.ownEvents(in: channelId, after: cursor, through: range.through, limit: 100)
                if page.isEmpty { break }
                for own in page {
                    cursor = own.sequence
                    if own.event.clientId == identity.clientId && config.historyCopyFilter?(own.event) != false {
                        if let refusal = try await copyEvent(own.event) {
                            // QUOTA_EXCEEDED can mean this one event is too big, or that nothing fits any more. Anything else is
                            // about the channel or the app, so trying further events is pointless.
                            refused += 1
                            if refusal.code != VestaErrorCode.quotaExceeded || refused >= Self.maxRefusedCopies { return }
                            continue
                        }
                        refused = 0
                    }
                    if refused > 0 { continue }
                    try await markCopied(channelId, epoch: epoch, through: own.sequence)
                }
            }
            if refused > 0 { return }
            try await markCopied(channelId, epoch: epoch, through: range.through)
        }
    }

    private func markCopied(_ channelId: String, epoch: String, through sequence: Int64) async throws {
        sequences.markCopied(channelId, target: epoch, through: sequence)
        try await saveTimelines()
    }

    /// Nil once the relay has the event, or the error if it will never take it.
    private func copyEvent(_ event: VestaEvent) async throws -> ErrorMessage? {
        // Sent without replace: it would remove a newer event of this type that was published here already.
        var plain: VestaEvent = event
        plain.replace = false
        plain.metadata = nil
        plain.volatile = nil
        var retry: Duration = historyCopyPacing.firstRetry
        while true {
            let copy = CopyInFlight(event: event, reply: Deferred())
            copyInFlight = copy
            defer { if copyInFlight?.reply === copy.reply { copyInFlight = nil } }
            try send(publishMessage(plain))
            guard let answer = try await copy.reply.value(within: historyCopyPacing.replyTimeout) else {
                throw VestaError.timeout("No reply to a copied event.")
            }
            guard let error = answer else {
                try await Task.sleep(for: historyCopyPacing.interval)
                return nil
            }
            if error.code == VestaErrorCode.channelNotPrivate || !classifyErrorCode(error.code).isTransient { return error }
            try await Task.sleep(for: retry)
            retry = min(retry * 2, historyCopyPacing.maxRetry)
        }
    }

    /// Replies to copied events are the SDK's own business, because the app did not publish them now.
    func handleCopyReply(_ message: ServerMessage) async throws -> Bool {
        guard let copy = copyInFlight else { return false }
        switch message {
        case .ack(let ack) where ack.eventId == copy.event.id:
            // Already stored under its original sequence; this records the position on the new relay.
            try await localStore?.storeEvents([SequencedEvent(event: copy.event, sequence: ack.sequence, receivedAt: Timestamps.now())])
            advanceSequence(ack.channelId, to: ack.sequence)
            copy.reply.complete(nil)
        case .error(let error) where error.eventId == copy.event.id:
            copy.reply.complete(error)
        default: return false
        }
        return true
    }
}
