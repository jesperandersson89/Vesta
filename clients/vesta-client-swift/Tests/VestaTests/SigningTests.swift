import Foundation
import Testing

@testable import Vesta

/// The expected values are the vectors the C#, TypeScript, Python and Kotlin SDKs are tested against.
struct SigningTests {
    private let identity: VestaIdentity

    init() throws {
        identity = try VestaIdentity(privateKey: Data(count: 32))
    }

    private func vectorEvent() throws -> VestaEvent {
        VestaEvent(
            id: "0190e8f0-0000-7000-8000-000000000001",
            channelId: "demo/chat",
            timestamp: "2026-01-02T03:04:05.678Z",
            clientId: identity.clientId,
            eventType: "chat.message",
            payload: try JSONValue.parse(
                #"{"text":"héllo ☃ \n","n":1.5,"big":1e21,"small":1e-7,"i":42,"arr":[true,null,"x"],"b":{"z":1,"a":2}}"#)
        )
    }

    @Test func identity_zeroSeed_matchesCrossLanguageClientId() {
        #expect(identity.clientId == "E545QOZLVJFyIIjZoNdBYo")
    }

    @Test func signHelloProof_zeroSeed_verifies() throws {
        let nonce = "bm9uY2Utdm9uY2Utdm9uY2U"
        let vector = "9hGCvE4icwU-17knAeGGHxw0xvyqpm38vbgrC0z8ZREQWCtRk9UoPGNP_o0bp0-ABGhIXJAY5rrDsblaYih_DQ"
        let input: Data = Signing.buildHelloProofInput(nonce: nonce, clientId: identity.clientId)
        let own: String = try Signing.signHelloProof(nonce: nonce, clientId: identity.clientId, seed: identity.privateKey)
        for proof in [vector, own] {
            let signature: Data = try #require(Base64Url.decode(proof))
            #expect(Signing.verify(signature: signature, message: input, publicKey: identity.publicKey))
        }
    }

    @Test func buildSigningInput_vectorEvent_matchesCrossLanguageBytes() throws {
        let expected = #"{"channelId":"demo/chat","clientId":"E545QOZLVJFyIIjZoNdBYo","id":"0190e8f0-0000-7000-8000-000000000001","parentId":null,"payload":{"arr":[true,null,"x"],"b":{"a":2,"z":1},"big":1e+21,"i":42,"n":1.5,"small":1e-7,"text":"héllo ☃ \n"},"timestamp":"2026-01-02T03:04:05Z","type":"chat.message"}"#
        #expect(String(decoding: try Signing.buildSigningInput(vectorEvent()), as: UTF8.self) == expected)
    }

    @Test func verifyEvent_signatureFromOtherSdk_isValid() throws {
        var event: VestaEvent = try vectorEvent()
        event.signature = "gZAVio_b2P24t5HxZ1TgpuUHdNVLIbk60hCdUdmq4SSO4OQ1BV23hkj9WUzasXpwNVjNaN2grWwXmW3gRo3VCA"
        #expect(Signing.verifyEvent(event, publicKey: identity.publicKey))
        event.payload = "changed"
        #expect(!Signing.verifyEvent(event, publicKey: identity.publicKey))
    }

    @Test func verifyEvent_missingOrGarbageSignature_isInvalid() throws {
        var event: VestaEvent = try vectorEvent()
        #expect(!Signing.verifyEvent(event, publicKey: identity.publicKey))
        event.signature = "not*base64"
        #expect(!Signing.verifyEvent(event, publicKey: identity.publicKey))
    }

    @Test(arguments: [
        ("2026-01-02T05:04:05.9999999+02:00", "2026-01-02T03:04:05Z"),
        ("2024-02-29T23:30:00-01:00", "2024-03-01T00:30:00Z"),
        ("1969-12-31T23:59:59Z", "1969-12-31T23:59:59Z"),
    ])
    func normalizeTimestampForSigning_offsetAndFraction_isUtcSeconds(input: String, expected: String) throws {
        #expect(try Signing.normalizeTimestampForSigning(input) == expected)
    }

    @Test(arguments: [
        (0.0, "0"), (-0.0, "0"), (100.0, "100"), (-1.5, "-1.5"), (1e20, "100000000000000000000"), (1e21, "1e+21"),
        (0.000001, "0.000001"), (1e-7, "1e-7"), (123456.789, "123456.789"), (1.2345e-9, "1.2345e-9"),
        (Double.leastNonzeroMagnitude, "5e-324"), (1.7976931348623157e308, "1.7976931348623157e+308"), (9007199254740992.0, "9007199254740992"),
    ])
    func formatNumber_matchesECMAScript(value: Double, expected: String) throws {
        #expect(try JCS.formatNumber(value) == expected)
    }

    @Test func createEvent_withIdentity_isSignedVersion7() throws {
        let event: VestaEvent = try createEvent(
            channelId: "demo/chat", identity: identity, eventType: "chat.message", payload: ["a": nil])
        #expect(event.clientId == identity.clientId)
        #expect(Array(event.id)[14] == "7")
        #expect(Signing.verifyEvent(event, publicKey: identity.publicKey))
    }

    @Test func identity_jsonRoundTrip_keepsKeyAndNeverPrintsIt() throws {
        let generated = VestaIdentity.generate()
        #expect(try VestaIdentity(json: generated.toJSON()) == generated)
        var dumped = ""
        dump(generated, to: &dumped)
        #expect(!(dumped + String(reflecting: generated)).contains(generated.privateKeyB64))
    }
}
