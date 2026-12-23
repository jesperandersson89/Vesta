namespace VestaServer.Data.Entities;

/// <summary>
/// EF Core entity mapping for the "relay_metadata" table: facts about this database as a whole
/// (currently only the relay epoch, see <see cref="VestaServer.Storage.RelayEpoch"/>).
/// </summary>
public sealed class RelayMetadataEntity
{
    public string Key { get; set; } = string.Empty;
    public string Value { get; set; } = string.Empty;
}
