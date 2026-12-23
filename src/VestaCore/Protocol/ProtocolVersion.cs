namespace Vesta;

/// <summary>
/// The wire protocol version, carried by HELLO and WELCOME. A relay serves every client that is not newer than
/// itself, so relays are upgraded first and never lock out an app in use.
/// </summary>
/// <remarks>
/// Raise <see cref="Current"/> only for a change that an older relay cannot ignore. A new optional field or a
/// relay capability that clients can test for (<see cref="RelayFeatures"/>) does not need it. A relay with a
/// raised version must keep speaking the older ones to clients that announce them.
/// </remarks>
public static class ProtocolVersion
{
    public const int Current = 1;

    /// <summary>The error code of a refused connection. Also the start of the failure reason in the SDKs.</summary>
    public const string MismatchCode = "PROTOCOL_VERSION_MISMATCH";

    /// <summary>Explains why a client cannot use an older relay. Version 0 means none was sent.</summary>
    public static string DescribeMismatch(int relay, int client)
        => $"The relay speaks protocol version {relay}, but the client needs {client}. Upgrade the relay.";
}
