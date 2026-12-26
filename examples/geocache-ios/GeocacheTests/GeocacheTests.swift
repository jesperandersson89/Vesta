import Foundation
import Testing
import Vesta

@testable import Geocache

struct GeocacheTests {
    private let owner = VestaIdentity.generate()
    private let finder = VestaIdentity.generate()
    private let code = FindCode.random()
    private let salt = FindCode.newSalt()

    private func event(_ type: String, by author: VestaIdentity, _ payload: JSONValue) throws -> VestaEvent {
        try createEvent(channelId: "geocache/world", identity: author, eventType: type, payload: payload)
    }

    private func hide() throws -> VestaEvent {
        let cache = Geocache(
            id: "", ownerId: owner.clientId, name: "Old oak", hint: "Look up", latitude: 59.3, longitude: 18.1, salt: salt,
            findKey: try code.publicKey(salt: salt))
        return try event(EventType.hide, by: owner, cache.payload)
    }

    private func find(_ hidden: VestaEvent, by author: VestaIdentity, proofFor person: VestaIdentity? = nil, code: FindCode? = nil) throws -> VestaEvent {
        let cache = try #require(Geocache(hidden))
        let proof = try (code ?? self.code).proof(for: cache, finderId: (person ?? author).clientId)
        return try event(EventType.find, by: author, ["cacheId": .string(cache.id), "proof": .string(Base64Url.encode(proof))])
    }

    @Test func code_typedCarelessly_isTheSame() throws {
        let typed = " " + code.text.lowercased().replacingOccurrences(of: "-", with: " ")
        #expect(FindCode(typed) == code)
        #expect(try code.publicKey(salt: salt) != code.publicKey(salt: FindCode.newSalt()))
        #expect(FindCode("ABCD") == nil)
        #expect(FindCode("0000-0000-0000") == nil)
    }

    @Test func find_countsOncePerPersonAndAlsoBeforeItsCache() throws {
        let cache = try hide()
        var book = CacheBook()
        for event in [try find(cache, by: finder), cache, try find(cache, by: finder)] { book.applyLocal(event) }
        #expect(book.state.finds[cache.id]?.map(\.finderId) == [finder.clientId])
    }

    @Test func find_withoutTheCodeOrWithSomeoneElsesProof_isIgnored() throws {
        let cache = try hide()
        var book = CacheBook()
        book.applyLocal(cache)
        book.applyLocal(try find(cache, by: finder, code: .random()))
        book.applyLocal(try find(cache, by: finder, proofFor: owner))
        #expect(book.state.finds[cache.id] == nil)
    }

    @Test func archive_worksOnlyForTheOwner() throws {
        let cache = try hide()
        var book = CacheBook()
        book.applyLocal(try event(EventType.archive, by: finder, ["cacheId": .string(cache.id)]))
        book.applyLocal(cache)
        #expect(book.state.caches[cache.id]?.name == "Old oak")
        book.applyLocal(try event(EventType.archive, by: owner, ["cacheId": .string(cache.id)]))
        #expect(book.state.caches.isEmpty)
    }
}
