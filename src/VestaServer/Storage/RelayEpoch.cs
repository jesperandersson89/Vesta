using Npgsql;

namespace VestaServer.Storage;

/// <summary>
/// Identifies the sequence numbering this relay hands out. A channel position only means something
/// together with the epoch it was read under, so clients keep one position per epoch.
/// <para>
/// The value lives in the database, next to the sequences it describes: it survives restarts and is
/// shared by every instance on that database, while an empty database gets a new one. The in-memory
/// store keeps the random default, because its sequences die with the process too.
/// </para>
/// </summary>
public sealed class RelayEpoch
{
    private const string MetadataKey = "epoch";

    public string Value { get; private set; } = Guid.NewGuid().ToString("N");

    /// <summary>Adopt the epoch stored in the database, creating it on first start.</summary>
    public async Task LoadAsync(NpgsqlDataSource dataSource, CancellationToken cancellationToken = default)
    {
        await using NpgsqlCommand insert = dataSource.CreateCommand(
            "INSERT INTO relay_metadata (key, value) VALUES ($1, $2) ON CONFLICT (key) DO NOTHING");
        insert.Parameters.Add(new NpgsqlParameter<string> { TypedValue = MetadataKey });
        insert.Parameters.Add(new NpgsqlParameter<string> { TypedValue = Value });
        await insert.ExecuteNonQueryAsync(cancellationToken);

        await using NpgsqlCommand select = dataSource.CreateCommand("SELECT value FROM relay_metadata WHERE key = $1");
        select.Parameters.Add(new NpgsqlParameter<string> { TypedValue = MetadataKey });
        Value = (string)(await select.ExecuteScalarAsync(cancellationToken))!;
    }
}
