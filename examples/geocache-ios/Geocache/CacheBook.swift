import Foundation
import Vesta

/// All caches and their finds, worked out from the channel's events.
///
/// The relay only stores events; the rules of the game are here, so every phone reaches the same result. Events can arrive in
/// any order, because phones publish what they did offline when they are back in range.
struct CacheBook: EventReducer {
    struct State: Equatable, Sendable {
        var caches: [String: Geocache] = [:]
        /// Finds with a valid proof by cache id, oldest first and one per person.
        var finds: [String: [Find]] = [:]
    }

    var lastSequence: Int64 = 0

    private var known: [String: Geocache] = [:]
    // By cache id, then by who archived it: only the owner's counts, and the cache itself may arrive later.
    private var archivedBy: [String: Set<String>] = [:]
    private var verified: [String: [Find]] = [:]
    private var waiting: [String: [Find]] = [:]

    var state: State {
        State(caches: known.filter { archivedBy[$0.key]?.contains($0.value.ownerId) != true }, finds: verified)
    }

    mutating func reduce(_ event: VestaEvent) {
        if let cache = Geocache(event) {
            guard known[cache.id] == nil else { return }
            known[cache.id] = cache
            for find in waiting.removeValue(forKey: cache.id) ?? [] { add(find, to: cache) }
        } else if let find = Find(event) {
            if let cache = known[find.cacheId] { add(find, to: cache) } else { waiting[find.cacheId, default: []].append(find) }
        } else if event.eventType == EventType.archive, let cacheId = event.payload["cacheId"]?.stringValue {
            archivedBy[cacheId, default: []].insert(event.clientId)
        }
    }

    private mutating func add(_ find: Find, to cache: Geocache) {
        var finds: [Find] = verified[cache.id] ?? []
        guard !finds.contains(where: { $0.id == find.id }), FindCode.isValid(find, for: cache) else { return }
        finds.append(find)
        finds.sort { ($0.foundAt, $0.id) < ($1.foundAt, $1.id) }
        var finders: Set<String> = []
        verified[cache.id] = finds.filter { finders.insert($0.finderId).inserted }
    }
}
