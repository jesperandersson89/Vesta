import Crypto
import Foundation
import Testing

@testable import Vesta

/// The expected values are shared with the C#, TypeScript, Python and Kotlin SDKs.
struct CryptoVectorTests {
    private let channelId = "notes/secret"
    private let eventId = "0190f7e2-0000-7000-8000-000000000001"
    private let clientB = "JPbtasv-EAnAMNfKVnwzyk"
    private let publicB = "N1z9KAjpCNOuEulV1jAnYyChQxyuXMaA5ILsIluV7ms"
    private let ephemeralPublic = "E75P6uryBMf9M1j8nAByGIHRdCeBKCJ-xnTzf3_pe20"

    private func pair(startingAt first: UInt8) throws -> ChannelKeyPair {
        try ChannelKeyPair(identity: VestaIdentity(privateKey: Data(first..<first + 32)))
    }

    @Test func keyPair_derivedFromIdentity_matches() throws {
        #expect(Base64Url.encode(try pair(startingAt: 0).publicKey) == "FOghQ_QoWARIegjdmUQMvxDlo52xNSuxywtywgqy-BU")
        #expect(Base64Url.encode(try pair(startingAt: 32).publicKey) == publicB)
    }

    @Test func payloadEncryption_matchesAndDetectsChanges() throws {
        let key = try ChannelKey(epoch: 1, key: Data(repeating: 0x42, count: 32))
        let envelope = try ChannelCrypto.encrypt(
            ["text": "hello", "n": 1], key: key, channelId: channelId, eventId: eventId.uppercased(), eventType: "app.note", nonce: Data(0..<12))
        #expect(envelope == ["enc": 1, "kid": 1, "n": "AAECAwQFBgcICQoL", "ct": "fvz__4sd3inpYzxn8-d5U1fxogWCNBPNbm8s9i1AGezwveYgVlM"])
        let opened = try ChannelCrypto.decrypt(envelope, key: key, channelId: channelId, eventId: eventId, eventType: "app.note")
        #expect(opened == ["text": "hello", "n": 1])
        #expect(throws: ChannelCryptoError.self) {
            try ChannelCrypto.decrypt(envelope, key: key, channelId: channelId, eventId: eventId, eventType: "app.other")
        }
    }

    @Test(arguments: [
        ["text": "hi"], ["enc": "1", "kid": 1, "n": "AAECAwQFBgcICQoL", "ct": "AA"], ["enc": 1, "kid": -1, "n": "AAECAwQFBgcICQoL", "ct": "AA"],
        ["enc": 1, "kid": 1.5, "n": "AAECAwQFBgcICQoL", "ct": "AA"], ["enc": 1, "kid": true, "n": "AAECAwQFBgcICQoL", "ct": "AA"],
        ["enc": 1, "kid": 1, "n": "AAEC", "ct": "AA"], ["enc": 1, "kid": 1, "n": "AAECAwQFBgcICQoL", "ct": ""],
        ["enc": 1, "kid": 1, "n": "AAECAwQFBgcICQoL", "ct": "AA", "extra": 1],
    ] as [JSONValue])
    func envelope_malformed_isRejected(payload: JSONValue) { #expect(ChannelCrypto.epoch(of: payload) == nil) }

    @Test func keySealing_matchesAndOpensOnlyForTheRecipient() throws {
        let key = try ChannelKey(epoch: 1, key: Data(repeating: 0x42, count: 32))
        let sealed = try ChannelCrypto.seal(
            key, channelId: channelId, recipientClientId: clientB, recipientPublicKey: #require(Base64Url.decode(publicB)),
            ephemeral: ChannelKeyPair(rawPrivateKey: Data(repeating: 7, count: 32)), nonce: Data(16..<28))
        #expect(
            sealed.box
                == SealedBox(
                    epk: ephemeralPublic, n: "EBESExQVFhcYGRob", ct: "9unGHrePRVJRMfa0kInth8NBHJHdikR2Bs9so3BpuVmbUrQja7pEObBBpmmLyB96"))
        #expect(try ChannelCrypto.open(sealed, channelId: channelId, recipientClientId: clientB, recipient: pair(startingAt: 32)) == key)
        #expect(throws: ChannelCryptoError.self) {
            try ChannelCrypto.open(sealed, channelId: channelId, recipientClientId: clientB, recipient: pair(startingAt: 0))
        }
        var lowOrder = sealed
        lowOrder.box.epk = Base64Url.encode(Data(count: 32))
        #expect(throws: ChannelCryptoError.self) {
            try ChannelCrypto.open(lowOrder, channelId: channelId, recipientClientId: clientB, recipient: pair(startingAt: 32))
        }
    }

    @Test func sealedBox_matches() throws {
        let aad = Data("vesta-test-aad".utf8)
        let box = try Sealing.seal(
            Data("hello sealed box".utf8), to: #require(Base64Url.decode(publicB)), authenticating: aad, info: Sealing.boxInfo,
            ephemeral: ChannelKeyPair(rawPrivateKey: Data(repeating: 7, count: 32)), nonce: Data(16..<28))
        #expect(box == SealedBox(epk: ephemeralPublic, n: "EBESExQVFhcYGRob", ct: "13B0KwaQSZ5UepiXNTWyWQkBk2llnhNFcvfmehOtOcQ"))
        #expect(try Sealing.open(box, with: pair(startingAt: 32), authenticating: aad) == Data("hello sealed box".utf8))
        #expect(throws: ChannelCryptoError.self) { try Sealing.open(box, with: pair(startingAt: 32), authenticating: Data()) }
    }

    @Test func shamir_matchesAndRebuildsFromAnyThreeShares() throws {
        let secret = Data("vesta-shamir-v1!".utf8)
        let shares = try Shamir.split(secret, shares: 5, threshold: 3, coefficients: Data(0x80..<0xA0))
        #expect(
            shares.map { hex($0.encoded) } == [
                "0177647275602c7269606c68732c773020", "025f404249783872652828382f5403504c", "035e414348793973642929392e5502514d",
                "0488b3ddf23f5b7d4ec4e09caf285b645c", "0589b2dcf33e5a7c4fc5e19dae295a655d",
            ])
        for skipped in 0..<3 { #expect(try Shamir.combine(Array(shares[skipped..<skipped + 3])) == secret) }
        #expect(try Shamir.combine(Array(shares.prefix(2))) != secret)
        #expect(throws: VestaError.self) { try Shamir.combine([shares[0], shares[0]]) }
    }

    @Test func recoveryPhrase_matchesBIP39() throws {
        let list = bip39English.joined(separator: "\n") + "\n"
        #expect(hex(SHA256.hash(data: Data(list.utf8))) == "2f5eed53a4727b4bf8880d8f3f199efc90e58503646d9ff8eff3a2ed3b24dbda")
        let zeros = String(repeating: "abandon ", count: 23)
        #expect(try VestaIdentity(privateKey: Data(count: 32)).recoveryPhrase == zeros + "art")
        #expect(try VestaIdentity(privateKey: Data(repeating: 0xFF, count: 32)).recoveryPhrase == String(repeating: "zoo ", count: 23) + "vote")
        #expect(try VestaIdentity(recoveryPhrase: "  " + zeros.uppercased() + "\n art").privateKey == Data(count: 32))
        for _ in 0..<20 {
            let identity = VestaIdentity.generate()
            #expect(try VestaIdentity(recoveryPhrase: identity.recoveryPhrase) == identity)
        }
        for bad in [zeros + "abandon", zeros + "notaword", "abandon art"] {
            #expect(throws: IdentityBackupError.self) { try VestaIdentity(recoveryPhrase: bad) }
        }
    }
}

struct IdentityBackupTests {
    private let fast = IdentityBackupOptions(memoryKiB: 256, iterations: 1)

    @Test func import_backupFromPythonSDK_opens() async throws {
        let blob = #"{"format":"vesta-identity-backup","version":1,"clientId":"E545QOZLVJFyIIjZoNdBYo","kdf":{"name":"argon2id","memoryKiB":256,"iterations":1,"parallelism":1,"salt":"fLzab7CqHEJ0INUixMow7Q"},"cipher":{"name":"aes-256-gcm","nonce":"wy1fc8r883p6G1jK"},"ciphertext":"ZodfWVd8VFyzpk827tteUJIGiultKBZBoPzSYyD0un4MRmLQSiWSxHQBfrIGtaIa"}"#
        #expect(try await VestaIdentity.importEncrypted(blob, password: "correct horse battery staple").privateKey == Data(count: 32))
        await #expect(throws: IdentityBackupError.wrongPassword) { try await VestaIdentity.importEncrypted(blob, password: "wrong") }
        for (field, abusive) in [("\"memoryKiB\":256", "\"memoryKiB\":4000000"), ("\"iterations\":1", "\"iterations\":11"), ("\"version\":1", "\"version\":2")] {
            await #expect(throws: IdentityBackupError.self) {
                try await VestaIdentity.importEncrypted(blob.replacingOccurrences(of: field, with: abusive), password: "x")
            }
        }
    }

    @Test func export_unicodePasswordForms_agree() async throws {
        let identity = VestaIdentity.generate()
        let blob = try await identity.exportEncrypted(password: "caf\u{e9}", options: fast)
        #expect(try await VestaIdentity.importEncrypted(blob, password: "cafe\u{301}") == identity)
    }

    @Test func relayBackup_matchesPythonAndSkipsJunk() async throws {
        let backup = try await RelayBackup(appId: "game", username: "  Alice ", password: "pw", options: fast)
        #expect(backup.channelId == "vesta/identity-backup/884a1d60332e7f820ac1039b7631223e")
        #expect(backup.authSecret == "CLrdKDSaRfFotq1kGlEBfAy4qInZPjtKNYE0hzlVjcQ")

        let identity = VestaIdentity.generate()
        let real = try backup.event(for: identity)
        var junk = try await RelayBackup(appId: "game", username: "alice", password: "other", options: fast).event(for: .generate())
        junk.channelId = backup.channelId
        #expect(real.replace)
        #expect(backup.identity(from: [junk, real]) == identity)
        #expect(backup.identity(from: [junk]) == nil)
    }

    @Test func recoverIdentity_afterLosingEveryDevice_returnsIt() async throws {
        let relay = FakeRelay("main")
        let identity = VestaIdentity.generate()
        relay.append(try await RelayBackup(appId: "app", username: "alice", password: "pw", options: fast).event(for: identity))
        let options = VestaConnectionOptions(
            channels: [], identity: .generate(), relays: ["wss://main/ws"], socketFactory: FakeRelays(relays: ["wss://main/ws": relay]))
        #expect(try await recoverIdentity(username: "alice", password: "pw", connection: options, appId: "app", backupOptions: fast) == identity)
        #expect(try await recoverIdentity(username: "alice", password: "no", connection: options, appId: "app", backupOptions: fast) == nil)
    }
}
