namespace Vesta;

/// <summary>
/// Client to server: Initial handshake. Identifies the client and declares
/// which channels it wants to subscribe to with last-seen positions.
/// PublicKey is the base64url-encoded Ed25519 public key (32 bytes) for signature verification.
/// ProofSupported advertises that the client can answer a <see cref="ChallengeMessage"/> with a
/// <see cref="ProveMessage"/>; relays only challenge clients that set it.
/// </summary>
/// <param name="ProtocolVersion">
/// The client's <see cref="Vesta.ProtocolVersion.Current"/>, or 0 when it sent none. The relay refuses only a
/// version newer than its own.
/// </param>
/// <param name="Positions">
/// Last-seen sequence per channel, per relay epoch (see <see cref="WelcomeMessage.Epoch"/>). The client
/// does not know which numbering it will meet before WELCOME, so it offers what it has and the relay
/// picks the entry for its own epoch, falling back to <see cref="LastSequences"/>.
/// </param>
/// <param name="Client">
/// Name and version of the client software, such as <c>vesta-dotnet/1.2.0</c>. For the operator's logs and
/// statistics only: a client can send anything here, so no behaviour may depend on it.
/// </param>
/// <param name="App">
/// The app this client is. A relay that hosts a different app under that id, or requires registration and does not
/// know it, answers with an error and closes the connection before WELCOME.
/// </param>
public sealed record HelloMessage(
    string ClientId,
    IReadOnlyList<string> Channels,
    IReadOnlyDictionary<string, long> LastSequences,
    int ProtocolVersion,
    string? PublicKey = null,
    bool? ProofSupported = null,
    IReadOnlyDictionary<string, IReadOnlyDictionary<string, long>>? Positions = null,
    string? Client = null,
    AppClaim? App = null
) : ProtocolMessage;

/// <summary>Which app a client says it is.</summary>
/// <param name="Id">The app namespace the client uses on this relay.</param>
/// <param name="Fingerprint">See <see cref="AppFingerprint"/>.</param>
public sealed record AppClaim(string Id, string Fingerprint);

/// <summary>
/// Client to server: Explicitly create a new channel.
/// The issuing client becomes the channel admin. <see cref="InitialMembers"/>
/// are added as members in addition to the creator.
/// When <see cref="Visibility"/> is "private", only members can subscribe/publish/fetch; when it is
/// "broadcast", anyone can subscribe/fetch but only members (and the admin) can publish.
/// <see cref="Encrypted"/> marks the channel as end-to-end encrypted: the relay requires every
/// non-<c>vesta.*</c> payload to be an <see cref="EncryptedPayload"/> envelope and never holds a key.
/// Encrypted channels must be <c>private</c> (keys are distributed by membership) and can only be
/// created on relays that advertise <see cref="RelayFeatures.EncryptedChannels"/> in WELCOME.
/// </summary>
public sealed record CreateChannelMessage(
    string ChannelId,
    string Visibility,                              // "public" | "private" | "broadcast"
    IReadOnlyList<string> InitialMembers,
    bool? Encrypted = null
) : ProtocolMessage;

/// <summary>
/// Client to server: Grant access to a private or broadcast channel. Admin-only. The "reader" role
/// may read a private channel but never publish; unrecognised roles are treated as "member".
/// </summary>
public sealed record GrantAccessMessage(
    string ChannelId,
    string ClientId,
    string Role                                     // "member" | "admin" | "reader"
) : ProtocolMessage;

/// <summary>
/// Client to server: Remove a client's access entry from a private or broadcast channel. Admin-only.
/// Idempotent: revoking a client that has no entry still answers with an <see cref="AckMessage"/>.
/// An admin cannot revoke itself (<c>ACCESS_DENIED</c>) so a channel is never left without an admin.
/// On an encrypted channel the admin is expected to rotate the channel key afterwards.
/// </summary>
public sealed record RevokeAccessMessage(
    string ChannelId,
    string ClientId
) : ProtocolMessage;

/// <summary>
/// Client to server: Register an app namespace. The first slug segment of any
/// channel ID belongs to an app namespace; when the server is configured with
/// <c>Vesta:RequireAppRegistration=true</c>, all channel-creating operations
/// (PUBLISH, SUBSCRIBE, CREATE_CHANNEL) reject channels whose app namespace
/// has not been registered. The connecting client becomes the app owner.
/// </summary>
/// <param name="AppId">The app namespace to claim.</param>
/// <param name="Discoverable">When true, the owner opts the app into server-to-server discovery (federation) so discovery-enabled relays may advertise it.</param>
/// <param name="Fingerprint">
/// The <see cref="AppFingerprint"/> of the app to host. Needed when the client is not the app's owner or uses another
/// namespace; when null the relay derives it from <paramref name="AppId"/> and the connecting client.
/// </param>
public sealed record RegisterAppMessage(
    string AppId,
    bool Discoverable = false,
    string? Fingerprint = null
) : ProtocolMessage;

/// <summary>
/// Client to server: Soft-delete a channel. Admin-only: the connection must
/// have been promoted to admin during HELLO (its public key matched an entry
/// in <c>Admin:BootstrapPublicKeys</c>). The channel is marked deleted; any
/// subsequent PUBLISH, SUBSCRIBE, FETCH, or CREATE_CHANNEL for that ID is
/// rejected with <c>CHANNEL_DELETED</c>. Existing events are retained until a
/// future hard-delete sweep (the channel pruner).
/// </summary>
public sealed record DeleteChannelMessage(
    string ChannelId
) : ProtocolMessage;


/// <summary>
/// Client to server: Answer to a <see cref="ChallengeMessage"/>. <see cref="Signature"/> is the
/// base64url Ed25519 signature over <see cref="HelloProof.BuildMessage"/> using the key announced in
/// HELLO, proving the client holds the private key for the claimed client id.
/// </summary>
public sealed record ProveMessage(
    string Signature
) : ProtocolMessage;
