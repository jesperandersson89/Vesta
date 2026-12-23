using System.Text.Json;
using System.Text.Json.Serialization;

namespace Vesta;

/// <summary>
/// Base type for all Vesta protocol messages sent over WebSocket.
/// Uses a discriminator property "type" for polymorphic JSON serialization.
/// </summary>
[JsonPolymorphic(TypeDiscriminatorPropertyName = "type")]
[JsonDerivedType(typeof(HelloMessage), "HELLO")]
[JsonDerivedType(typeof(PublishMessage), "PUBLISH")]
[JsonDerivedType(typeof(SubscribeMessage), "SUBSCRIBE")]
[JsonDerivedType(typeof(UnsubscribeMessage), "UNSUBSCRIBE")]
[JsonDerivedType(typeof(FetchMessage), "FETCH")]
[JsonDerivedType(typeof(CreateChannelMessage), "CREATE_CHANNEL")]
[JsonDerivedType(typeof(GrantAccessMessage), "GRANT_ACCESS")]
[JsonDerivedType(typeof(RevokeAccessMessage), "REVOKE_ACCESS")]
[JsonDerivedType(typeof(RegisterAppMessage), "REGISTER_APP")]
[JsonDerivedType(typeof(DeleteChannelMessage), "DELETE_CHANNEL")]
[JsonDerivedType(typeof(ProveMessage), "PROVE")]
[JsonDerivedType(typeof(ChallengeMessage), "CHALLENGE")]
[JsonDerivedType(typeof(WelcomeMessage), "WELCOME")]
[JsonDerivedType(typeof(EventMessage), "EVENT")]
[JsonDerivedType(typeof(EventsBatchMessage), "EVENTS_BATCH")]
[JsonDerivedType(typeof(AckMessage), "ACK")]
[JsonDerivedType(typeof(ErrorMessage), "ERROR")]
public abstract record ProtocolMessage
{
    private static readonly HashSet<string> KnownTypes = typeof(ProtocolMessage)
        .GetCustomAttributes(typeof(JsonDerivedTypeAttribute), inherit: false)
        .Cast<JsonDerivedTypeAttribute>()
        .Select(a => (string)a.TypeDiscriminator!)
        .ToHashSet(StringComparer.Ordinal);

    /// <summary>
    /// Reads one protocol message, returning an <see cref="UnknownMessage"/> for a type this version does not
    /// know. Throws <see cref="JsonException"/> for anything that is not a valid message.
    /// </summary>
    public static ProtocolMessage Parse(ReadOnlyMemory<byte> utf8Json)
    {
        try
        {
            return JsonSerializer.Deserialize<ProtocolMessage>(utf8Json.Span, VestaJsonOptions.Default)
                ?? throw new JsonException("A protocol message cannot be null.");
        }
        catch (Exception ex) when (ex is JsonException or NotSupportedException)
        {
            using JsonDocument document = JsonDocument.Parse(utf8Json);
            if (document.RootElement.ValueKind == JsonValueKind.Object &&
                document.RootElement.TryGetProperty("type", out JsonElement type) &&
                type.ValueKind == JsonValueKind.String &&
                !KnownTypes.Contains(type.GetString()!))
            {
                return new UnknownMessage(type.GetString()!);
            }

            // A missing "type" surfaces as NotSupportedException, because the base type is abstract.
            throw ex as JsonException ?? new JsonException("A protocol message needs a \"type\".", ex);
        }
    }
}
