import Foundation

/// A time-ordered UUID v7 (RFC 9562) in lower case.
public func newEventId() -> String {
    var random = SystemRandomNumberGenerator()
    var bytes: [UInt8] = (0..<16).map { _ in UInt8.random(in: .min ... .max, using: &random) }
    let millis = UInt64(Date().timeIntervalSince1970 * 1000)
    for index in 0..<6 { bytes[index] = UInt8(truncatingIfNeeded: millis >> UInt64(8 * (5 - index))) }
    bytes[6] = bytes[6] & 0x0F | 0x70
    bytes[8] = bytes[8] & 0x3F | 0x80
    let uuid = bytes.withUnsafeBytes { UUID(uuid: $0.loadUnaligned(as: uuid_t.self)) }
    return uuid.uuidString.lowercased()
}

/// Creates and signs an event authored by `identity`.
public func createEvent(
    channelId: String,
    identity: VestaIdentity,
    eventType: String,
    payload: JSONValue = .null,
    replace: Bool = false,
    parentId: String? = nil,
    metadata: [String: JSONValue]? = nil,
    volatile: Bool? = nil
) throws -> VestaEvent {
    let event = VestaEvent(
        id: newEventId(),
        channelId: channelId,
        timestamp: Timestamps.now(),
        clientId: identity.clientId,
        eventType: eventType,
        payload: payload,
        parentId: parentId,
        volatile: volatile,
        replace: replace,
        metadata: metadata
    )
    return try Signing.signEvent(event, seed: identity.privateKey)
}
