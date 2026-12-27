import Foundation

#if canImport(SQLite3)
    import SQLite3
#else
    import CSQLite
#endif

/// A ``ClientEventStore`` in a SQLite file, so the event cache and the outbox survive the app being closed.
public actor SQLiteClientEventStore: ClientEventStore {
    private static let schemaVersion: Int64 = 1

    private let database: Database

    /// Opens or creates the database, including its folder.
    public init(url: URL) throws {
        try FileManager.default.createDirectory(at: url.deletingLastPathComponent(), withIntermediateDirectories: true)
        try self.init(path: url.path)
    }

    /// `:memory:` keeps the database in memory.
    init(path: String) throws {
        database = try Database(path: path)
        let version: Int64 = try database.query("PRAGMA user_version") { $0.int64(0) }.first ?? 0
        if version == Self.schemaVersion { return }
        guard version == 0 else {
            throw VestaError.storage("The local Vesta database was made by another SDK version and is not upgraded. Delete it to start over.")
        }
        try database.transaction {
            // own: "<client> <type>" for own events a relay would still hold.
            try database.run(
                """
                CREATE TABLE events (channel_id TEXT NOT NULL, sequence INTEGER NOT NULL, event_id TEXT NOT NULL UNIQUE,
                    received_at TEXT NOT NULL, event_json TEXT NOT NULL, own TEXT, PRIMARY KEY (channel_id, sequence))
                """)
            try database.run("CREATE INDEX idx_events_own ON events (channel_id, sequence) WHERE own IS NOT NULL")
            try database.run("CREATE TABLE positions (channel_id TEXT NOT NULL PRIMARY KEY, sequence INTEGER NOT NULL)")
            try database.run("CREATE TABLE timelines (channel_id TEXT NOT NULL PRIMARY KEY, segments TEXT NOT NULL)")
            try database.run(
                """
                CREATE TABLE outbox (seq INTEGER PRIMARY KEY AUTOINCREMENT, event_id TEXT NOT NULL UNIQUE,
                    event_json TEXT NOT NULL, created_at TEXT NOT NULL, status TEXT NOT NULL, rejection_code TEXT)
                """)
            try database.run("PRAGMA user_version = \(Self.schemaVersion)")
        }
    }

    public func storeEvents(_ events: [SequencedEvent]) throws {
        try database.transaction { for event in events { try insert(event) } }
    }

    public func storeOwnEvent(_ item: SequencedEvent) throws {
        let event: VestaEvent = item.event
        let own = "\(event.clientId) \(event.eventType)"
        try database.transaction {
            try insert(item)
            if event.replace {
                try database.run("UPDATE events SET own = NULL WHERE channel_id = ? AND own = ?", .text(event.channelId), .text(own))
            }
            if !event.expires { try database.run("UPDATE events SET own = ? WHERE event_id = ?", .text(own), .text(event.id)) }
        }
    }

    private func insert(_ item: SequencedEvent) throws {
        try database.run(
            "INSERT OR IGNORE INTO events (channel_id, sequence, event_id, received_at, event_json) VALUES (?, ?, ?, ?, ?)",
            .text(item.event.channelId), .int(item.sequence), .text(item.event.id), .text(item.receivedAt),
            .text(try JCS.canonicalize(item.event.json)))
        try database.run(
            """
            INSERT INTO positions (channel_id, sequence) VALUES (?, ?)
            ON CONFLICT (channel_id) DO UPDATE SET sequence = max(sequence, excluded.sequence)
            """, .text(item.event.channelId), .int(item.sequence))
    }

    public func events(in channelId: String, from fromSequence: Int64, limit: Int) throws -> [SequencedEvent] {
        try database.query(
            "SELECT sequence, received_at, event_json FROM events WHERE channel_id = ? AND sequence >= ? ORDER BY sequence LIMIT ?",
            .text(channelId), .int(fromSequence), .int(Int64(limit)), row: Self.sequencedEvent)
    }

    public func ownEvents(in channelId: String, after: Int64, through: Int64, limit: Int) throws -> [SequencedEvent] {
        try database.query(
            """
            SELECT sequence, received_at, event_json FROM events
            WHERE channel_id = ? AND own IS NOT NULL AND sequence > ? AND sequence <= ? ORDER BY sequence LIMIT ?
            """, .text(channelId), .int(after), .int(through), .int(Int64(limit)), row: Self.sequencedEvent)
    }

    private static func sequencedEvent(_ row: Database.Row) throws -> SequencedEvent {
        SequencedEvent(event: try event(row.text(2)), sequence: row.int64(0), receivedAt: row.text(1))
    }

    private static func event(_ json: String) throws -> VestaEvent {
        guard let event = VestaEvent(json: try JSONValue.parse(json)) else {
            throw VestaError.storage("The local Vesta database holds a malformed event.")
        }
        return event
    }

    public func channelPositions() throws -> [String: Int64] {
        let rows = try database.query("SELECT channel_id, sequence FROM positions") { ($0.text(0), $0.int64(1)) }
        return Dictionary(uniqueKeysWithValues: rows)
    }

    public func timelines() throws -> [String: [TimelineSegment]] {
        let rows = try database.query("SELECT channel_id, segments FROM timelines") { row in
            let segments: [TimelineSegment] = (try JSONValue.parse(row.text(1)).arrayValue ?? []).compactMap { item in
                guard let fields = item.arrayValue, fields.count == 5, let epoch = fields[0].stringValue,
                    let relayStart = fields[1].int64Value, let localStart = fields[2].int64Value, let copied = fields[4].int64Value
                else { return nil }
                return TimelineSegment(
                    epoch: epoch, relayStart: relayStart, localStart: localStart, isPrivate: fields[3].boolValue, copiedThrough: copied)
            }
            return (row.text(0), segments)
        }
        return Dictionary(uniqueKeysWithValues: rows)
    }

    public func saveTimeline(_ segments: [TimelineSegment], for channelId: String) throws {
        let encoded: JSONValue = .array(
            segments.map {
                [.string($0.epoch), .int($0.relayStart), .int($0.localStart), $0.isPrivate.map(JSONValue.bool) ?? .null, .int($0.copiedThrough)]
            })
        try database.run(
            "INSERT OR REPLACE INTO timelines (channel_id, segments) VALUES (?, ?)", .text(channelId), .text(try JCS.canonicalize(encoded)))
    }

    public func enqueue(_ event: VestaEvent) throws {
        try database.run(
            "INSERT OR IGNORE INTO outbox (event_id, event_json, created_at, status) VALUES (?, ?, ?, ?)",
            .text(event.id), .text(try JCS.canonicalize(event.json)), .text(Timestamps.now()), .text(OutboxStatus.pending.rawValue))
    }

    public func pendingOutbox() throws -> [OutboxEntry] { try outbox("status <> ?") }

    public func rejectedOutbox() throws -> [OutboxEntry] { try outbox("status = ?") }

    private func outbox(_ condition: String) throws -> [OutboxEntry] {
        // An event that cannot be read is left out, or it would keep all the others from being sent.
        let rows: [OutboxEntry?] = try database.query(
            "SELECT event_json, created_at, status, rejection_code FROM outbox WHERE \(condition) ORDER BY seq",
            .text(OutboxStatus.rejected.rawValue)
        ) { row in
            guard let event = try? Self.event(row.text(0)) else { return nil }
            return OutboxEntry(
                event: event, createdAt: row.text(1), status: OutboxStatus(rawValue: row.text(2)) ?? .pending, rejectionCode: row.optionalText(3))
        }
        return rows.compactMap { $0 }
    }

    public func markSent(_ eventId: String) throws {
        try database.run(
            "UPDATE outbox SET status = ? WHERE event_id = ? AND status = ?",
            .text(OutboxStatus.sent.rawValue), .text(eventId), .text(OutboxStatus.pending.rawValue))
    }

    public func markConfirmed(_ eventId: String) throws {
        try database.run("DELETE FROM outbox WHERE event_id = ?", .text(eventId))
    }

    public func markRejected(_ eventId: String, code: String) throws {
        try database.run(
            "UPDATE outbox SET status = ?, rejection_code = ? WHERE event_id = ?",
            .text(OutboxStatus.rejected.rawValue), .text(code), .text(eventId))
    }
}

/// A minimal SQLite wrapper. Only ever used by the actor that owns it.
private final class Database: @unchecked Sendable {
    enum Value {
        case text(String)
        case int(Int64)
    }

    struct Row {
        let statement: OpaquePointer

        func int64(_ column: Int32) -> Int64 { sqlite3_column_int64(statement, column) }
        func text(_ column: Int32) -> String { optionalText(column) ?? "" }
        func optionalText(_ column: Int32) -> String? { sqlite3_column_text(statement, column).map { String(cString: $0) } }
    }

    // SQLITE_TRANSIENT, a macro Swift cannot import: SQLite copies the string.
    private static let transient = unsafeBitCast(-1, to: sqlite3_destructor_type.self)

    private let handle: OpaquePointer

    init(path: String) throws {
        var opened: OpaquePointer?
        let result: Int32 = sqlite3_open_v2(path, &opened, SQLITE_OPEN_READWRITE | SQLITE_OPEN_CREATE | SQLITE_OPEN_FULLMUTEX, nil)
        guard result == SQLITE_OK, let opened else {
            let reason: String = opened.map { String(cString: sqlite3_errmsg($0)) } ?? "code \(result)"
            sqlite3_close_v2(opened)
            throw VestaError.storage("Could not open the local database: \(reason)")
        }
        handle = opened
        sqlite3_busy_timeout(handle, 5000)
    }

    deinit { sqlite3_close_v2(handle) }

    func run(_ sql: String, _ values: Value...) throws {
        try execute(sql, values) { _ in }
    }

    func query<Result>(_ sql: String, _ values: Value..., row: (Row) throws -> Result) throws -> [Result] {
        var results: [Result] = []
        try execute(sql, values) { results.append(try row($0)) }
        return results
    }

    func transaction(_ body: () throws -> Void) throws {
        try run("BEGIN IMMEDIATE")
        do {
            try body()
            try run("COMMIT")
        } catch {
            try? run("ROLLBACK")
            throw error
        }
    }

    private func execute(_ sql: String, _ values: [Value], _ onRow: (Row) throws -> Void) throws {
        var prepared: OpaquePointer?
        guard sqlite3_prepare_v2(handle, sql, -1, &prepared, nil) == SQLITE_OK, let statement = prepared else { throw failure() }
        defer { sqlite3_finalize(statement) }
        for (index, value) in values.enumerated() {
            let position = Int32(index + 1)
            let result: Int32 =
                switch value {
                case .text(let text): sqlite3_bind_text(statement, position, text, -1, Self.transient)
                case .int(let number): sqlite3_bind_int64(statement, position, number)
                }
            guard result == SQLITE_OK else { throw failure() }
        }
        while true {
            switch sqlite3_step(statement) {
            case SQLITE_ROW: try onRow(Row(statement: statement))
            case SQLITE_DONE: return
            default: throw failure()
            }
        }
    }

    private func failure() -> VestaError { .storage("Local database: \(String(cString: sqlite3_errmsg(handle)))") }
}
