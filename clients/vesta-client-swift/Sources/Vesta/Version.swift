/// The SDK version, announced to relays in `HELLO`. Released together with the other Vesta SDKs.
public let vestaSDKVersion: String = "0.7.0"

/// The wire protocol version. A relay serves every client that is not newer than itself.
public enum ProtocolVersion {
    public static let current: Int = 1
    public static let mismatchCode: String = "PROTOCOL_VERSION_MISMATCH"

    static func describeMismatch(relay: Int) -> String {
        "The relay speaks protocol version \(relay), but the client needs \(current). Upgrade the relay."
    }
}
