namespace Vesta;

/// <summary>
/// Names of optional relay capabilities advertised in <see cref="WelcomeMessage.Features"/>.
/// </summary>
public static class RelayFeatures
{
    /// <summary>
    /// The relay understands <see cref="CreateChannelMessage.Encrypted"/>, enforces the
    /// <see cref="EncryptedPayload"/> envelope on encrypted channels and supports
    /// <see cref="RevokeAccessMessage"/>. Clients must not create an encrypted channel on a
    /// relay that does not advertise this: it would ignore the flag and store plaintext.
    /// </summary>
    public const string EncryptedChannels = "encrypted-channels";

    /// <summary>
    /// The operator accepts clients re-publishing their own older events after a move from another relay
    /// (<c>Protocol:AllowHistoryCopy</c>).
    /// </summary>
    public const string HistoryCopy = "history-copy";
}
