// Not on iOS: the Keychain needs an app around the tests there.
#if os(macOS)
    import Foundation
    import Testing

    @testable import Vesta

    struct KeychainTests {
        @Test func identity_isMadeOnceAndReplacedOnlyWhenAsked() throws {
            let keychain = Keychain(service: "vesta-tests-\(UUID().uuidString)")
            defer { try? keychain.delete("identity") }
            #expect(try keychain.loadIdentity() == nil)
            let first = try keychain.identity()
            #expect(try keychain.identity() == first)
            let restored = VestaIdentity.generate()
            try keychain.save(restored)
            #expect(try keychain.identity() == restored)
            try keychain.delete("identity")
            #expect(try keychain.loadIdentity() == nil)
        }
    }
#endif
