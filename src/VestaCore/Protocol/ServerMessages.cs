
namespace Vesta;

/// <summary>
/// Server to client: Sent in answer to a <see cref="HelloMessage"/> that set <c>ProofSupported</c> and
/// carried a public key. The client must reply with a <see cref="ProveMessage"/> signing this nonce
/// (see <see cref="HelloProof"/>) before the relay completes the handshake with WELCOME.
/// </summary>
/// <param name="Nonce">Single-use random value (base64url) valid for a short window.</param>
public sealed record ChallengeMessage(string Nonce) : ProtocolMessage;

/// <summary>
/// Server to client: Response to HELLO. Confirms connection and lists available channels.
/// <see cref="Features"/> names optional relay capabilities (see <see cref="RelayFeatures"/>).
/// </summary>
/// <param name="ProtocolVersion">
/// <see cref="Vesta.ProtocolVersion.Current"/>. A client gives up on a relay with any other version, including
/// 0, which is what a relay that sends none ends up with. No other field is worth reading in that case.
/// </param>
/// <param name="Epoch">
/// Identifies the sequence numbering of this relay's database. Sequences from different epochs are not
/// comparable.
/// </param>
/// <param name="LatestSequences">
/// The last sequence assigned in each channel subscribed by the HELLO. A client whose position is
/// higher holds events this relay has lost (wiped or restored database) and is caught up from the start.
/// </param>
/// <param name="PrivateChannels">
/// Which of <paramref name="Channels"/> are private here. Clients use it to keep private history out of a
/// channel that is not.
/// </param>
public sealed record WelcomeMessage(
    string ServerId,
    IReadOnlyList<string> Channels,
    int ProtocolVersion,
    IReadOnlyList<string> Features,
    string Epoch,
    IReadOnlyDictionary<string, long> LatestSequences,
    IReadOnlyList<string> PrivateChannels
) : ProtocolMessage;

/// <summary>
/// Server to client: A single real-time event pushed to subscribers.
/// </summary>
public sealed record EventMessage(
    string ChannelId,
    VestaEvent Event,
    long Sequence,
    DateTimeOffset ReceivedAt
) : ProtocolMessage;

/// <summary>
/// Server to client: A batch of sequenced events (response to FETCH or catch-up).
/// </summary>
public sealed record EventsBatchMessage(
    string ChannelId,
    IReadOnlyList<SequencedEvent> Events
) : ProtocolMessage;

/// <summary>
/// Server to client: Acknowledgement that a published event was accepted and sequenced.
/// </summary>
/// <param name="Private">
/// Whether the channel is private on this relay. Sent for CREATE_CHANNEL and for the first publish to a channel
/// that WELCOME did not cover; <c>null</c> otherwise.
/// </param>
public sealed record AckMessage(
    string ChannelId,
    Guid EventId,
    long Sequence,
    bool? Private = null
) : ProtocolMessage;

/// <summary>
/// Server to client: Error response.
/// </summary>
/// <remarks>
/// When the error was triggered by a specific client request that carried an event
/// (notably PUBLISH rejections: quota, rate-limit, access, signature), the server
/// stamps <see cref="EventId"/> and <see cref="ChannelId"/> so the client can correlate
/// the failure back to the exact publish. This lets the client stop retrying a doomed
/// outbox entry and surface a precise "this event was limited" signal. Both fields are
/// optional and remain null for connection-level errors that aren't tied to one event.
/// </remarks>
public sealed record ErrorMessage(
    string Code,
    string Message,
    Guid? EventId = null,
    string? ChannelId = null
) : ProtocolMessage;
