namespace VestaServer.Data.Entities;

/// <summary>
/// EF Core entity mapping for the "channel_sequences" table.
/// Provides atomic per-channel sequence generation (one row per channel, incremented in the same statement that reads it).
/// </summary>
public sealed class ChannelSequenceEntity
{
    public string ChannelId { get; set; } = string.Empty; // PK, references channels(id)
    public long NextSeq { get; set; } = 1;
}
