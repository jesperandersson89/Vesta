namespace Vesta;

/// <summary>
/// The wire protocol version. HELLO and WELCOME both carry it, and a relay and a client only talk to each
/// other when it is equal.
/// </summary>
/// <remarks>
/// Raise <see cref="Current"/> only for a change the other side cannot ignore. A new optional field or a
/// relay capability that clients can test for (<see cref="RelayFeatures"/>) does not need it.
/// </remarks>
public static class ProtocolVersion
{
    public const int Current = 1;

    /// <summary>The error code of a refused connection. Also the start of the failure reason in the SDKs.</summary>
    public const string MismatchCode = "PROTOCOL_VERSION_MISMATCH";

    /// <summary>Explains a mismatch and says which side has to be upgraded. Version 0 means none was sent.</summary>
    public static string DescribeMismatch(int relay, int client)
        => $"The relay speaks protocol version {relay} and the client version {client}. " +
           $"Upgrade the {(relay < client ? "relay" : "client")}.";
}
