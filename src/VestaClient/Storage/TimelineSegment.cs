namespace Vesta;

/// <summary>
/// One stretch of a channel's local history that was read from a single relay numbering. Relay sequence
/// <c>RelayStart + n</c> is local sequence <c>LocalStart + n</c>, for n ≥ 1, up to where the next segment
/// begins. A channel that has only ever lived on one relay has a single segment starting at 0/0, so both
/// numbers are equal.
/// </summary>
/// <param name="Epoch">
/// The relay epoch (<see cref="WelcomeMessage.Epoch"/>), <c>url:&lt;relay&gt;</c> for a relay that does not
/// announce one, or empty for a numbering that no longer exists.
/// </param>
/// <param name="RelayStart">The relay sequence just before the first one in this segment.</param>
/// <param name="LocalStart">The local sequence just before the first one in this segment.</param>
public sealed record TimelineSegment(string Epoch, long RelayStart, long LocalStart);
