import Foundation

/// What the SDK throws for protocol and usage problems.
public enum VestaError: Error, Equatable {
    /// The operation needs an open connection, and there was no local store to queue it.
    case notConnected
    /// The relay answered a request with an `ERROR`.
    case relay(ErrorMessage)
    case timeout(String)
    case invalidArgument(String)
    case invalidState(String)
    /// The connected relay lacks a needed feature.
    case unsupported(String)
    /// The local database could not be used.
    case storage(String)
}

extension VestaError: LocalizedError {
    public var errorDescription: String? {
        switch self {
        case .notConnected: "Not connected"
        case .relay(let error): "\(error.code): \(error.message)"
        case .timeout(let text), .invalidArgument(let text), .invalidState(let text), .unsupported(let text), .storage(let text): text
        }
    }
}

/// A readable reason for any error, for the failure texts the SDK reports.
func describe(_ error: any Error) -> String {
    (error as? any LocalizedError)?.errorDescription ?? String(describing: error)
}
