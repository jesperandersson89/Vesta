import Foundation

/// A relay address split into the parts the federation and recovery code needs.
struct ParsedRelayURL {
    let scheme: String
    let host: String
    /// Nil when absent or the default for the scheme.
    let port: Int?
    let path: String
    let query: String

    var hostAndPort: String { port.map { "\(host):\($0)" } ?? host }

    init?(_ url: String) {
        let trimmed = url.trimmingCharacters(in: .whitespacesAndNewlines)
        guard let match = trimmed.wholeMatch(of: /([A-Za-z][A-Za-z0-9+.\-]*):\/\/([^\/?#]*)([^?#]*)(\?[^#]*)?(?:#.*)?/)?.output else { return nil }
        scheme = match.1.lowercased()
        let authority: Substring = match.2.split(separator: "@", omittingEmptySubsequences: false).last ?? ""
        guard !authority.isEmpty, !authority.contains(where: \.isWhitespace) else { return nil }

        var hostPart: Substring = authority
        var portNumber: Int?
        if !authority.hasSuffix("]"), let colon = authority.lastIndex(of: ":") {
            hostPart = authority[..<colon]
            let digits = authority[authority.index(after: colon)...]
            if !digits.isEmpty {
                guard digits.allSatisfy(\.isASCII), let number = Int(digits), (0...65535).contains(number) else { return nil }
                portNumber = number
            }
        }
        guard !hostPart.isEmpty else { return nil }
        host = hostPart.lowercased()
        let defaultPort: Int? = ["ws": 80, "http": 80, "wss": 443, "https": 443][scheme]
        port = portNumber == defaultPort ? nil : portNumber
        path = match.3.isEmpty ? "/" : String(match.3)
        query = match.4.map(String.init) ?? ""
    }

    /// The relay's WebSocket URL, or nil when this is not a relay address.
    var webSocketURL: String? {
        switch scheme {
        case "ws", "http": "ws://\(hostAndPort)\(path)\(query)"
        case "wss", "https": "wss://\(hostAndPort)\(path)\(query)"
        default: nil
        }
    }

    /// Where the relay answers `/federation` requests.
    var federationBaseURL: String? {
        switch scheme {
        case "ws", "http": "http://\(hostAndPort)/"
        case "wss", "https": "https://\(hostAndPort)/"
        default: nil
        }
    }
}
