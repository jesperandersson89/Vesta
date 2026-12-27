import Foundation

final class Locked<Value>: @unchecked Sendable {
    private let lock = NSLock()
    private var value: Value

    init(_ value: Value) { self.value = value }

    func withLock<Result>(_ body: (inout Value) throws -> Result) rethrows -> Result {
        lock.lock()
        defer { lock.unlock() }
        return try body(&value)
    }
}

/// Fans values out to listeners and to any number of `AsyncStream`s, in order and without dropping any.
final class Hub<Value: Sendable>: Sendable {
    typealias Remove = @Sendable () -> Void

    private struct Listener {
        let id: Int
        let receive: @Sendable (Value) -> Void
        let finish: (@Sendable () -> Void)?
    }

    private struct State {
        var nextId = 0
        var listeners: [Listener] = []
        var latest: Value?
        var finished = false
        /// What was emitted before anyone listened. Nil once someone has, or when the hub does not keep it.
        var backlog: [Value]?
    }

    private let state: Locked<State>
    private let replaysLatest: Bool

    init() {
        state = Locked(State())
        replaysLatest = false
    }

    /// A hub with a current value, which every new stream starts with.
    init(initial: Value) {
        state = Locked(State(latest: initial))
        replaysLatest = true
    }

    /// A hub that keeps what is emitted before the first stream is made, and gives it to that stream.
    init(keepingUntilFirstStream: Void) {
        state = Locked(State(backlog: []))
        replaysLatest = false
    }

    var latest: Value? { state.withLock { $0.latest } }

    @discardableResult
    func add(_ receive: @escaping @Sendable (Value) -> Void) -> Remove {
        let id: Int = state.withLock { state in
            state.nextId += 1
            state.listeners.append(Listener(id: state.nextId, receive: receive, finish: nil))
            return state.nextId
        }
        return { [weak self] in self?.remove(id) }
    }

    func emit(_ value: Value) {
        let listeners: [Listener] = state.withLock { state in
            if replaysLatest { state.latest = value }
            state.backlog?.append(value)
            return state.listeners
        }
        for listener in listeners { listener.receive(value) }
    }

    /// A stream of every value emitted from now on.
    func stream() -> AsyncStream<Value> {
        let (stream, continuation) = AsyncStream<Value>.makeStream()
        let id: Int? = state.withLock { state in
            if replaysLatest, let latest = state.latest { continuation.yield(latest) }
            for value in state.backlog ?? [] { continuation.yield(value) }
            state.backlog = nil
            if state.finished { return nil }
            state.nextId += 1
            state.listeners.append(
                Listener(id: state.nextId, receive: { continuation.yield($0) }, finish: { continuation.finish() }))
            return state.nextId
        }
        guard let id else {
            continuation.finish()
            return stream
        }
        continuation.onTermination = { [weak self] _ in self?.remove(id) }
        return stream
    }

    /// Ends every stream and drops every listener.
    func finish() {
        let listeners: [Listener] = state.withLock { state in
            state.finished = true
            defer { state.listeners = [] }
            return state.listeners
        }
        for listener in listeners { listener.finish?() }
    }

    private func remove(_ id: Int) {
        state.withLock { $0.listeners.removeAll { $0.id == id } }
    }
}

/// A value that arrives once. The first `complete` or `fail` wins.
final class Deferred<Value: Sendable>: Sendable {
    private struct State {
        var result: Result<Value, any Error>?
        var nextId = 0
        var waiters: [Int: CheckedContinuation<Value?, any Error>] = [:]
        // Timeouts and cancellations that arrived before their waiter was registered.
        var early: [Int: Result<Value?, any Error>] = [:]
    }

    private let state = Locked(State())

    var isCompleted: Bool { state.withLock { $0.result != nil } }

    func complete(_ value: Value) { resolve(.success(value)) }

    func fail(_ error: any Error) { resolve(.failure(error)) }

    func value() async throws -> Value {
        guard let value = try await wait(timeout: nil) else { throw CancellationError() }
        return value
    }

    /// The value, or nil when `timeout` passes first.
    func value(within timeout: Duration) async throws -> Value? {
        try await wait(timeout: timeout)
    }

    private func resolve(_ result: Result<Value, any Error>) {
        let waiters = state.withLock { state -> [CheckedContinuation<Value?, any Error>] in
            guard state.result == nil else { return [] }
            state.result = result
            defer { state.waiters = [:] }
            return Array(state.waiters.values)
        }
        for waiter in waiters { waiter.resume(with: result.map { $0 }) }
    }

    private func wait(timeout: Duration?) async throws -> Value? {
        let id: Int = state.withLock { state in
            state.nextId += 1
            return state.nextId
        }
        let timer: Task<Void, Never>? = timeout.map { timeout in
            Task {
                guard (try? await Task.sleep(for: timeout)) != nil else { return }
                self.end(id, with: .success(nil))
            }
        }
        defer {
            timer?.cancel()
            state.withLock { _ = $0.early.removeValue(forKey: id) }
        }
        return try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { continuation in
                let ready: Result<Value?, any Error>? = state.withLock { state in
                    if let result = state.result { return result.map { $0 } }
                    if let early = state.early.removeValue(forKey: id) { return early }
                    state.waiters[id] = continuation
                    return nil
                }
                if let ready { continuation.resume(with: ready) }
            }
        } onCancel: {
            end(id, with: .failure(CancellationError()))
        }
    }

    private func end(_ id: Int, with result: Result<Value?, any Error>) {
        let waiter: CheckedContinuation<Value?, any Error>? = state.withLock { state in
            if let waiter = state.waiters.removeValue(forKey: id) { return waiter }
            if state.result == nil { state.early[id] = result }
            return nil
        }
        waiter?.resume(with: result)
    }
}

/// Mutual exclusion that holds across suspension points, which an actor alone does not give.
final class AsyncMutex: Sendable {
    private struct State {
        var held = false
        var queue: [CheckedContinuation<Void, Never>] = []
    }

    private let state = Locked(State())

    func withLock<Result>(isolation: isolated (any Actor)? = #isolation, _ body: () async throws -> Result) async rethrows -> Result {
        await acquire()
        defer { release() }
        return try await body()
    }

    private func acquire(isolation: isolated (any Actor)? = #isolation) async {
        await withCheckedContinuation { continuation in
            let free: Bool = state.withLock { state in
                if state.held {
                    state.queue.append(continuation)
                    return false
                }
                state.held = true
                return true
            }
            if free { continuation.resume() }
        }
    }

    private func release() {
        let next: CheckedContinuation<Void, Never>? = state.withLock { state in
            if state.queue.isEmpty {
                state.held = false
                return nil
            }
            return state.queue.removeFirst()
        }
        next?.resume()
    }
}
