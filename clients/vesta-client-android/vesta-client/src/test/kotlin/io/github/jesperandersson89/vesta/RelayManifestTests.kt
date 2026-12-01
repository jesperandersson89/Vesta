package io.github.jesperandersson89.vesta

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class RelayManifestTests {
    private fun makeManifest(version: Int = 1): RelayManifest = RelayManifest(
        appId = "chess",
        version = version,
        issuedAt = "2026-01-01T00:00:00Z",
        relays = listOf(
            RelayEndpoint("wss://relay-a.example/ws", 0, "primary"),
            RelayEndpoint("wss://relay-b.example/ws", 1, "backup"),
        ),
        escapeFallbacks = listOf(EscapeFallback("wss://escape.example/ws", "2026-06-01T00:00:00Z")),
        ownerPublicKey = "",
    )

    @Test
    fun manifestChannelFor_appId_usesReservedRelaysChannel() {
        assertEquals("chess/vesta/relays", manifestChannelFor("chess"))
        assertEquals("vesta.relay-manifest", RELAY_MANIFEST_EVENT_TYPE)
    }

    @Test
    fun buildManifestSigningInput_manifest_matchesCanonicalJcsBytes() {
        val input: String = buildManifestSigningInput(makeManifest()).toString(Charsets.UTF_8)

        assertEquals(
            """{"appId":"chess","escapeFallbacks":[{"url":"wss://escape.example/ws","validFrom":"2026-06-01T00:00:00Z"}],""" +
                """"issuedAt":"2026-01-01T00:00:00Z","ownerPublicKey":"","relays":[""" +
                """{"label":"primary","priority":0,"url":"wss://relay-a.example/ws"},""" +
                """{"label":"backup","priority":1,"url":"wss://relay-b.example/ws"}],"version":1}""",
            input,
        )
    }

    @Test
    fun buildManifestSigningInput_missingLabelAndOffsetTimestamp_signsNullLabelAndUtcInstant() {
        val manifest: RelayManifest = RelayManifest(
            appId = "chess",
            version = 2,
            issuedAt = "2026-01-01T02:00:00.123+02:00",
            relays = listOf(RelayEndpoint("wss://a/ws", 0)),
        )

        assertEquals(
            """{"appId":"chess","escapeFallbacks":[],"issuedAt":"2026-01-01T00:00:00Z","ownerPublicKey":"",""" +
                """"relays":[{"label":null,"priority":0,"url":"wss://a/ws"}],"version":2}""",
            buildManifestSigningInput(manifest).toString(Charsets.UTF_8),
        )
    }

    @Test
    fun signManifest_manifest_populatesOwnerKeyAndSignature() {
        val owner: VestaIdentity = VestaIdentity.generate()

        val signed: RelayManifest = signManifest(makeManifest(), owner)

        assertNotNull(signed.signature)
        assertEquals(owner.publicKeyB64, signed.ownerPublicKey)
    }

    @Test
    fun signManifest_zeroSeedOwner_isDeterministic() {
        val owner: VestaIdentity = VestaIdentity.fromPrivateKey(ByteArray(32))

        assertEquals(signManifest(makeManifest(), owner).signature, signManifest(makeManifest(), owner).signature)
    }

    @Test
    fun signManifest_otherOwnerKeyDeclared_throws() {
        val owner: VestaIdentity = VestaIdentity.generate()
        val other: VestaIdentity = VestaIdentity.generate()

        assertThrows(IllegalArgumentException::class.java) {
            signManifest(makeManifest().copy(ownerPublicKey = other.publicKeyB64), owner)
        }
    }

    @Test
    fun verifyManifest_validSignature_returnsTrue() {
        val owner: VestaIdentity = VestaIdentity.generate()

        assertTrue(verifyManifest(signManifest(makeManifest(), owner), owner.publicKeyB64))
    }

    @Test
    fun verifyManifest_unsignedManifest_returnsFalse() {
        val owner: VestaIdentity = VestaIdentity.generate()

        assertFalse(verifyManifest(makeManifest().copy(ownerPublicKey = owner.publicKeyB64), owner.publicKeyB64))
    }

    @Test
    fun verifyManifest_wrongKey_returnsFalse() {
        val owner: VestaIdentity = VestaIdentity.generate()
        val attacker: VestaIdentity = VestaIdentity.generate()

        assertFalse(verifyManifest(signManifest(makeManifest(), owner), attacker.publicKeyB64))
    }

    @Test
    fun verifyManifest_selfSignedByAttackerWithOwnKeyDeclared_returnsFalse() {
        val owner: VestaIdentity = VestaIdentity.generate()
        val attacker: VestaIdentity = VestaIdentity.generate()

        assertFalse(verifyManifest(signManifest(makeManifest(), attacker), owner.publicKeyB64))
    }

    @Test
    fun verifyManifest_tamperedRelays_returnsFalse() {
        val owner: VestaIdentity = VestaIdentity.generate()
        val signed: RelayManifest = signManifest(makeManifest(), owner)

        val tampered: RelayManifest = signed.copy(relays = listOf(RelayEndpoint("wss://evil.example/ws", 0)))

        assertFalse(verifyManifest(tampered, owner.publicKeyB64))
    }

    @Test
    fun verifyManifest_tamperedVersion_returnsFalse() {
        val owner: VestaIdentity = VestaIdentity.generate()
        val signed: RelayManifest = signManifest(makeManifest(1), owner)

        assertFalse(verifyManifest(signed.copy(version = 99), owner.publicKeyB64))
    }

    @Test
    fun verifyManifest_malformedSignatureOrTimestamp_returnsFalseInsteadOfThrowing() {
        val owner: VestaIdentity = VestaIdentity.generate()
        val signed: RelayManifest = signManifest(makeManifest(), owner)

        assertFalse(verifyManifest(signed.copy(signature = "not base64url!"), owner.publicKeyB64))
        assertFalse(verifyManifest(signed.copy(issuedAt = "yesterday"), owner.publicKeyB64))
    }

    @Test
    fun toJsonFromJson_signedManifest_roundTripsAndStillVerifies() {
        val owner: VestaIdentity = VestaIdentity.generate()
        val signed: RelayManifest = signManifest(makeManifest(), owner)

        val parsed: RelayManifest? = RelayManifest.fromJson(Json.parseToJsonElement(signed.toJson().toString()))

        assertEquals(signed, parsed)
        assertTrue(verifyManifest(parsed!!, owner.publicKeyB64))
    }

    @Test
    fun fromJson_payloadWithoutOptionalFields_defaultsThem() {
        val parsed: RelayManifest? = RelayManifest.fromJson(
            Json.parseToJsonElement("""{"appId":"chess","version":3,"issuedAt":"2026-01-01T00:00:00Z","relays":[{"url":"wss://a/ws","priority":0}]}"""),
        )

        assertEquals(RelayManifest("chess", 3, "2026-01-01T00:00:00Z", listOf(RelayEndpoint("wss://a/ws", 0))), parsed)
    }

    @Test
    fun fromJson_malformedPayload_returnsNull() {
        assertNull(RelayManifest.fromJson(null))
        assertNull(RelayManifest.fromJson(Json.parseToJsonElement("[]")))
        assertNull(RelayManifest.fromJson(Json.parseToJsonElement("""{"appId":"chess"}""")))
        assertNull(
            RelayManifest.fromJson(
                Json.parseToJsonElement("""{"appId":"c","version":1,"issuedAt":"x","relays":[{"url":"u"}]}"""),
            ),
        )
    }
}
