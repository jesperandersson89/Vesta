
namespace Vesta;

/// <summary>
/// Client to server: Publish a new event to a channel.
/// </summary>
/// <param name="Private">
/// True when the client knows the channel as private: the relay must then refuse the event with
/// <c>CHANNEL_NOT_PRIVATE</c> unless the channel is private here, instead of creating it as public.
/// Only relays that advertise <see cref="RelayFeatures.PrivatePublish"/> honour it.
/// </param>
public sealed record PublishMessage(
    string ChannelId,
    VestaEvent Event,
    bool? Private = null
) : ProtocolMessage;

/// <summary>
/// Client to server: Subscribe to a channel, optionally resuming from a sequence.
/// </summary>
public sealed record SubscribeMessage(
    string ChannelId,
    long? FromSequence = null
) : ProtocolMessage;

/// <summary>
/// Client to server: Stop receiving real-time events for a channel.
/// </summary>
public sealed record UnsubscribeMessage(
    string ChannelId
) : ProtocolMessage;

/// <summary>
/// Client to server: Request a batch of historical events from a channel.
/// </summary>
public sealed record FetchMessage(
    string ChannelId,
    long FromSequence,
    long? ToSequence = null,
    int? Limit = null
) : ProtocolMessage;
