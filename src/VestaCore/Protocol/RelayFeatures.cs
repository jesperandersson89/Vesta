namespace Vesta;

/// <summary>
/// Names of optional relay capabilities advertised in <see cref="WelcomeMessage.Features"/>.
/// A relay that predates the field sends no list at all; clients treat that as "none".
/// </summary>
public static class RelayFeatures
{
    /// <summary>
    /// The relay understands <see cref="CreateChannelMessage.Encrypted"/>, enforces the
    /// <see cref="EncryptedPayload"/> envelope on encrypted channels and supports
    /// <see cref="RevokeAccessMessage"/>. Clients must not create an encrypted channel on a
    /// relay that does not advertise this: an older relay would ignore the flag and store plaintext.
    /// </summary>
    public const string EncryptedChannels = "encrypted-channels";

    /// <summary>
    /// The operator accepts clients re-publishing their own older events after a move from another relay
    /// (<c>Protocol:AllowHistoryCopy</c>), and <see cref="WelcomeMessage.PrivateChannels"/> is filled in.
    /// </summary>
    public const string HistoryCopy = "history-copy";

    /// <summary>
    /// The relay honours <see cref="PublishMessage.Private"/> and reports <see cref="AckMessage.Private"/>.
    /// Clients hold events for channels they know as private back from a relay without it.
    /// </summary>
    public const string PrivatePublish = "private-publish";
}
