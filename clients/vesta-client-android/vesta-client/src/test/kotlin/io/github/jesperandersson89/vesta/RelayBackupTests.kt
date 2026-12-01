package io.github.jesperandersson89.vesta

import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class RelayBackupTests {
    private val fast: IdentityBackupOptions = IdentityBackupOptions(memoryKiB = 256, iterations = 1)

    private fun derive(app: String, user: String, password: String, options: IdentityBackupOptions = fast): RelayBackup =
        runBlocking { RelayBackup.derive(app, user, password, options) }

    @Test
    fun derive_channelId_matchesThePythonSdkVector() {
        assertEquals("vesta/identity-backup/884a1d60332e7f820ac1039b7631223e", derive("game", "alice", "pw").channelId)
    }

    @Test
    fun derive_channelId_isDeterministicAndDependsOnEveryInput() {
        val channel: String = derive("game", "alice", "pw").channelId

        assertEquals(channel, derive("game", "  Alice ", "pw").channelId)
        assertNotEquals(channel, derive("other", "alice", "pw").channelId)
        assertNotEquals(channel, derive("game", "bob", "pw").channelId)
        assertNotEquals(channel, derive("game", "alice", "other").channelId)
        assertTrue(Regex("^vesta/identity-backup/[0-9a-f]{32}$").matches(channel))
    }

    @Test
    fun derive_blankAppOrUsername_throws() {
        assertThrows(IllegalArgumentException::class.java) { derive("", "alice", "pw") }
        assertThrows(IllegalArgumentException::class.java) { derive("game", "", "pw") }
    }

    @Test
    fun derive_costOutsideTheAllowedRange_throws() {
        assertThrows(IdentityBackupException::class.java) { derive("game", "alice", "pw", IdentityBackupOptions(1, 1)) }
    }

    @Test
    fun authSecret_matchesThePythonSdkVector() {
        assertEquals("CLrdKDSaRfFotq1kGlEBfAy4qInZPjtKNYE0hzlVjcQ", derive("game", "alice", "pw").authSecret)
    }

    @Test
    fun authSecret_dependsOnEveryInput() {
        val secret: String = derive("game", "alice", "pw").authSecret

        assertNotEquals(secret, derive("game", "alice", "other").authSecret)
        assertNotEquals(secret, derive("game", "bob", "pw").authSecret)
        assertNotEquals(secret, derive("other", "alice", "pw").authSecret)
    }

    @Test
    fun authSecret_revealsNeitherTheKeyNorTheChannel() {
        val backup: RelayBackup = derive("game", "alice", "pw")

        assertEquals(43, backup.authSecret.length)
        assertTrue(!backup.channelId.contains(backup.authSecret))
    }

    @Test
    fun exportBlob_thenImportBlob_restoresTheIdentityForTheSameAccount() {
        val identity: VestaIdentity = VestaIdentity.generate()
        val blob: String = derive("game", "alice", "pw").exportBlob(identity)

        assertEquals(identity.clientId, derive("game", "alice", "pw").importBlob(blob).clientId)
    }

    @Test
    fun importBlob_otherAccountOrPassword_throws() {
        val identity: VestaIdentity = VestaIdentity.generate()
        val blob: String = derive("game", "alice", "pw").exportBlob(identity)

        assertThrows(IdentityBackupException::class.java) { derive("game", "alice", "wrong").importBlob(blob) }
        assertThrows(IdentityBackupException::class.java) { derive("game", "bob", "pw").importBlob(blob) }
    }

    @Test
    fun importBlob_standaloneExportUnderARandomSalt_throws() = runBlocking {
        val identity: VestaIdentity = VestaIdentity.generate()
        val standalone: String = identity.exportEncrypted("pw", fast)

        assertThrows(IdentityBackupException::class.java) { derive("game", "alice", "pw").importBlob(standalone) }
        Unit
    }

    @Test
    fun createEvent_isASignedReplaceEventAndRestoreRecoversTheIdentity() {
        val identity: VestaIdentity = VestaIdentity.generate()
        val backup: RelayBackup = derive("game", "alice", "pw")

        val event: VestaEvent = backup.createEvent(identity)

        assertTrue(event.replace)
        assertEquals("vesta.identity-backup", event.eventType)
        assertEquals(backup.channelId, event.channelId)
        assertEquals(identity.clientId, event.clientId)
        assertTrue(Signing.verifyEvent(event, identity.publicKey))
        val restored: VestaIdentity? = derive("game", "alice", "pw").restore(listOf(event))
        assertNotNull(restored)
        assertEquals(identity.clientId, restored!!.clientId)
    }

    @Test
    fun restore_junkFromOtherPublishers_isSkippedAndTheRealBackupFound() {
        val identity: VestaIdentity = VestaIdentity.generate()
        val attacker: VestaIdentity = VestaIdentity.generate()
        val backup: RelayBackup = derive("game", "alice", "pw")
        val real: VestaEvent = backup.createEvent(identity)
        // An attacker who knows the channel can publish a blob under their own key with a different password.
        val junk: VestaEvent = derive("game", "alice", "attacker-pw").createEvent(attacker).copy(channelId = backup.channelId)
        val garbage: VestaEvent = real.copy(
            id = UUID.randomUUID().toString(),
            payload = JsonObject(mapOf("hello" to JsonPrimitive("world"))),
        )

        val restored: VestaIdentity? = backup.restore(listOf(junk, garbage, real))

        assertNotNull(restored)
        assertEquals(identity.clientId, restored!!.clientId)
    }

    @Test
    fun restore_wrongPassword_returnsNull() {
        val event: VestaEvent = derive("game", "alice", "pw").createEvent(VestaIdentity.generate())

        assertNull(derive("game", "alice", "wrong").restore(listOf(event)))
    }

    @Test
    fun restore_blobsWithOtherKdfSettings_areIgnored() {
        val event: VestaEvent = derive("game", "alice", "pw").createEvent(VestaIdentity.generate())

        assertNull(derive("game", "alice", "pw", IdentityBackupOptions(512, 1)).restore(listOf(event)))
    }

    @Test
    fun restore_eventsOnOtherChannelsOrTypes_areIgnored() {
        val identity: VestaIdentity = VestaIdentity.generate()
        val backup: RelayBackup = derive("game", "alice", "pw")
        val real: VestaEvent = backup.createEvent(identity)

        assertNull(backup.restore(listOf(real.copy(channelId = "other/channel"), real.copy(eventType = "something.else"))))
    }
}
