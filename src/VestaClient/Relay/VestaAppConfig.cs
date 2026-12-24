namespace Vesta;

/// <summary>
/// The app-level configuration an app compiles in to participate in relay-independent
/// coordination. The <see cref="OwnerPublicKey"/> is the trust anchor: only relay manifests
/// signed by this key are ever accepted, so an owner can move the swarm to a new relay without
/// any relay-side cooperation, and no third party can hijack the app's rendezvous.
/// </summary>
/// <param name="AppId">The app id (first channel segment) this config governs.</param>
/// <param name="OwnerPublicKey">The app owner's Ed25519 public key bytes, the manifest trust anchor.</param>
/// <param name="DefaultRelays">
/// The compiled-in default relays, in preference order. Used to bootstrap the very first
/// connection and as the last-resort fallback if no manifest or override is available.
/// </param>
/// <param name="DiscoverySeeds">
/// Optional relays used only to ask federation who else hosts this app during recovery, when every
/// relay in the candidate list is down. Never connected to automatically.
/// </param>
public sealed record VestaAppConfig(
    string AppId,
    byte[] OwnerPublicKey,
    IReadOnlyList<Uri> DefaultRelays,
    IReadOnlyList<Uri>? DiscoverySeeds = null)
{
    /// <summary>
    /// Tells relays which app this is, so that a client never joins a different app with the same id. Derived from
    /// <see cref="AppId"/> and <see cref="OwnerPublicKey"/>. Set it only after the owner key was replaced: to the
    /// fingerprint from the original key, which is the one relays keep.
    /// </summary>
    public string Fingerprint
    {
        get => field ?? AppFingerprint.Compute(AppId, VestaIdentity.DeriveClientId(OwnerPublicKey));
        init;
    }

    /// <summary>
    /// Whether clients bring their history along when they move to another relay. Off by default: turn it on
    /// only if the app's data may outlive the relay it was published on, and if its projections tolerate old
    /// events arriving late and more than once. See docs/protocol.md, "Copying history to a new relay".
    /// </summary>
    public HistoryCopy HistoryCopy { get; init; } = HistoryCopy.Off;

    /// <summary>
    /// Narrows <see cref="HistoryCopy"/>: return false for an event that must stay behind, for example by
    /// channel or event type. Everything eligible is copied when null.
    /// </summary>
    public Func<VestaEvent, bool>? HistoryCopyFilter { get; init; }

    /// <summary>
    /// Convenience constructor taking the owner's public key as base64url and the relays as URL
    /// strings, the same shape the TypeScript and Python SDKs use.
    /// </summary>
    public VestaAppConfig(string appId, string ownerPublicKeyBase64Url, params string[] defaultRelays)
        : this(
            appId,
            Base64Url.Decode(ownerPublicKeyBase64Url.Trim()),
            defaultRelays.Select(url => new Uri(url.Trim())).ToList())
    {
    }
}

/// <summary>What a client re-publishes on a relay that does not have it yet.</summary>
public enum HistoryCopy
{
    /// <summary>Nothing. Every device keeps its own local history.</summary>
    Off,

    /// <summary>
    /// The events this device published itself, except expiring ones, those since replaced, and private
    /// history whose channel is not private on the new relay.
    /// </summary>
    OwnEvents,
}
