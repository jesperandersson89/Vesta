import Foundation

#if canImport(FoundationNetworking)
    import FoundationNetworking
#endif

public enum VestaSocketEvent: Sendable, Equatable {
    case opened
    case message(String)
    /// The socket is gone: closed by either side, failed, or never opened. Nothing follows it.
    case closed(reason: String)
}

/// A text WebSocket as the connection needs it.
public protocol VestaSocket: Sendable {
    /// Queues `text`, in order. False when the socket is gone and the text was not taken.
    func send(_ text: String) -> Bool
    func close(reason: String)
}

/// Opens sockets. Implement it to plug in another transport or a test double.
public protocol VestaSocketFactory: Sendable {
    /// `onEvent` may be called on any thread, but one call at a time.
    func open(url: String, onEvent: @escaping @Sendable (VestaSocketEvent) -> Void) throws -> any VestaSocket
}

/// The default transport, built on `URLSessionWebSocketTask`.
public struct URLSessionSocketFactory: VestaSocketFactory {
    private let configuration: URLSessionConfiguration
    private let pingInterval: Duration

    /// - Parameter pingInterval: how often to check that the relay still answers. A connection with no answer by the next ping
    ///   is closed. Pings also keep mobile networks from dropping an idle connection.
    public init(configuration: URLSessionConfiguration = .default, pingInterval: Duration = .seconds(30)) {
        self.configuration = configuration
        self.pingInterval = pingInterval
    }

    public func open(url: String, onEvent: @escaping @Sendable (VestaSocketEvent) -> Void) throws -> any VestaSocket {
        guard let address = URL(string: url), ["ws", "wss"].contains(address.scheme?.lowercased()) else {
            throw VestaError.invalidArgument("'\(url)' is not a WebSocket URL.")
        }
        return URLSessionSocket(url: address, configuration: configuration, pingInterval: pingInterval, onEvent: onEvent)
    }
}

private final class URLSessionSocket: NSObject, VestaSocket, URLSessionWebSocketDelegate {
    // The default of 1 MiB is smaller than a full page of history can be.
    private static let maximumMessageSize = 64 * 1024 * 1024

    private struct State {
        var session: URLSession?
        var task: URLSessionWebSocketTask?
        var pinger: Task<Void, Never>?
        var isAwaitingPong = false
        var closed = false
    }

    private let state = Locked(State())
    private let pingInterval: Duration
    private let onEvent: @Sendable (VestaSocketEvent) -> Void

    init(
        url: URL, configuration: URLSessionConfiguration, pingInterval: Duration, onEvent: @escaping @Sendable (VestaSocketEvent) -> Void
    ) {
        self.pingInterval = pingInterval
        self.onEvent = onEvent
        super.init()
        let session = URLSession(configuration: configuration, delegate: self, delegateQueue: nil)
        var request = URLRequest(url: url)
        #if canImport(FoundationNetworking)
            // Foundation on Linux asks for keep-alive here, which servers refuse.
            request.setValue("Upgrade", forHTTPHeaderField: "Connection")
        #endif
        let task: URLSessionWebSocketTask = session.webSocketTask(with: request)
        task.maximumMessageSize = Self.maximumMessageSize
        state.withLock { state in
            state.session = session
            state.task = task
        }
        task.resume()
    }

    func send(_ text: String) -> Bool {
        guard let task = state.withLock({ $0.task }) else { return false }
        task.send(.string(text)) { [weak self] error in
            if let error { self?.end(describe(error)) }
        }
        return true
    }

    func close(reason: String) {
        state.withLock { $0.task }?.cancel(with: .normalClosure, reason: Data(reason.utf8))
        end(reason)
    }

    private func receive() {
        state.withLock { $0.task }?.receive { [weak self] result in
            guard let self else { return }
            switch result {
            case .success(let message):
                switch message {
                case .string(let text): onEvent(.message(text))
                case .data(let data): onEvent(.message(String(decoding: data, as: UTF8.self)))
                @unknown default: break
                }
                receive()
            case .failure(let error):
                // When the relay closed the socket, the delegate reports the better reason right after this.
                Task { [weak self] in
                    try? await Task.sleep(for: .milliseconds(200))
                    self?.end(describe(error))
                }
            }
        }
    }

    private func end(_ reason: String) {
        let ended: State? = state.withLock { state in
            if state.closed { return nil }
            state.closed = true
            defer {
                state.session = nil
                state.task = nil
                state.pinger = nil
            }
            return state
        }
        guard let ended else { return }
        ended.pinger?.cancel()
        // The session keeps its delegate alive until it is invalidated.
        ended.session?.finishTasksAndInvalidate()
        ended.task?.cancel()
        onEvent(.closed(reason: reason))
    }

    private func ping() {
        #if !canImport(FoundationNetworking)
            let isUnanswered: Bool = state.withLock { state in
                defer { state.isAwaitingPong = true }
                return state.isAwaitingPong
            }
            // Without this, a connection that silently died would look fine until TCP gives up, which takes minutes. Foundation
            // on Linux never reports a pong, so there it has to wait for that.
            if isUnanswered { return end("The relay stopped answering") }
        #endif
        state.withLock { $0.task }?.sendPing { [weak self] error in
            if let error { self?.end(describe(error)) } else { self?.state.withLock { $0.isAwaitingPong = false } }
        }
    }

    func urlSession(_ session: URLSession, webSocketTask: URLSessionWebSocketTask, didOpenWithProtocol protocol: String?) {
        let pinger = Task { [weak self, pingInterval] in
            while (try? await Task.sleep(for: pingInterval)) != nil {
                guard let self else { return }
                ping()
            }
        }
        let isClosed: Bool = state.withLock { state in
            if !state.closed { state.pinger = pinger }
            return state.closed
        }
        if isClosed { return pinger.cancel() }
        onEvent(.opened)
        receive()
    }

    func urlSession(
        _ session: URLSession, webSocketTask: URLSessionWebSocketTask, didCloseWith closeCode: URLSessionWebSocketTask.CloseCode,
        reason: Data?
    ) {
        let text: String = reason.map { String(decoding: $0, as: UTF8.self) } ?? ""
        end(text.isEmpty ? "Closed by the relay (code \(closeCode.rawValue))" : text)
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: (any Error)?) {
        end(error.map(describe) ?? "Connection closed")
    }
}
