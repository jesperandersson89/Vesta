using System.Collections.Concurrent;
using System.Net.WebSockets;
using System.Text.Json;

namespace Vesta;

/// <summary>
/// C# client for connecting to a Vesta server via WebSocket.
/// Handles the protocol handshake, publishing events, subscribing to channels,
/// and receiving real-time event broadcasts.
/// Supports reconnection: call ReconnectAsync() to establish a new connection
/// after a disconnect, or enable AutoReconnect for automatic reconnection with
/// exponential backoff.
/// </summary>
public sealed class VestaConnection : IAsyncDisposable, IRelayRecoveryHost
{
    /// <summary>How this SDK names itself to the relay.</summary>
    internal static string ClientSoftware { get; } =
        $"vesta-dotnet/{typeof(VestaConnection).Assembly.GetName().Version!.ToString(3)}";

    private readonly SemaphoreSlim _reconnectGate = new(1, 1);
    private ClientWebSocket? _socket;
    private readonly JsonSerializerOptions _jsonOptions = VestaJsonOptions.Default;
    private readonly string _clientId;
    private readonly SemaphoreSlim _sendLock = new(1, 1);
    private readonly IClientEventStore? _localStore;
    private readonly VestaIdentity? _identity;
    private readonly VestaAppConfig _appConfig;
    private readonly ConcurrentDictionary<Guid, VestaEvent> _pendingPublishes = new();
    private readonly SequenceTranslator _sequences = new();
    private readonly SemaphoreSlim _timelineLock = new(1, 1);
    private bool _timelinesLoaded;
    private CopyInFlight? _copyInFlight;
    private readonly ConcurrentDictionary<string, bool> _heldChannels = new(StringComparer.Ordinal);
    private CancellationTokenSource? _receiveCts;
    private Task? _receiveLoop;
    private IReadOnlyList<Uri> _relayCandidates = [];
    private int _activeRelayIndex;
    private RelayDirectory? _relayDirectory;
    private IReadOnlyList<string>? _channels;
    private IReadOnlyList<RelayAttempt> _lastAttempts = [];
    private FederationClient? _federation;
    private string? _remoteAppId;
    private bool _registerOnConnect;
    private bool _namespaceConfirmed;
    private TaskCompletionSource<string?>? _probationFailure;
    private readonly object _pickerGate = new();
    private WebRelayPicker? _picker;

    /// <summary>
    /// Whether the built-in relay picker page opens when every relay is exhausted. On for every app
    /// (it is part of the core, not an opt-in). Process-wide; set to <c>false</c> in headless or
    /// service hosts that should fail with <see cref="RelaysExhaustedException"/> instead of launching a browser.
    /// </summary>
    public static bool RelayPickerEnabled { get; set; } = true;

    /// <summary>Replaces the system-browser launch of the relay picker page (tests only).</summary>
    internal static Func<Uri, bool>? RelayPickerLauncher { get; set; }

    private static readonly HashSet<string> NamespaceErrorCodes = new(StringComparer.Ordinal)
    {
        "APP_NOT_ALLOWED", "UNKNOWN_APP", "APP_MISMATCH", "INVALID_APP", "APPS_NOT_SUPPORTED", "INVALID_CHANNEL", "ACCESS_DENIED",
    };

    /// <summary>
    /// How long <see cref="AdoptRelayAsync"/> waits for the relay to refuse the app's namespace before
    /// it persists the user's choice. Skipped when the relay already accepted the app's channels.
    /// Default: 1.5 seconds.
    /// </summary>
    public TimeSpan RelayAdoptProbation { get; set; } = TimeSpan.FromMilliseconds(1500);

    /// <summary>
    /// When true, the connection will automatically attempt to reconnect with
    /// exponential backoff when the connection is lost. Default: false.
    /// </summary>
    public bool AutoReconnect { get; set; }

    /// <summary>
    /// Maximum delay between auto-reconnect attempts. Default: 30 seconds.
    /// </summary>
    public TimeSpan MaxReconnectDelay { get; set; } = TimeSpan.FromSeconds(30);

    /// <summary>
    /// Initial delay for the first auto-reconnect attempt. Default: 1 second.
    /// Each subsequent attempt doubles the delay up to MaxReconnectDelay.
    /// </summary>
    public TimeSpan InitialReconnectDelay { get; set; } = TimeSpan.FromSeconds(1);

    /// <summary>
    /// How many full, failed passes over the candidate list count as "exhausted" under
    /// <see cref="AutoReconnect"/>, firing <see cref="OnRelaysExhausted"/>. Default: 3.
    /// </summary>
    public int RelayExhaustionPasses { get; set; } = 3;

    /// <summary>
    /// Fired when a real-time event is received from the server.
    /// </summary>
    public event Action<EventMessage>? OnEvent;

    /// <summary>
    /// Fired when a batch of events is received (catch-up or fetch response).
    /// </summary>
    public event Action<EventsBatchMessage>? OnEventsBatch;

    /// <summary>
    /// Fired when the server acknowledges a publish, or (with <see cref="Guid.Empty"/> as the event id and sequence 0)
    /// a control request: <c>REGISTER_APP</c>, <c>CREATE_CHANNEL</c>, <c>GRANT_ACCESS</c>, <c>DELETE_CHANNEL</c>.
    /// </summary>
    public event Action<AckMessage>? OnAck;

    /// <summary>
    /// Fired when the server sends an error.
    /// </summary>
    public event Action<ErrorMessage>? OnError;

    /// <summary>
    /// Fired when the relay limits or refuses the app (quota exhausted, publish rate exceeded,
    /// app not registered, or access denied). This is the client's semantic interpretation of the
    /// underlying <see cref="ErrorMessage"/>, so apps can react (back off, prompt an upgrade) without
    /// string-matching error codes. <see cref="OnError"/> still fires for every error, limit or not.
    /// </summary>
    public event Action<VestaLimitNotice>? OnLimited;

    /// <summary>
    /// Fired when the connection is closed.
    /// </summary>
    public event Action<string>? OnDisconnected;

    /// <summary>
    /// Fired when a reconnection succeeds.
    /// </summary>
    public event Action? OnReconnected;

    /// <summary>
    /// Fired when a newer, validly-signed relay manifest is accepted. Relay self-reconfiguration is
    /// on by default (every connection carries a <see cref="RelayDirectory"/>), so this fires whenever
    /// the app owner steers the swarm to new relays. The candidate list has already been refreshed
    /// when this fires.
    /// </summary>
    public event Action<RelayManifest>? OnManifestApplied;

    /// <summary>
    /// Fired when the active relay changes, either on first connect or when a
    /// failover/migration moves the connection to a different relay in the
    /// candidate list. The argument is the newly-active relay URI.
    /// </summary>
    public event Action<Uri>? OnRelaySwitched;

    /// <summary>
    /// Fired once per outage when every candidate relay has failed <see cref="RelayExhaustionPasses"/>
    /// full passes. Auto-reconnect keeps retrying in the background; the app should surface a recovery
    /// prompt (see <see cref="RelayRecoverySession"/>). Re-arms after the next successful connection.
    /// </summary>
    public event Action<RelaysExhaustedInfo>? OnRelaysExhausted;

    /// <summary>
    /// The server ID returned in the WELCOME message.
    /// </summary>
    public string? ServerId { get; private set; }

    /// <summary>
    /// The channels confirmed by the server in the WELCOME message.
    /// </summary>
    public IReadOnlyList<string> Channels { get; private set; } = [];

    /// <summary>
    /// Optional capabilities the relay advertised in WELCOME (see <see cref="RelayFeatures"/>).
    /// </summary>
    public IReadOnlyList<string> Features { get; private set; } = [];

    /// <summary>True when the connected relay advertised <paramref name="feature"/> in WELCOME.</summary>
    public bool SupportsFeature(string feature) => Features.Contains(feature, StringComparer.Ordinal);

    /// <summary>
    /// The relay the connection is currently using (or last attempted). Null
    /// before the first <see cref="ConnectAsync(Uri, IReadOnlyList{string}, IReadOnlyDictionary{string, long}, CancellationToken)"/> call.
    /// </summary>
    public Uri? ActiveRelay { get; private set; }

    /// <summary>
    /// The ordered list of candidate relays the connection will try, in priority
    /// order. Populated by <c>ConnectAsync</c>; on failover the connection walks
    /// this list starting from the active relay.
    /// </summary>
    public IReadOnlyList<Uri> Relays => _relayCandidates;

    /// <summary>Per-relay failures from the most recent pass over the candidate list.</summary>
    public IReadOnlyList<RelayAttempt> LastAttempts => _lastAttempts;

    /// <summary>
    /// The app configuration (relay-independence trust anchor + default relays) this
    /// connection was created with.
    /// </summary>
    public VestaAppConfig AppConfig => _appConfig;

    /// <summary>
    /// The relay directory powering self-reconfiguration: default-relay bootstrap, owner-signed
    /// manifest adoption (anti-rollback), and the user's local relay override. Always present:
    /// relay independence is on by default.
    /// </summary>
    public RelayDirectory RelayDirectory => _relayDirectory!;

    /// <summary>
    /// Whether the connection is currently open.
    /// </summary>
    public bool IsConnected => _socket?.State == WebSocketState.Open;

    /// <summary>
    /// Create a connection for an app. The <paramref name="appConfig"/> is required: it carries the
    /// relay-independence trust anchor (the app owner's public key) and the compiled-in default
    /// relays, so relay self-reconfiguration (owner-signed manifest discovery, anti-rollback, and
    /// multi-relay failover) is on by default and the app never silently becomes abandonware.
    /// A file-backed <see cref="RelayDirectory"/> (cached under <c>~/.vesta/relays/</c>) is created
    /// automatically; pass a custom <paramref name="relayDirectory"/> to change persistence or to
    /// supply in-memory stores.
    /// </summary>
    public VestaConnection(
        string clientId,
        VestaAppConfig appConfig,
        IClientEventStore? localStore = null,
        VestaIdentity? identity = null,
        RelayDirectory? relayDirectory = null)
    {
        ArgumentNullException.ThrowIfNull(appConfig);

        _clientId = clientId;
        _appConfig = appConfig;
        _localStore = localStore;
        _identity = identity;

        AttachRelayDirectory(relayDirectory ?? RelayDirectory.CreateDefault(appConfig));
    }

    /// <summary>
    /// Create a connection for an app using <paramref name="identity"/> for both the client id and
    /// event signing. Equivalent to the primary constructor with <c>identity.ClientId</c>.
    /// </summary>
    public VestaConnection(
        VestaIdentity identity,
        VestaAppConfig appConfig,
        IClientEventStore? localStore = null,
        RelayDirectory? relayDirectory = null)
        : this(identity?.ClientId ?? throw new ArgumentNullException(nameof(identity)), appConfig, localStore, identity, relayDirectory)
    {
    }
    /// <summary>
    /// Connect using the relays resolved from the app config: the user override, then the latest
    /// owner-signed manifest, then the compiled-in defaults, in that precedence. This is the default
    /// connect path: relay selection, manifest adoption, and failover are handled for you. Use the
    /// <see cref="ConnectAsync(IReadOnlyList{Uri}, IReadOnlyList{string}, IReadOnlyDictionary{string, long}, CancellationToken)"/>
    /// overload only to force an explicit relay list (e.g. in tests).
    /// </summary>
    public Task ConnectAsync(
        IReadOnlyList<string> channels,
        IReadOnlyDictionary<string, long>? lastSequences = null,
        CancellationToken cancellationToken = default)
    {
        IReadOnlyList<Uri> candidates = _relayDirectory!.ResolveCandidates();
        if (candidates.Count == 0)
        {
            throw new InvalidOperationException(
                "No relays available: the app config declared no default relays and no manifest or override is set.");
        }
        return ConnectAsync(candidates, channels, lastSequences, cancellationToken);
    }

    /// <summary>
    /// Connect to a Vesta server and perform the HELLO/WELCOME handshake.
    /// </summary>
    public Task ConnectAsync(
        Uri serverUri,
        IReadOnlyList<string> channels,
        IReadOnlyDictionary<string, long>? lastSequences = null,
        CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(serverUri);
        return ConnectAsync([serverUri], channels, lastSequences, cancellationToken);
    }

    /// <summary>
    /// Connect to the first reachable relay in an ordered candidate list, performing
    /// the HELLO/WELCOME handshake. Candidates are tried in order; if the active
    /// relay later drops, reconnection walks the same list (failover). The list is
    /// the resolved priority order, e.g. user override, then signed-manifest relays,
    /// then app defaults.
    /// </summary>
    public async Task ConnectAsync(
        IReadOnlyList<Uri> relays,
        IReadOnlyList<string> channels,
        IReadOnlyDictionary<string, long>? lastSequences = null,
        CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(relays);
        if (relays.Count == 0)
        {
            throw new ArgumentException("At least one relay URI is required.", nameof(relays));
        }

        // Store for reconnection / failover
        _relayCandidates = relays;
        _channels = channels;
        _activeRelayIndex = 0;

        if (!await TryConnectCandidatesAsync(lastSequences, cancellationToken))
        {
            RelaysExhaustedInfo info = new(_lastAttempts, Passes: 1);

            // Ask the user (built-in page) and continue if they pick a relay that works.
            if (await AwaitRelayPickerAsync(info, cancellationToken))
            {
                return;
            }
            throw new RelaysExhaustedException(info);
        }
    }

    private WebRelayPicker GetRelayPicker()
    {
        lock (_pickerGate)
        {
            return _picker ??= new WebRelayPicker(this, _appConfig, RelayPickerLauncher);
        }
    }

    private void ShowRelayPicker(RelaysExhaustedInfo info)
    {
        if (!RelayPickerEnabled)
        {
            return;
        }

        try
        {
            GetRelayPicker().Show(info);
        }
        catch (Exception)
        {
            // The prompt is a convenience; never let it break the reconnect loop.
        }
    }

    /// <summary>
    /// Failed first connect: open the picker and wait until the user gets connected (true) or
    /// dismisses it (false).
    /// </summary>
    private async Task<bool> AwaitRelayPickerAsync(RelaysExhaustedInfo info, CancellationToken cancellationToken)
    {
        if (!RelayPickerEnabled)
        {
            return false;
        }

        WebRelayPicker picker;
        try
        {
            picker = GetRelayPicker();
            if (!picker.Show(info))
            {
                // Nobody can see the page (headless): fail fast rather than wait forever.
                return false;
            }
        }
        catch (Exception)
        {
            return false;
        }

        TaskCompletionSource<bool> outcome = new(TaskCreationOptions.RunContinuationsAsynchronously);
        void OnChanged(RelayRecoverySnapshot snapshot)
        {
            switch (snapshot.Phase)
            {
                case RelayRecoveryPhase.Healthy:
                    outcome.TrySetResult(true);
                    break;
                case RelayRecoveryPhase.Degraded:
                    outcome.TrySetResult(false);
                    break;
            }
        }

        picker.Session.OnChanged += OnChanged;
        try
        {
            OnChanged(picker.Session.Snapshot);
            return await outcome.Task.WaitAsync(cancellationToken);
        }
        finally
        {
            picker.Session.OnChanged -= OnChanged;
        }
    }

    /// <summary>
    /// Reconnect using the relay candidate list and channels from the original
    /// ConnectAsync call. Walks the candidate list starting from the active relay,
    /// so a dead primary fails over to the next relay. Uses stored channel positions
    /// from the local store for smart catch-up. Returns true if reconnection succeeded.
    /// </summary>
    public async Task<bool> ReconnectAsync(CancellationToken cancellationToken = default)
    {
        if (_relayCandidates.Count == 0 || _channels is null)
        {
            throw new InvalidOperationException("Cannot reconnect: ConnectAsync has not been called yet.");
        }

        // Serialized so the auto-reconnect loop and a user-triggered retry can't fight over the socket.
        await _reconnectGate.WaitAsync(cancellationToken);
        try
        {
            await CleanupAsync();

            bool success = await TryConnectCandidatesAsync(lastSequences: null, cancellationToken);
            if (success)
            {
                OnReconnected?.Invoke();
            }
            return success;
        }
        finally
        {
            _reconnectGate.Release();
        }
    }

    /// <summary>
    /// Attach a <see cref="RelayDirectory"/> so the connection automatically discovers, verifies,
    /// and adopts owner-signed relay manifests. Call this BEFORE <c>ConnectAsync</c>: on connect the
    /// connection subscribes to the manifest channel, and accepted manifests refresh the candidate
    /// list (firing <see cref="OnManifestApplied"/>). The new relays take effect on the next failover,
    /// or call <see cref="ReconnectAsync"/> / <see cref="SwitchRelayAsync"/> to switch immediately.
    /// </summary>
    public void AttachRelayDirectory(RelayDirectory directory)
    {
        ArgumentNullException.ThrowIfNull(directory);

        if (_relayDirectory is not null)
        {
            OnEvent -= HandleManifestEvent;
            OnEventsBatch -= HandleManifestBatch;
        }

        _relayDirectory = directory;
        OnEvent += HandleManifestEvent;
        OnEventsBatch += HandleManifestBatch;
    }

    private void HandleManifestEvent(EventMessage message)
    {
        if (_relayDirectory is null || message.Event.ChannelId != _relayDirectory.ManifestChannel)
        {
            return;
        }
        ApplyManifestFromEvent(message.Event);
    }

    private void HandleManifestBatch(EventsBatchMessage batch)
    {
        if (_relayDirectory is null || batch.ChannelId != _relayDirectory.ManifestChannel)
        {
            return;
        }
        foreach (SequencedEvent sequenced in batch.Events)
        {
            ApplyManifestFromEvent(sequenced.Event);
        }
    }

    private void ApplyManifestFromEvent(VestaEvent evt)
    {
        if (evt.EventType != RelayManifest.EventType)
        {
            return;
        }

        RelayManifest? manifest;
        try
        {
            manifest = evt.Payload.Deserialize<RelayManifest>(_jsonOptions);
        }
        catch (JsonException)
        {
            return;
        }

        if (manifest is null || !_relayDirectory!.TryApplyManifest(manifest))
        {
            return;
        }

        UpdateRelayCandidates(_relayDirectory.ResolveCandidates());
        OnManifestApplied?.Invoke(manifest);
    }

    /// <summary>
    /// Replace the relay candidate list, e.g. after a newer owner-signed manifest is applied.
    /// Keeps the currently-active relay as the starting point if it is still present in the new
    /// list; otherwise resets to the top. Does not reconnect: failover adopts the new list on the
    /// next drop, or call <see cref="ReconnectAsync"/> to switch immediately.
    /// </summary>
    public void UpdateRelayCandidates(IReadOnlyList<Uri> relays)
    {
        ArgumentNullException.ThrowIfNull(relays);
        if (relays.Count == 0)
        {
            throw new ArgumentException("At least one relay URI is required.", nameof(relays));
        }

        _relayCandidates = relays;

        int activeIndex = -1;
        if (ActiveRelay is not null)
        {
            for (int i = 0; i < relays.Count; i++)
            {
                if (relays[i] == ActiveRelay)
                {
                    activeIndex = i;
                    break;
                }
            }
        }
        _activeRelayIndex = activeIndex >= 0 ? activeIndex : 0;
    }

    /// <summary>
    /// Switch to a specific relay and reconnect immediately. The relay must be one of the
    /// current <see cref="Relays"/> candidates. Returns true if the switch connected.
    /// </summary>
    public async Task<bool> SwitchRelayAsync(Uri relay, CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(relay);

        int index = -1;
        for (int i = 0; i < _relayCandidates.Count; i++)
        {
            if (_relayCandidates[i] == relay)
            {
                index = i;
                break;
            }
        }
        if (index < 0)
        {
            throw new ArgumentException($"Relay '{relay}' is not in the current candidate list.", nameof(relay));
        }

        _activeRelayIndex = index;
        return await ReconnectAsync(cancellationToken);
    }

    /// <summary>
    /// Move to a relay the user chose, the individual escape hatch that always wins locally. The
    /// override can carry an app namespace to use on that relay (channels are remapped transparently)
    /// and ask for the namespace to be registered on connect. The choice is held as pending and only
    /// persisted once the relay has accepted the app; otherwise it is discarded and the previous
    /// state restored, so a bad pick can never strand the app.
    /// </summary>
    public async Task<RelayAdoptResult> AdoptRelayAsync(RelayOverride relayOverride, CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(relayOverride);

        RelayDirectory directory = _relayDirectory!;
        TaskCompletionSource<string?> failure = new(TaskCreationOptions.RunContinuationsAsynchronously);
        _probationFailure = failure;
        _namespaceConfirmed = false;
        try
        {
            directory.SetUserOverride(relayOverride, persist: false);
            UpdateRelayCandidates(directory.ResolveCandidates());
            bool connected = await SwitchRelayAsync(relayOverride.Relay, cancellationToken);
            bool onTarget = connected && ActiveRelay == relayOverride.Relay;

            string? reason;
            if (onTarget)
            {
                if (!failure.Task.IsCompleted && !_namespaceConfirmed)
                {
                    using CancellationTokenSource delayCts = CancellationTokenSource.CreateLinkedTokenSource(cancellationToken);
                    await Task.WhenAny(failure.Task, Task.Delay(RelayAdoptProbation, delayCts.Token));
                    delayCts.Cancel();
                }

                if (!failure.Task.IsCompleted)
                {
                    directory.CommitPendingOverride();
                    return new RelayAdoptResult(true);
                }

                reason = failure.Task.Result;
            }
            else
            {
                reason = _lastAttempts.FirstOrDefault(a => a.Relay == relayOverride.Relay)?.Reason ?? "Could not connect";
            }

            directory.DiscardPendingOverride();
            UpdateRelayCandidates(directory.ResolveCandidates());
            if (onTarget)
            {
                await ReconnectAsync(cancellationToken);
            }

            return new RelayAdoptResult(false, reason);
        }
        catch (OperationCanceledException)
        {
            directory.DiscardPendingOverride();
            throw;
        }
        finally
        {
            _probationFailure = null;
        }
    }

    /// <summary>
    /// Clear the user's local relay override, reverting to owner-manifest / default resolution, and
    /// reconnect using the freshly resolved candidate list. Returns true if reconnection succeeded.
    /// </summary>
    public async Task<bool> ClearUserRelayOverrideAsync(CancellationToken cancellationToken = default)
    {
        _relayDirectory!.ClearUserOverride();
        UpdateRelayCandidates(_relayDirectory.ResolveCandidates());
        return await ReconnectAsync(cancellationToken);
    }

    /// <summary>
    /// Walk the candidate list once, starting at the active relay, attempting each
    /// until one connects. On success, updates <see cref="ActiveRelay"/> and fires
    /// <see cref="OnRelaySwitched"/> if the relay changed. Returns false if every
    /// candidate failed.
    /// </summary>
    private async Task<bool> TryConnectCandidatesAsync(
        IReadOnlyDictionary<string, long>? lastSequences,
        CancellationToken cancellationToken)
    {
        int count = _relayCandidates.Count;
        List<RelayAttempt> failures = [];
        _lastAttempts = failures;
        for (int offset = 0; offset < count; offset++)
        {
            cancellationToken.ThrowIfCancellationRequested();

            int index = (_activeRelayIndex + offset) % count;
            Uri candidate = _relayCandidates[index];
            try
            {
                await ConnectInternalAsync(candidate, lastSequences, cancellationToken);
            }
            catch (OperationCanceledException) when (cancellationToken.IsCancellationRequested)
            {
                throw;
            }
            catch (Exception ex)
            {
                // This candidate is unreachable: record why, clean up and try the next one.
                failures.Add(new RelayAttempt(candidate, DescribeFailure(ex)));
                await CleanupAsync();
                continue;
            }

            bool switched = ActiveRelay != candidate;
            _activeRelayIndex = index;
            ActiveRelay = candidate;
            if (switched)
            {
                OnRelaySwitched?.Invoke(candidate);
            }
            _ = RefreshPeerCacheAsync(candidate);
            return true;
        }

        return false;
    }

    private static string DescribeFailure(Exception ex)
        => ex is WebSocketException { InnerException: not null } wse ? wse.InnerException!.Message : ex.Message;

    // Best-effort: remember verified federation peers so recovery has hints if every known relay dies.
    private async Task RefreshPeerCacheAsync(Uri relay)
    {
        IPeerCacheStore? cache = _relayDirectory?.PeerCache;
        if (cache is null || !FederationClient.ToFederationBaseUrl(relay, out Uri? baseUrl))
        {
            return;
        }

        try
        {
            _federation ??= new FederationClient(_appConfig);
            IReadOnlyList<DiscoveredRelay> peers = await _federation.ListAllRelaysAsync(baseUrl!);
            if (peers.Count > 0)
            {
                cache.Save(peers);
            }
        }
        catch
        {
            // Cache refresh must never disturb a healthy connection.
        }
    }

    private async Task ConnectInternalAsync(
        Uri relay,
        IReadOnlyDictionary<string, long>? lastSequences,
        CancellationToken cancellationToken)
    {
        ResolveActiveNamespace(relay);
        _heldChannels.Clear();
        _socket = new ClientWebSocket();
        await _socket.ConnectAsync(relay, cancellationToken);

        // Build lastSequences for catch-up: include ALL subscribed channels.
        // Channels with no local position get 0 (meaning "send me everything").
        Dictionary<string, long> sequences = new();
        IReadOnlyDictionary<string, long>? stored = null;
        if (_localStore is not null)
        {
            if (!_timelinesLoaded)
            {
                _sequences.Load(await _localStore.GetTimelinesAsync(cancellationToken));
                _timelinesLoaded = true;
            }
            stored = await _localStore.GetChannelPositionsAsync(cancellationToken);
            _sequences.Observe(stored);
        }

        if (lastSequences is not null)
        {
            foreach (KeyValuePair<string, long> kvp in lastSequences)
            {
                sequences[kvp.Key] = kvp.Value;
            }
        }
        else if (stored is not null)
        {
            foreach (KeyValuePair<string, long> kvp in stored)
            {
                sequences[kvp.Key] = kvp.Value;
            }
        }

        // Ensure every subscribed channel has an entry (default to 0 = full catch-up)
        foreach (string ch in _channels!)
        {
            sequences.TryAdd(ch, 0);
        }

        _sequences.Observe(sequences);
        (Dictionary<string, long> relaySequences, Dictionary<string, IReadOnlyDictionary<string, long>>? positions) =
            _sequences.ForHello(sequences);

        // Send HELLO
        string? publicKeyBase64Url = _identity is not null
            ? Base64Url.Encode(_identity.PublicKey)
            : null;

        // When registering the namespace on connect, HELLO goes out empty (the relay would reject
        // channels of an unregistered namespace) and the channels are subscribed after registration.
        bool registerFirst = _registerOnConnect;
        HelloMessage hello = new(
            ClientId: _clientId,
            Channels: registerFirst ? [] : _channels!.ToList(),
            LastSequences: registerFirst ? new Dictionary<string, long>() : relaySequences,
            ProtocolVersion: ProtocolVersion.Current,
            PublicKey: publicKeyBase64Url,
            ProofSupported: _identity is not null ? true : null,
            Positions: registerFirst ? null : positions,
            Client: ClientSoftware,
            App: registerFirst ? null : new AppClaim(ActiveAppId, _appConfig.Fingerprint));

        await SendAsync(hello, cancellationToken);

        // Receive WELCOME (and possibly a CHALLENGE or error messages before it)
        string? handshakeError = null;
        while (true)
        {
            ProtocolMessage? raw = await ReceiveOneAsync(cancellationToken);
            if (raw is WelcomeMessage { ProtocolVersion: < ProtocolVersion.Current } older)
            {
                throw new InvalidOperationException(
                    $"{ProtocolVersion.MismatchCode}: " +
                    ProtocolVersion.DescribeMismatch(relay: older.ProtocolVersion, client: ProtocolVersion.Current));
            }
            ProtocolMessage? response = raw is null ? null : MapInbound(raw);

            if (response is ChallengeMessage challenge && _identity is not null)
            {
                // A relay that verifies key possession wants the nonce signed before it says WELCOME.
                await SendAsync(new ProveMessage(HelloProof.Sign(_identity, challenge.Nonce)), cancellationToken);
            }
            else if (response is WelcomeMessage welcome)
            {
                ServerId = welcome.ServerId;
                Channels = welcome.Channels;
                Features = welcome.Features;
                _namespaceConfirmed = !registerFirst
                    && _channels!.Count > 0
                    && welcome.Channels.Any(c => _channels.Contains(c));
                _sequences.Enter(welcome.Epoch, _channels!, welcome.LatestSequences, welcome.PrivateChannels);
                await PersistTimelinesAsync(cancellationToken);
                break;
            }
            else if (response is ErrorMessage error)
            {
                handshakeError = $"{error.Code}: {error.Message}";
                HandleErrorMessage(error);
            }
            else if (response is null)
            {
                throw new InvalidOperationException(handshakeError ?? "Connection closed during handshake");
            }
        }

        if (registerFirst)
        {
            await RegisterNamespaceAsync(cancellationToken);
        }

        // Start the background receive loop
        _receiveCts = new CancellationTokenSource();
        _receiveLoop = Task.Run(() => ReceiveLoopAsync(_receiveCts.Token));

        if (registerFirst)
        {
            foreach (string ch in _channels!)
            {
                await SubscribeAsync(ch, sequences[ch] + 1, cancellationToken);
            }
            Channels = _channels!;
        }

        // If a relay directory is attached, make sure we are subscribed to the manifest channel
        // so we discover owner-signed relay changes even if the app did not list it explicitly.
        if (_relayDirectory is not null && !_channels!.Contains(_relayDirectory.ManifestChannel))
        {
            await SubscribeAsync(_relayDirectory.ManifestChannel, fromSequence: 0, cancellationToken);
        }

        // Flush any pending outbox events
        if (_localStore is not null)
        {
            await FlushOutboxAsync(cancellationToken);

            if (_appConfig.HistoryCopy == HistoryCopy.OwnEvents && SupportsFeature(RelayFeatures.HistoryCopy))
            {
                CancellationToken disconnected = _receiveCts.Token;
                HistoryCopyRun run = new(_localStore, _sequences.Epoch, _receiveLoop, disconnected);
                _ = Task.Run(() => CopyHistoryAsync(run, _channels!), CancellationToken.None);
            }
        }
    }

    /// <summary>Pause between copied events, so they leave most of the per-client rate limit to live ones.</summary>
    internal static TimeSpan HistoryCopyInterval { get; set; } = TimeSpan.FromMilliseconds(200);

    private static readonly TimeSpan CopyReplyTimeout = TimeSpan.FromSeconds(30);
    private const int MaxRefusedCopies = 3;

    private sealed record HistoryCopyRun(IClientEventStore Store, string Epoch, Task Connection, CancellationToken Disconnected);

    private sealed record CopyInFlight(VestaEvent Event, TaskCompletionSource<ErrorMessage?> Reply);

    /// <summary>
    /// Re-publish this device's own events that came from other relays. Progress is saved per event, and
    /// appends are idempotent on event id, so an interrupted copy just continues on the next connect.
    /// </summary>
    private async Task CopyHistoryAsync(HistoryCopyRun run, IReadOnlyList<string> channels)
    {
        try
        {
            foreach (string channelId in channels)
            {
                await CopyChannelAsync(run, channelId);
            }
        }
        catch (Exception)
        {
            // Connection or store went away: the next connect resumes from the saved position.
        }
    }

    private async Task CopyChannelAsync(HistoryCopyRun run, string channelId)
    {
        int refused = 0;
        foreach ((long after, long through) in _sequences.CopyRanges(channelId, run.Epoch))
        {
            long cursor = after;
            while (await run.Store.GetOwnEventsAsync(channelId, cursor, through, cancellationToken: run.Disconnected) is { Count: > 0 } page)
            {
                foreach (SequencedEvent own in page)
                {
                    cursor = own.Sequence;
                    if (own.Event.ClientId == _clientId && _appConfig.HistoryCopyFilter?.Invoke(own.Event) != false)
                    {
                        ErrorMessage? refusal = await CopyEventAsync(own.Event, run);

                        // QUOTA_EXCEEDED can mean this one event is too big, or that nothing fits any more.
                        // Anything else is about the channel or the app, so trying further events is pointless.
                        if (refusal is not null && (refusal.Code != VestaErrorCodes.QuotaExceeded || ++refused >= MaxRefusedCopies))
                            return;
                        if (refusal is not null) continue;
                        refused = 0;
                    }

                    if (refused > 0) continue;
                    _sequences.MarkCopied(channelId, run.Epoch, own.Sequence);
                    await PersistTimelinesAsync(run.Disconnected);
                }
            }

            if (refused > 0) return;
            _sequences.MarkCopied(channelId, run.Epoch, through);
            await PersistTimelinesAsync(run.Disconnected);
        }
    }

    /// <summary>Returns null once the relay has the event, or the error if it will never take it.</summary>
    private async Task<ErrorMessage?> CopyEventAsync(VestaEvent evt, HistoryCopyRun run)
    {
        TimeSpan retryDelay = TimeSpan.FromSeconds(5);
        while (true)
        {
            TaskCompletionSource<ErrorMessage?> reply = new(TaskCreationOptions.RunContinuationsAsynchronously);
            CopyInFlight copy = new(evt, reply);
            _copyInFlight = copy;
            ErrorMessage? error;
            try
            {
                // Sent without Replace: it would remove a newer event of this type published here already.
                await SendAsync(ToPublish(evt), run.Disconnected);
                await Task.WhenAny(reply.Task, run.Connection).WaitAsync(CopyReplyTimeout, run.Disconnected);
                if (!reply.Task.IsCompleted) throw new InvalidOperationException("Connection closed while copying history");
                error = await reply.Task;
            }
            finally
            {
                Interlocked.CompareExchange(ref _copyInFlight, null, copy);
            }

            if (error is not null && (error.Code == VestaErrorCodes.ChannelNotPrivate || !VestaErrorCodes.Classify(error.Code).IsTransient))
                return error;


            await Task.Delay(error is null ? HistoryCopyInterval : retryDelay, run.Disconnected);
            if (error is null) return null;
            retryDelay = TimeSpan.FromSeconds(Math.Min(retryDelay.TotalSeconds * 2, 300));
        }
    }

    /// <summary>Replies to copied events are the SDK's own business: the app never published them now.</summary>
    private bool HandleCopyReply(ProtocolMessage message)
    {
        if (Volatile.Read(ref _copyInFlight) is not CopyInFlight copy) return false;

        switch (message)
        {
            case AckMessage ack when ack.EventId == copy.Event.Id:
                // Already stored under its original sequence; this records the position on the new relay.
                _ = _localStore!.StoreEventAsync(new SequencedEvent(copy.Event, ack.Sequence, DateTimeOffset.UtcNow));
                copy.Reply.TrySetResult(null);
                return true;
            case ErrorMessage error when error.EventId == copy.Event.Id:
                copy.Reply.TrySetResult(error);
                return true;
            default:
                return false;
        }
    }

    private async Task PersistTimelinesAsync(CancellationToken cancellationToken)
    {
        await _timelineLock.WaitAsync(cancellationToken);
        try
        {
            foreach ((string channelId, IReadOnlyList<TimelineSegment> segments) in _sequences.TakeChanges())
            {
                if (_localStore is not null)
                    await _localStore.SaveTimelineAsync(channelId, segments, cancellationToken);
            }
        }
        finally
        {
            _timelineLock.Release();
        }
    }

    private ProtocolMessage ToRelaySequences(ProtocolMessage message) => message switch
    {
        SubscribeMessage { FromSequence: long from } s => s with { FromSequence = _sequences.ToRelayFrom(s.ChannelId, from) },
        FetchMessage f => f with
        {
            FromSequence = _sequences.ToRelayFrom(f.ChannelId, f.FromSequence),
            ToSequence = f.ToSequence is long to ? _sequences.ToRelayThrough(f.ChannelId, to) : null,
        },
        _ => message,
    };

    private ProtocolMessage ToLocalSequences(ProtocolMessage message) => message switch
    {
        EventMessage e => e with { Sequence = _sequences.ToLocal(e.ChannelId, e.Sequence) },
        EventsBatchMessage b => b with
        {
            Events = b.Events.Select(s => s with { Sequence = _sequences.ToLocal(b.ChannelId, s.Sequence) }).ToList(),
        },
        AckMessage a => a with { Sequence = _sequences.ToLocal(a.ChannelId, a.Sequence) },
        _ => message,
    };

    // Namespace remap: the user may run the app under a different namespace on one relay. The app and
    // its local store always see canonical channel ids; only the wire carries the remote namespace.
    private void ResolveActiveNamespace(Uri candidate)
    {
        RelayOverride? active = _relayDirectory?.ActiveOverride;
        bool applies = active is not null && active.Relay == candidate;
        string? ns = applies ? active!.AppId : null;
        _remoteAppId = string.IsNullOrEmpty(ns) || ns == _appConfig.AppId ? null : ns;
        _registerOnConnect = applies && active!.RegisterApp;
    }

    private string ActiveAppId => _remoteAppId ?? _appConfig.AppId;

    private string ToRemote(string channelId) => RemapChannel(channelId, _appConfig.AppId, _remoteAppId);

    private string ToLocal(string channelId) => RemapChannel(channelId, _remoteAppId, _appConfig.AppId);

    internal static string RemapChannel(string channelId, string? from, string? to)
    {
        if (from is null || to is null || from == to || ChannelId.IsProtocolChannel(channelId))
        {
            return channelId;
        }

        return AppId.ExtractFromChannelId(channelId) == from ? to + channelId[from.Length..] : channelId;
    }

    private ProtocolMessage MapOutbound(ProtocolMessage message)
    {
        if (_remoteAppId is null)
        {
            return message;
        }

        return message switch
        {
            HelloMessage h => h with
            {
                Channels = h.Channels.Select(ToRemote).ToList(),
                LastSequences = RemapKeys(h.LastSequences, ToRemote),
                Positions = h.Positions?.ToDictionary(kvp => kvp.Key, kvp => RemapKeys(kvp.Value, ToRemote)),
            },
            PublishMessage p => RemapPublish(p),
            SubscribeMessage s => s with { ChannelId = ToRemote(s.ChannelId) },
            UnsubscribeMessage u => u with { ChannelId = ToRemote(u.ChannelId) },
            FetchMessage f => f with { ChannelId = ToRemote(f.ChannelId) },
            CreateChannelMessage c => c with { ChannelId = ToRemote(c.ChannelId) },
            GrantAccessMessage g => g with { ChannelId = ToRemote(g.ChannelId) },
            RevokeAccessMessage r => r with { ChannelId = ToRemote(r.ChannelId) },
            DeleteChannelMessage d => d with { ChannelId = ToRemote(d.ChannelId) },
            _ => message,
        };
    }

    // The signature covers the channel id, so a remapped event must be signed again under the remote id.
    private PublishMessage RemapPublish(PublishMessage publish)
    {
        string remote = ToRemote(publish.Event.ChannelId);
        if (remote == publish.Event.ChannelId)
        {
            return publish;
        }

        VestaEvent remapped = publish.Event with { ChannelId = remote, Signature = null };
        if (_identity is not null)
        {
            remapped = EventSigner.SignEvent(remapped, _identity);
        }

        return publish with { ChannelId = remote, Event = remapped };
    }

    private ProtocolMessage MapInbound(ProtocolMessage message)
    {
        if (_remoteAppId is null)
        {
            return message;
        }

        return message switch
        {
            WelcomeMessage w => w with
            {
                Channels = w.Channels.Select(ToLocal).ToList(),
                LatestSequences = RemapKeys(w.LatestSequences, ToLocal),
                PrivateChannels = w.PrivateChannels.Select(ToLocal).ToList(),
            },
            EventMessage e => e with { ChannelId = ToLocal(e.ChannelId), Event = LocalizeEvent(e.Event) },
            EventsBatchMessage b => b with
            {
                ChannelId = ToLocal(b.ChannelId),
                Events = b.Events.Select(s => s with { Event = LocalizeEvent(s.Event) }).ToList(),
            },
            AckMessage a => a with { ChannelId = ToLocal(a.ChannelId) },
            ErrorMessage err => err with { ChannelId = err.ChannelId is null ? null : ToLocal(err.ChannelId) },
            _ => message,
        };
    }

    private static IReadOnlyDictionary<string, long> RemapKeys(IReadOnlyDictionary<string, long> source, Func<string, string> map)
        => source.ToDictionary(kvp => map(kvp.Key), kvp => kvp.Value);

    private VestaEvent LocalizeEvent(VestaEvent evt) => evt with { ChannelId = ToLocal(evt.ChannelId) };

    // REGISTER_APP is answered with an ACK for the app id; an existing registration is fine to reuse
    // (access to its channels is still gated by the relay).
    private async Task RegisterNamespaceAsync(CancellationToken cancellationToken)
    {
        string ns = ActiveAppId;
        await RegisterAppAsync(ns, cancellationToken);

        while (true)
        {
            ProtocolMessage? response = await ReceiveOneAsync(cancellationToken);
            switch (response)
            {
                case null:
                    throw new InvalidOperationException("Connection closed during app registration");
                case AckMessage ack when ack.EventId == Guid.Empty && ack.ChannelId == ns:
                    _namespaceConfirmed = true;
                    return;
                case ErrorMessage { Code: "DUPLICATE_APP" }:
                    return;
                case ErrorMessage error:
                    HandleErrorMessage(MapInbound(error) as ErrorMessage ?? error);
                    throw new InvalidOperationException($"{error.Code}: {error.Message}");
            }
        }
    }

    /// <summary>
    /// Publish an event to a channel.
    /// If connected, sends immediately. If disconnected and a local store is configured,
    /// enqueues to the outbox for sync on reconnect.
    /// Events are automatically signed if an identity is configured.
    /// </summary>
    public async Task PublishAsync(VestaEvent evt, CancellationToken cancellationToken = default)
    {
        // Auto-sign if identity is present and event is not already signed
        VestaEvent eventToPublish = (_identity is not null && evt.Signature is null)
            ? EventSigner.SignEvent(evt, _identity)
            : evt;

        if (IsConnected)
        {
            _pendingPublishes[eventToPublish.Id] = eventToPublish;
            await SendAsync(ToPublish(eventToPublish), cancellationToken);
        }
        else if (_localStore is not null)
        {
            await _localStore.EnqueueOutboxAsync(eventToPublish, cancellationToken);
        }
        else
        {
            throw new InvalidOperationException("Not connected and no local store configured for offline publishing");
        }
    }

    /// <summary>
    /// Accept that a channel this device knows as private is public from now on. Without this, events for it are
    /// held back from every relay where the channel is not private. Sends what was held.
    /// </summary>
    public async Task AllowPublicChannelAsync(string channelId, CancellationToken cancellationToken = default)
    {
        _sequences.ForgetPrivate(channelId);
        await PersistTimelinesAsync(cancellationToken);
        _heldChannels.TryRemove(channelId, out _);
        if (IsConnected) await FlushOutboxAsync(cancellationToken);
    }

    private PublishMessage ToPublish(VestaEvent evt)
        => new(evt.ChannelId, evt, _sequences.IsPrivate(evt.ChannelId) ? true : null);

    private static string NotPrivateReason(string channelId)
        => $"Channel '{channelId}' is private, but not on this relay. Its events are held back until it is.";

    private void NoteVisibility(AckMessage ack)
    {
        if (ack.Private is not bool isPrivate) return;
        _sequences.NoteVisibility(ack.ChannelId, isPrivate);

        if (isPrivate && _heldChannels.TryRemove(ack.ChannelId, out _))
            _ = Task.Run(FlushHeldAsync);
    }

    private async Task FlushHeldAsync()
    {
        try
        {
            await FlushOutboxAsync(CancellationToken.None);
        }
        catch (Exception)
        {
            // Connection went away: the next connect flushes the outbox again.
        }
    }

    /// <summary>
    /// Ask a reachable relay which relays host this app (federation gossip), or, with
    /// <paramref name="includeAll"/>, which relays it knows about at all. Results are show-only:
    /// descriptors are signature-checked and owner-matched, but never adopted automatically.
    /// </summary>
    public async Task<IReadOnlyList<DiscoveredRelay>> DiscoverRelaysAsync(
        bool includeAll = false,
        CancellationToken cancellationToken = default)
    {
        Uri? entryRelay = ActiveRelay ?? _relayCandidates.FirstOrDefault();
        if (entryRelay is null || !FederationClient.ToFederationBaseUrl(entryRelay, out Uri? baseUrl) || baseUrl is null)
        {
            throw new InvalidOperationException("No relay available to query for discovery.");
        }

        _federation ??= new FederationClient(_appConfig);
        return includeAll
            ? await _federation.ListAllRelaysAsync(baseUrl, cancellationToken)
            : await _federation.DiscoverRelaysForAppAsync(baseUrl, cancellationToken);
    }

    /// <summary>
    /// Sign and publish a new owner relay manifest that steers every client of this app to
    /// <paramref name="relays"/> (in preference order). Requires the identity this connection was
    /// created with to be the app owner, i.e. the key matching <see cref="VestaAppConfig.OwnerPublicKey"/>.
    /// </summary>
    public async Task<RelayManifest> PublishRelayManifestAsync(
        IReadOnlyList<Uri> relays,
        CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(relays);
        if (relays.Count == 0)
        {
            throw new ArgumentException("At least one relay URI is required.", nameof(relays));
        }
        if (_identity is null || !_identity.PublicKey.AsSpan().SequenceEqual(_appConfig.OwnerPublicKey))
        {
            throw new InvalidOperationException("Only the app owner's identity can publish a relay manifest.");
        }

        RelayManifest manifest = new()
        {
            AppId = _appConfig.AppId,
            Version = (RelayDirectory.CurrentManifest?.Version ?? 0) + 1,
            IssuedAt = DateTimeOffset.UtcNow,
            Relays = relays.Select((url, index) => new RelayEndpoint(url.ToString(), index)).ToList(),
            OwnerPublicKey = string.Empty,
        };
        RelayManifest signed = ManifestSigner.Sign(manifest, _identity);

        VestaEvent manifestEvent = new(
            Id: Guid.NewGuid(),
            ChannelId: RelayManifest.ChannelFor(_appConfig.AppId),
            Timestamp: DateTimeOffset.UtcNow,
            ClientId: _clientId,
            EventType: RelayManifest.EventType,
            Payload: JsonSerializer.SerializeToElement(signed, _jsonOptions));

        await PublishAsync(manifestEvent, cancellationToken);

        // The relay does not send an event back to its publisher, and the next manifest needs a higher version.
        ApplyManifestFromEvent(manifestEvent);
        return signed;
    }

    /// <summary>
    /// Subscribe to a channel, optionally requesting catch-up from a sequence.
    /// </summary>
    public async Task SubscribeAsync(string channelId, long? fromSequence = null, CancellationToken cancellationToken = default)
    {
        SubscribeMessage message = new(channelId, fromSequence);
        await SendAsync(message, cancellationToken);
    }

    /// <summary>
    /// Unsubscribe from a channel.
    /// </summary>
    public async Task UnsubscribeAsync(string channelId, CancellationToken cancellationToken = default)
    {
        UnsubscribeMessage message = new(channelId);
        await SendAsync(message, cancellationToken);
    }

    /// <summary>
    /// Fetch historical events from a channel.
    /// </summary>
    public async Task FetchAsync(string channelId, long fromSequence, long? toSequence = null, int? limit = null, CancellationToken cancellationToken = default)
    {
        FetchMessage message = new(channelId, fromSequence, toSequence, limit);
        await SendAsync(message, cancellationToken);
    }

    /// <summary>
    /// Fetches every event of a channel from <paramref name="fromSequence"/> (through <paramref name="toSequence"/>
    /// when set), one <c>FETCH</c> page at a time, and returns them in sequence order.
    /// <para>
    /// The relay caps a page at its <c>Protocol:MaxFetchLimit</c> (default 1000), which the client cannot know,
    /// so paging continues until the relay answers with an empty page. The batches are matched by channel id:
    /// do not run this on a channel while another fetch or a catch-up <c>SUBSCRIBE</c> for it is in flight.
    /// </para>
    /// </summary>
    /// <param name="pageSize">The <c>limit</c> requested per page (the relay may return fewer).</param>
    /// <param name="pageTimeout">How long to wait for each page. Defaults to 10 seconds.</param>
    /// <exception cref="InvalidOperationException">The relay refused the fetch (for example <c>ACCESS_DENIED</c>).</exception>
    /// <exception cref="TimeoutException">A page did not arrive within <paramref name="pageTimeout"/>.</exception>
    public async Task<IReadOnlyList<SequencedEvent>> FetchAllAsync(
        string channelId,
        long fromSequence = 0,
        long? toSequence = null,
        int pageSize = 1000,
        TimeSpan? pageTimeout = null,
        CancellationToken cancellationToken = default)
    {
        ArgumentOutOfRangeException.ThrowIfLessThan(pageSize, 1);

        List<SequencedEvent> all = [];
        long next = fromSequence;
        TimeSpan timeout = pageTimeout ?? TimeSpan.FromSeconds(10);

        while (toSequence is null || next <= toSequence)
        {
            TaskCompletionSource<IReadOnlyList<SequencedEvent>> page = new(TaskCreationOptions.RunContinuationsAsynchronously);

            void OnBatch(EventsBatchMessage batch)
            {
                if (batch.ChannelId == channelId)
                    page.TrySetResult(batch.Events);
            }

            void OnFetchError(ErrorMessage error)
            {
                if (error.ChannelId == channelId)
                    page.TrySetException(new InvalidOperationException($"{error.Code}: {error.Message}"));
            }

            OnEventsBatch += OnBatch;
            OnError += OnFetchError;
            try
            {
                await FetchAsync(channelId, next, toSequence, pageSize, cancellationToken);

                IReadOnlyList<SequencedEvent> events;
                using CancellationTokenSource timeoutSource = CancellationTokenSource.CreateLinkedTokenSource(cancellationToken);
                timeoutSource.CancelAfter(timeout);
                try
                {
                    events = await page.Task.WaitAsync(timeoutSource.Token);
                }
                catch (OperationCanceledException) when (!cancellationToken.IsCancellationRequested)
                {
                    throw new TimeoutException($"No FETCH page for '{channelId}' from sequence {next} within {timeout}.");
                }

                if (events.Count == 0)
                    break;

                all.AddRange(events);
                next = events[^1].Sequence + 1;
            }
            finally
            {
                OnEventsBatch -= OnBatch;
                OnError -= OnFetchError;
            }
        }

        return all;
    }

    /// <summary>
    /// Fetches the channel of <paramref name="backup"/> (every page) and returns the identity from the first blob
    /// that decrypts under its keys, or <c>null</c> if the relay holds no backup for that (app, username, password).
    /// This connection's own identity is irrelevant: a throwaway one is fine. See <see cref="FetchAllAsync"/> for
    /// the paging rules and exceptions.
    /// </summary>
    public async Task<VestaIdentity?> RestoreIdentityAsync(
        RelayBackup backup,
        TimeSpan? pageTimeout = null,
        CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(backup);
        IReadOnlyList<SequencedEvent> events = await FetchAllAsync(
            backup.ChannelId, pageTimeout: pageTimeout, cancellationToken: cancellationToken);
        return backup.Restore(events.Select(e => e.Event));
    }

    /// <summary>
    /// One call for "I lost every device": derives the backup keys from (app, <paramref name="username"/>,
    /// <paramref name="password"/>), connects to a relay with a throwaway identity, fetches the backup and returns
    /// the player's real identity, or <c>null</c> if there is no matching backup (a wrong password is
    /// indistinguishable from an unknown username). The derivation takes about a second of CPU.
    /// </summary>
    /// <param name="relays">Relays to try in order; defaults to the ones resolved from <paramref name="appConfig"/>.</param>
    public static async Task<VestaIdentity?> RecoverIdentityAsync(
        VestaAppConfig appConfig,
        string username,
        string password,
        IdentityBackupOptions? options = null,
        IReadOnlyList<Uri>? relays = null,
        CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(appConfig);
        RelayBackup backup = await Task.Run(
            () => RelayBackup.Derive(appConfig.AppId, username, password, options), cancellationToken);

        using VestaIdentity throwaway = VestaIdentity.Generate();
        await using VestaConnection connection = new(throwaway, appConfig);
        if (relays is null)
            await connection.ConnectAsync([], cancellationToken: cancellationToken);
        else
            await connection.ConnectAsync(relays, [], cancellationToken: cancellationToken);
        return await connection.RestoreIdentityAsync(backup, cancellationToken: cancellationToken);
    }

    /// <summary>
    /// Create a channel with explicit visibility and initial members.
    /// <c>private</c>: only the caller (admin) and listed members can read or publish.
    /// <c>broadcast</c>: anyone can subscribe/fetch, only the caller and listed members can publish.
    /// <paramref name="encrypted"/> marks the channel end-to-end encrypted (requires <c>private</c>):
    /// the relay then refuses any app payload that is not an <see cref="EncryptedPayload"/> envelope
    /// (<c>ENCRYPTION_REQUIRED</c>). Throws <see cref="NotSupportedException"/> when the connected
    /// relay does not advertise <see cref="RelayFeatures.EncryptedChannels"/>, because such a relay
    /// would silently ignore the flag and store plaintext.
    /// The caller is auto-subscribed.
    /// </summary>
    public async Task CreateChannelAsync(
        string channelId,
        string visibility = "private",
        IReadOnlyList<string>? initialMembers = null,
        bool encrypted = false,
        CancellationToken cancellationToken = default)
    {
        if (encrypted && !SupportsFeature(RelayFeatures.EncryptedChannels))
        {
            throw new NotSupportedException(
                $"The connected relay does not support encrypted channels (missing '{RelayFeatures.EncryptedChannels}' in WELCOME).");
        }

        CreateChannelMessage message = new(channelId, visibility, initialMembers ?? [], encrypted ? true : null);
        await SendAsync(message, cancellationToken);
    }

    /// <summary>
    /// Grant a client access to a private or broadcast channel. Caller must be the channel admin.
    /// Role <c>reader</c> may read a private channel but never publish.
    /// </summary>
    public async Task GrantAccessAsync(
        string channelId,
        string clientId,
        string role = "member",
        CancellationToken cancellationToken = default)
    {
        GrantAccessMessage message = new(channelId, clientId, role);
        await SendAsync(message, cancellationToken);
    }

    /// <summary>
    /// Remove a client's access to a private or broadcast channel. Caller must be the channel admin
    /// and cannot revoke itself. Idempotent. On an encrypted channel, rotate the channel key afterwards.
    /// Needs a relay that advertises <see cref="RelayFeatures.EncryptedChannels"/>.
    /// </summary>
    public async Task RevokeAccessAsync(
        string channelId,
        string clientId,
        CancellationToken cancellationToken = default)
    {
        RevokeAccessMessage message = new(channelId, clientId);
        await SendAsync(message, cancellationToken);
    }

    /// <summary>
    /// Create an end-to-end encrypted (private) channel with this identity as admin, wait for the relay to
    /// confirm it, generate the first epoch key and return the channel ready to publish. Add members with
    /// <see cref="GrantAccessAsync"/>; they receive keys when they open the channel. Requires an identity and a
    /// relay that advertises <see cref="RelayFeatures.EncryptedChannels"/>.
    /// </summary>
    public async Task<EncryptedChannel> CreateEncryptedChannelAsync(
        string channelId,
        IReadOnlyList<string>? initialMembers = null,
        EncryptedChannelOptions? options = null,
        CancellationToken cancellationToken = default)
    {
        VestaIdentity identity = RequireIdentity(nameof(CreateEncryptedChannelAsync));
        options ??= new EncryptedChannelOptions();
        EncryptedChannelOptions adminOptions = new()
        {
            KeyStore = options.KeyStore,
            AdminPublicKeys = options.AdminPublicKeys,
            IsAdmin = true,
            ApproveKeyRequest = options.ApproveKeyRequest,
            FromSequence = options.FromSequence,
            CreateTimeout = options.CreateTimeout,
        };

        await AwaitControlAckAsync(
            channelId,
            () => CreateChannelAsync(channelId, "private", initialMembers, encrypted: true, cancellationToken),
            adminOptions.CreateTimeout,
            cancellationToken).ConfigureAwait(false);

        EncryptedChannel channel = new(this, identity, channelId, adminOptions);
        try
        {
            await channel.CreateInitialKeyAsync(cancellationToken).ConfigureAwait(false);
            await channel.InitializeAsync(cancellationToken).ConfigureAwait(false);
        }
        catch
        {
            await channel.DisposeAsync().ConfigureAwait(false);
            throw;
        }
        return channel;
    }

    /// <summary>
    /// Open an existing encrypted channel. A member passes the admin public keys it trusts in
    /// <paramref name="options"/>; it subscribes, publishes a key request if it holds no key yet, and starts
    /// decrypting once an admin answers (<see cref="EncryptedChannel.WaitForKeyAsync"/>). An admin re-opening
    /// its channel sets <see cref="EncryptedChannelOptions.IsAdmin"/> and brings the same key store.
    /// </summary>
    public async Task<EncryptedChannel> OpenEncryptedChannelAsync(
        string channelId,
        EncryptedChannelOptions options,
        CancellationToken cancellationToken = default)
    {
        VestaIdentity identity = RequireIdentity(nameof(OpenEncryptedChannelAsync));
        ArgumentNullException.ThrowIfNull(options);
        EncryptedChannel channel = new(this, identity, channelId, options);
        try
        {
            await channel.InitializeAsync(cancellationToken).ConfigureAwait(false);
        }
        catch
        {
            await channel.DisposeAsync().ConfigureAwait(false);
            throw;
        }
        return channel;
    }

    /// <summary>
    /// Send a control request and wait for the relay's nil-event-id <see cref="AckMessage"/> for
    /// <paramref name="channelId"/>, or throw on an <see cref="ErrorMessage"/> that names the channel (or no channel).
    /// </summary>
    private async Task AwaitControlAckAsync(string channelId, Func<Task> send, TimeSpan timeout, CancellationToken cancellationToken)
    {
        TaskCompletionSource<AckMessage> completion = new(TaskCreationOptions.RunContinuationsAsynchronously);
        void OnAckHandler(AckMessage ack)
        {
            if (ack.EventId == Guid.Empty && ack.ChannelId == channelId)
                completion.TrySetResult(ack);
        }
        void OnErrorHandler(ErrorMessage error)
        {
            if (error.ChannelId is null || error.ChannelId == channelId)
                completion.TrySetException(new InvalidOperationException($"{error.Code}: {error.Message}"));
        }

        OnAck += OnAckHandler;
        OnError += OnErrorHandler;
        try
        {
            await send().ConfigureAwait(false);
            await completion.Task.WaitAsync(timeout, cancellationToken).ConfigureAwait(false);
        }
        finally
        {
            OnAck -= OnAckHandler;
            OnError -= OnErrorHandler;
        }
    }

    /// <summary>
    /// Register an app namespace. The first slug segment of every channel ID belongs to an app.
    /// When the server is configured with <c>Vesta:RequireAppRegistration=true</c>, the app must
    /// be registered before publishing or subscribing on any channel in its namespace.
    /// The connecting client becomes the owner.
    /// </summary>
    public async Task RegisterAppAsync(string appId, CancellationToken cancellationToken = default)
    {
        RegisterAppMessage message = new(appId, Fingerprint: appId == ActiveAppId ? _appConfig.Fingerprint : null);
        await SendAsync(message, cancellationToken);
    }

    /// <summary>
    /// Soft-delete a channel. Requires the connection to have been promoted to
    /// server admin during HELLO (its public key must be in the server's
    /// <c>Admin:BootstrapPublicKeys</c> allow-list). Subsequent operations on
    /// the channel are rejected with <c>CHANNEL_DELETED</c>. Existing events
    /// remain in storage until a future hard-delete sweep.
    /// </summary>
    public async Task DeleteChannelAsync(string channelId, CancellationToken cancellationToken = default)
    {
        DeleteChannelMessage message = new(channelId);
        await SendAsync(message, cancellationToken);
    }

    /// <summary>
    /// Create a new device group with this connection's identity as the founder, and
    /// publish a <c>vesta.identity.announce</c> event on the group's identity channel.
    /// Returns the freshly generated <c>groupId</c>.
    /// <para>
    /// Requires the connection to have been opened with a <see cref="VestaIdentity"/>.
    /// The founder is self-trusted; subsequent devices must be vouched for via
    /// <see cref="LinkDeviceAsync"/>.
    /// </para>
    /// </summary>
    public async Task<string> CreateDeviceGroupAsync(
        string? deviceName = null,
        CancellationToken cancellationToken = default)
    {
        VestaIdentity identity = RequireIdentity(nameof(CreateDeviceGroupAsync));
        string groupId = IdentityLinkBuilder.GenerateGroupId();
        VestaEvent announce = IdentityLinkBuilder.BuildAnnounce(identity, groupId, deviceName);
        await PublishAsync(announce, cancellationToken);
        return groupId;
    }

    /// <summary>
    /// Vouch for another device as a member of the given group. Publishes a
    /// <c>vesta.identity.link</c> event signed by this connection's identity.
    /// <para>
    /// For other clients to honor the link, this connection's identity must already
    /// be a trusted member of the group (typically because it created the group or
    /// was itself linked by an existing member).
    /// </para>
    /// </summary>
    /// <param name="groupId">The group ID returned by <see cref="CreateDeviceGroupAsync"/>.</param>
    /// <param name="targetPublicKey">The 32-byte Ed25519 public key of the device being linked.</param>
    /// <param name="reason">Optional human-readable hint (e.g. <c>"device-pairing"</c>).</param>
    public async Task LinkDeviceAsync(
        string groupId,
        byte[] targetPublicKey,
        string? reason = null,
        CancellationToken cancellationToken = default)
    {
        VestaIdentity identity = RequireIdentity(nameof(LinkDeviceAsync));
        VestaEvent link = IdentityLinkBuilder.BuildLink(identity, groupId, targetPublicKey, reason);
        await PublishAsync(link, cancellationToken);
    }

    /// <summary>
    /// Announce this connection's identity as joining an existing group. Publishes a
    /// <c>vesta.identity.announce</c> event signed by this connection's identity.
    /// <para>
    /// The announce alone is not enough to make this device a trusted member: an
    /// existing trusted member must also publish a <see cref="LinkDeviceAsync"/>
    /// event vouching for this device's public key.
    /// </para>
    /// </summary>
    public async Task JoinDeviceGroupAsync(
        string groupId,
        string? deviceName = null,
        CancellationToken cancellationToken = default)
    {
        VestaIdentity identity = RequireIdentity(nameof(JoinDeviceGroupAsync));
        VestaEvent announce = IdentityLinkBuilder.BuildAnnounce(identity, groupId, deviceName);
        await PublishAsync(announce, cancellationToken);
    }

    /// <summary>
    /// Fetch the full history of the given group's identity channel (every page, see <see cref="FetchAllAsync"/>),
    /// replay it into a <see cref="DeviceGroupProjection"/>, and return the materialized membership.
    /// <para>
    /// This is a one-shot convenience method intended for occasional inspection (e.g. "show
    /// me my linked devices"). It does not subscribe, so the result is a snapshot. For continuous tracking,
    /// subscribe to the channel directly and feed events into your own <see cref="DeviceGroupProjection"/>.
    /// </para>
    /// </summary>
    /// <param name="groupId">The group ID to query.</param>
    /// <param name="timeout">How long to wait for each page. Defaults to 10 seconds.</param>
    /// <exception cref="TimeoutException">The relay did not answer a page within <paramref name="timeout"/>.</exception>
    public async Task<DeviceGroup> GetDeviceGroupMembersAsync(
        string groupId,
        TimeSpan? timeout = null,
        CancellationToken cancellationToken = default)
    {
        DeviceGroupProjection projection = new(groupId);
        IReadOnlyList<SequencedEvent> events = await FetchAllAsync(
            DeviceGroupChannel.For(groupId), pageTimeout: timeout, cancellationToken: cancellationToken);
        projection.Apply(events);
        return projection.State;
    }
    private VestaIdentity RequireIdentity(string methodName)
    {
        if (_identity is null)
        {
            throw new InvalidOperationException(
                $"{methodName} requires the VestaConnection to be constructed with a VestaIdentity. " +
                "Device-group operations need to sign events with the connection's identity.");
        }
        return _identity;
    }

    /// <summary>
    /// Gracefully disconnect from the server.
    /// Sends a close frame and waits for the receive loop to finish naturally.
    /// </summary>
    public async Task DisconnectAsync(CancellationToken cancellationToken = default)
    {
        if (_socket?.State == WebSocketState.Open)
        {
            // Send close frame without waiting for the response here;
            // the receive loop will see the server's close response and exit.
            await _socket.CloseOutputAsync(WebSocketCloseStatus.NormalClosure, "Client disconnecting", cancellationToken);
        }

        // Wait for the receive loop to finish (it will exit when it sees the close frame)
        if (_receiveLoop is not null)
        {
            using CancellationTokenSource timeout = CancellationTokenSource.CreateLinkedTokenSource(cancellationToken);
            timeout.CancelAfter(TimeSpan.FromSeconds(5));
            try { await _receiveLoop.WaitAsync(timeout.Token); }
            catch (OperationCanceledException) { /* timed out waiting, force it */ }
        }

        _receiveCts?.Cancel();
    }

    public async ValueTask DisposeAsync()
    {
        WebRelayPicker? picker;
        lock (_pickerGate)
        {
            picker = _picker;
            _picker = null;
        }
        picker?.Dispose();

        await CleanupAsync();
        _sendLock.Dispose();
    }

    private async Task CleanupAsync()
    {
        if (_socket is not null)
        {
            if (_socket.State == WebSocketState.Open)
            {
                try
                {
                    await _socket.CloseOutputAsync(WebSocketCloseStatus.NormalClosure, "Disposing", CancellationToken.None);
                }
                catch { /* best effort */ }
            }

            // Give the receive loop a moment to exit cleanly
            if (_receiveLoop is not null)
            {
                try { await _receiveLoop.WaitAsync(TimeSpan.FromSeconds(2)); }
                catch { /* best effort */ }
            }

            _receiveCts?.Cancel();
            _receiveCts?.Dispose();
            _receiveCts = null;
            _receiveLoop = null;
            _socket.Dispose();
            _socket = null;
        }
    }

    private async Task SendAsync(ProtocolMessage message, CancellationToken cancellationToken)
    {
        if (_socket is null)
            throw new InvalidOperationException("Not connected");

        byte[] bytes = JsonSerializer.SerializeToUtf8Bytes(MapOutbound(ToRelaySequences(message)), _jsonOptions);

        await _sendLock.WaitAsync(cancellationToken);
        try
        {
            await _socket.SendAsync(
                new ArraySegment<byte>(bytes),
                WebSocketMessageType.Text,
                endOfMessage: true,
                cancellationToken);
        }
        finally
        {
            _sendLock.Release();
        }
    }

    private async Task<ProtocolMessage?> ReceiveOneAsync(CancellationToken cancellationToken)
    {
        if (_socket is null)
            return null;

        byte[] buffer = new byte[16384];
        using MemoryStream stream = new();

        WebSocketReceiveResult result;
        do
        {
            result = await _socket.ReceiveAsync(new ArraySegment<byte>(buffer), cancellationToken);

            if (result.MessageType == WebSocketMessageType.Close)
                return null;

            stream.Write(buffer, 0, result.Count);
        }
        while (!result.EndOfMessage);

        return ProtocolMessage.Parse(stream.GetBuffer().AsMemory(0, (int)stream.Length));
    }

    private async Task ReceiveLoopAsync(CancellationToken cancellationToken)
    {
        try
        {
            while (!cancellationToken.IsCancellationRequested && _socket?.State == WebSocketState.Open)
            {
                ProtocolMessage? message = await ReceiveOneAsync(cancellationToken);

                if (message is null)
                    break;

                ProtocolMessage local = ToLocalSequences(MapInbound(message));
                if (local is AckMessage ack) NoteVisibility(ack);
                await PersistTimelinesAsync(cancellationToken);
                DispatchMessage(local);
            }
        }
        catch (OperationCanceledException) { /* normal shutdown */ }
        catch (WebSocketException) { /* connection lost */ }
        finally
        {
            OnDisconnected?.Invoke("Connection closed");

            if (AutoReconnect && !cancellationToken.IsCancellationRequested)
            {
                _ = AutoReconnectLoopAsync();
            }
        }
    }

    private async Task AutoReconnectLoopAsync()
    {
        TimeSpan delay = InitialReconnectDelay;
        int failedPasses = 0;
        bool exhaustionRaised = false;

        while (AutoReconnect)
        {
            await Task.Delay(delay);

            bool success = await ReconnectAsync();
            if (success)
            {
                return;
            }

            failedPasses++;
            if (!exhaustionRaised && failedPasses >= RelayExhaustionPasses)
            {
                exhaustionRaised = true;
                RelaysExhaustedInfo info = new(_lastAttempts, failedPasses);
                OnRelaysExhausted?.Invoke(info);
                ShowRelayPicker(info);
            }

            delay = TimeSpan.FromTicks(Math.Min(delay.Ticks * 2, MaxReconnectDelay.Ticks));
        }
    }

    private void DispatchMessage(ProtocolMessage message)
    {
        if (HandleCopyReply(message)) return;

        switch (message)
        {
            case EventMessage evt:
                CacheEventLocally(evt);
                OnEvent?.Invoke(evt);
                break;
            case EventsBatchMessage batch:
                CacheBatchLocally(batch);
                OnEventsBatch?.Invoke(batch);
                break;
            case AckMessage ack:
                CacheEventOnAck(ack);
                OnAck?.Invoke(ack);
                break;
            case ErrorMessage error:
                HandleErrorMessage(error);
                break;
        }
    }

    private void HandleErrorMessage(ErrorMessage error)
    {
        // Always surface the raw error.
        OnError?.Invoke(error);

        if (_probationFailure is not null && NamespaceErrorCodes.Contains(error.Code))
        {
            _probationFailure.TrySetResult($"{error.Code}: {error.Message}");
        }

        VestaErrorCodes.Classification classification = VestaErrorCodes.Classify(error.Code);

        // Dead-letter a doomed publish so the offline outbox never re-sends it on reconnect.
        // Transient limits (e.g. RATE_LIMITED) are left in place to retry later.
        if (error.EventId is Guid eventId && classification.IsEventFatal)
        {
            _pendingPublishes.TryRemove(eventId, out _);
            if (_localStore is not null)
                _ = _localStore.MarkOutboxRejectedAsync(eventId, error.Code);
        }

        // Not lost: wait in the outbox until the channel is private here, or for a relay that hosts the app.
        if (classification.IsHeld && _localStore is not null)
        {
            foreach (VestaEvent held in TakeRefused(error))
            {
                if (held.Volatile is true) continue;
                _ = _localStore.EnqueueOutboxAsync(held);
                if (error.Code == VestaErrorCodes.ChannelNotPrivate)
                    _heldChannels[held.ChannelId] = true;
            }
        }

        // Surface a typed limit signal so apps can react without string-matching codes.
        if (classification.IsLimit)
        {
            OnLimited?.Invoke(new VestaLimitNotice(
                error.Code,
                error.Message,
                error.ChannelId,
                error.EventId,
                classification.IsTransient));
        }
    }

    /// <summary>
    /// The unconfirmed events an error is about. A relay that refuses the whole app names only the channel, or nothing.
    /// Taking one too many is harmless: relays ignore an event id they already have.
    /// </summary>
    private List<VestaEvent> TakeRefused(ErrorMessage error)
    {
        List<VestaEvent> refused = [];
        foreach (VestaEvent evt in _pendingPublishes.Values.OrderBy(e => e.Timestamp))
        {
            bool matches = error.EventId is Guid id ? evt.Id == id : error.ChannelId is null || evt.ChannelId == error.ChannelId;
            if (matches && _pendingPublishes.TryRemove(evt.Id, out _))
                refused.Add(evt);
        }
        return refused;
    }

    private void CacheEventLocally(EventMessage eventMessage)
    {
        if (_localStore is null) return;
        SequencedEvent sequenced = new(eventMessage.Event, eventMessage.Sequence, DateTimeOffset.UtcNow);
        _ = _localStore.StoreEventAsync(sequenced);
    }

    private void CacheBatchLocally(EventsBatchMessage batch)
    {
        if (_localStore is null) return;
        _ = _localStore.StoreEventsAsync(batch.Events);
    }

    private void CacheEventOnAck(AckMessage ack)
    {
        if (_localStore is null) return;

        // If we have the published event in flight, cache it locally with the server-assigned sequence
        if (_pendingPublishes.TryRemove(ack.EventId, out VestaEvent? publishedEvent))
        {
            SequencedEvent sequenced = new(publishedEvent, ack.Sequence, DateTimeOffset.UtcNow);
            _ = _localStore.StoreOwnEventAsync(sequenced);
        }

        // Also confirm outbox entry if it came from there
        _ = _localStore.MarkOutboxConfirmedAsync(ack.EventId);
    }

    private async Task FlushOutboxAsync(CancellationToken cancellationToken)
    {
        if (_localStore is null) return;

        IReadOnlyList<OutboxEntry> pending = await _localStore.GetPendingOutboxAsync(cancellationToken);
        foreach (OutboxEntry entry in pending)
        {
            if (_sequences.IsPrivate(entry.Event.ChannelId) && !_sequences.MayBePrivateHere(entry.Event.ChannelId))
            {
                // One notice per channel and connection, so the app learns that the channel must be re-created.
                string channelId = entry.Event.ChannelId;
                if (_heldChannels.TryAdd(channelId, true))
                    OnError?.Invoke(new ErrorMessage(VestaErrorCodes.ChannelNotPrivate, NotPrivateReason(channelId), null, channelId));
                continue;
            }

            _pendingPublishes[entry.Event.Id] = entry.Event;
            await SendAsync(ToPublish(entry.Event), cancellationToken);
            if (entry.Event.Volatile is true)
            {
                // Relayed, never stored, never ACKed: there is nothing to wait for.
                _pendingPublishes.TryRemove(entry.Event.Id, out _);
                await _localStore.MarkOutboxConfirmedAsync(entry.Event.Id, cancellationToken);
                continue;
            }
            await _localStore.MarkOutboxSentAsync(entry.Event.Id, cancellationToken);
        }
    }
}
