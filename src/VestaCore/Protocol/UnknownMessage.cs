namespace Vesta;

/// <summary>
/// A well-formed message whose <c>type</c> this version does not know. It only exists in memory, so that a
/// receiver can skip or answer it instead of dropping the connection. See <see cref="ProtocolMessage.Parse"/>.
/// </summary>
public sealed record UnknownMessage(string Type) : ProtocolMessage;
