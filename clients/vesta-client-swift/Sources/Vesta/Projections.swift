import Crypto
import Foundation

/// Folds a channel's events into state.
///
/// Reducers are values: keep one in a `@State` or `@Published` property and SwiftUI follows its changes.
public protocol EventReducer: Sendable {
    associatedtype State

    var state: State { get }
    /// The highest sequence applied so far.
    var lastSequence: Int64 { get set }

    mutating func reduce(_ event: VestaEvent)

    /// The state as JSON. Only needed for ``snapshot()`` and ``restore(_:)``, which throw without it.
    func encodeState() throws -> JSONValue
    mutating func decodeState(_ json: JSONValue) throws
}

extension EventReducer {
    public func encodeState() throws -> JSONValue { throw VestaError.unsupported("\(Self.self) has no snapshots.") }

    public mutating func decodeState(_ json: JSONValue) throws { throw VestaError.unsupported("\(Self.self) has no snapshots.") }

    public mutating func apply(_ item: SequencedEvent) {
        reduce(item.event)
        lastSequence = max(lastSequence, item.sequence)
    }

    public mutating func apply(_ items: [SequencedEvent]) {
        for item in items { apply(item) }
    }

    public mutating func apply(_ message: EventMessage) {
        apply(SequencedEvent(event: message.event, sequence: message.sequence, receivedAt: message.receivedAt))
    }

    /// Applies an event this device just published, before the relay has given it a sequence.
    public mutating func applyLocal(_ event: VestaEvent) { reduce(event) }

    public func snapshot() throws -> ProjectionSnapshot {
        ProjectionSnapshot(lastSequence: lastSequence, stateJSON: try JCS.canonicalize(encodeState()))
    }

    /// Replaces the state with a snapshot's.
    public mutating func restore(_ snapshot: ProjectionSnapshot) throws {
        var restored: Self = self
        try restored.decodeState(JSONValue.parse(snapshot.stateJSON))
        restored.lastSequence = snapshot.lastSequence
        self = restored
    }
}

/// A reducer's state at one sequence, so a restart only needs the events after it.
public struct ProjectionSnapshot: Sendable, Equatable {
    public var lastSequence: Int64
    public var stateJSON: String

    public init(lastSequence: Int64, stateJSON: String) {
        self.lastSequence = lastSequence
        self.stateJSON = stateJSON
    }
}

public struct SnapshotError: Error, Equatable {
    static let malformed = SnapshotError()
}

private func encodeJSON(_ value: some Encodable) throws -> JSONValue {
    try JSONValue.parse(try JSONEncoder().encode(value))
}

private func decodeJSON<Value: Decodable>(_ json: JSONValue?) throws -> Value {
    guard let json else { throw SnapshotError.malformed }
    return try JSONDecoder().decode(Value.self, from: Data(try JCS.canonicalize(json).utf8))
}

/// Every event that `project` gives a value for, in order, each event once.
///
/// Snapshots of this and the other reducers are JSON, so integers beyond 2^53 in your values lose precision. Keep those as text.
public struct AppendOnlyLog<Item: Codable & Sendable>: EventReducer {
    public private(set) var state: [Item] = []
    public var lastSequence: Int64 = 0
    private var seenIds: [String] = []
    private var seen: Set<String> = []
    private let project: @Sendable (VestaEvent) -> Item?

    public init(project: @escaping @Sendable (VestaEvent) -> Item?) { self.project = project }

    public mutating func reduce(_ event: VestaEvent) {
        guard !seen.contains(event.id), let item = project(event) else { return }
        seen.insert(event.id)
        seenIds.append(event.id)
        state.append(item)
    }

    public func encodeState() throws -> JSONValue {
        ["items": .array(try state.map { try encodeJSON($0) }), "seenIds": .strings(seenIds)]
    }

    public mutating func decodeState(_ json: JSONValue) throws {
        guard let items = json["items"]?.arrayValue, let ids = json["seenIds"]?.stringArray else { throw SnapshotError.malformed }
        state = try items.map { try decodeJSON($0) }
        seenIds = ids
        seen = Set(ids)
    }
}

/// The value with the newest timestamp. A tie keeps the one that was there.
public struct LWWRegister<Value: Codable & Sendable>: EventReducer {
    public private(set) var state: Value?
    public var lastSequence: Int64 = 0
    /// The timestamp of the current value, or empty.
    public private(set) var lastModified: String = ""
    private let project: @Sendable (VestaEvent) -> Value?

    public init(project: @escaping @Sendable (VestaEvent) -> Value?) { self.project = project }

    public mutating func reduce(_ event: VestaEvent) {
        guard let value = project(event), event.timestamp > lastModified else { return }
        state = value
        lastModified = event.timestamp
    }

    public func encodeState() throws -> JSONValue {
        ["value": try state.map { try encodeJSON($0) } ?? .null, "valueTimestamp": .string(lastModified)]
    }

    public mutating func decodeState(_ json: JSONValue) throws {
        guard let timestamp = json["valueTimestamp"]?.stringValue else { throw SnapshotError.malformed }
        let value: JSONValue = json["value"] ?? .null
        state = value == .null ? nil : try decodeJSON(value)
        lastModified = timestamp
    }
}

public enum LWWMapUpdate<Key: Sendable, Value: Sendable>: Sendable {
    case set(Key, Value)
    case remove(Key)
}

/// A dictionary where each key keeps its newest value. A removed key stays removed when an older value arrives late.
public struct LWWMap<Key: Codable & Hashable & Sendable, Value: Codable & Sendable>: EventReducer {
    private struct Entry: Sendable {
        var value: Value?
        var timestamp: String
    }

    public var lastSequence: Int64 = 0
    private var entries: [Key: Entry] = [:]
    private let project: @Sendable (VestaEvent) -> LWWMapUpdate<Key, Value>?

    public init(project: @escaping @Sendable (VestaEvent) -> LWWMapUpdate<Key, Value>?) { self.project = project }

    public var state: [Key: Value] { entries.compactMapValues(\.value) }

    public subscript(key: Key) -> Value? { entries[key]?.value }

    public mutating func reduce(_ event: VestaEvent) {
        let key: Key
        let value: Value?
        switch project(event) {
        case .set(let changed, let newValue): (key, value) = (changed, newValue)
        case .remove(let removed): (key, value) = (removed, nil)
        case nil: return
        }
        if let existing = entries[key], event.timestamp <= existing.timestamp { return }
        entries[key] = Entry(value: value, timestamp: event.timestamp)
    }

    public func encodeState() throws -> JSONValue {
        .array(
            try entries.map { key, entry in
                var fields: [String: JSONValue] = [
                    "key": try encodeJSON(key), "timestamp": .string(entry.timestamp), "tombstoned": .bool(entry.value == nil),
                ]
                if let value = entry.value { fields["value"] = try encodeJSON(value) }
                return .object(fields)
            })
    }

    public mutating func decodeState(_ json: JSONValue) throws {
        guard let items = json.arrayValue else { throw SnapshotError.malformed }
        entries = [:]
        for item in items {
            guard let timestamp = item["timestamp"]?.stringValue, let isRemoved = item["tombstoned"]?.boolValue else {
                throw SnapshotError.malformed
            }
            entries[try decodeJSON(item["key"])] = Entry(value: isRemoved ? nil : try decodeJSON(item["value"]), timestamp: timestamp)
        }
    }
}

/// Keeps snapshots between launches, one per channel and projection.
public protocol ProjectionStore: Sendable {
    func save(_ snapshot: ProjectionSnapshot, channelId: String, projectionId: String) async throws
    func load(channelId: String, projectionId: String) async throws -> ProjectionSnapshot?
    func delete(channelId: String, projectionId: String) async throws
}

/// Keeps each snapshot in its own JSON file. A missing or corrupt file loads as no snapshot.
public struct FileProjectionStore: ProjectionStore {
    private let directory: URL

    public init(directory: URL) { self.directory = directory }

    public func save(_ snapshot: ProjectionSnapshot, channelId: String, projectionId: String) async throws {
        let json: JSONValue = [
            "channelId": .string(channelId), "projectionId": .string(projectionId), "lastSequence": .int(snapshot.lastSequence),
            "stateJson": .string(snapshot.stateJSON),
        ]
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        try Data(try JCS.canonicalize(json).utf8).write(to: file(channelId, projectionId), options: .atomic)
    }

    public func load(channelId: String, projectionId: String) async throws -> ProjectionSnapshot? {
        guard let data = try? Data(contentsOf: file(channelId, projectionId)), let json = try? JSONValue.parse(data),
            let lastSequence = json["lastSequence"]?.int64Value, let state = json["stateJson"]?.stringValue
        else { return nil }
        return ProjectionSnapshot(lastSequence: lastSequence, stateJSON: state)
    }

    public func delete(channelId: String, projectionId: String) async throws {
        let target: URL = file(channelId, projectionId)
        if FileManager.default.fileExists(atPath: target.path) { try FileManager.default.removeItem(at: target) }
    }

    // Channel ids contain slashes, so files are named after a hash.
    private func file(_ channelId: String, _ projectionId: String) -> URL {
        let digest = SHA256.hash(data: Data("\(channelId)\u{0}\(projectionId)".utf8))
        return directory.appendingPathComponent(hex(digest) + ".json")
    }
}

func hex(_ bytes: some Sequence<UInt8>) -> String {
    bytes.map { ($0 < 16 ? "0" : "") + String($0, radix: 16) }.joined()
}
