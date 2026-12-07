package io.github.jesperandersson89.timecapsule

import io.github.jesperandersson89.timecapsule.data.Book
import io.github.jesperandersson89.timecapsule.data.CapsuleBook
import io.github.jesperandersson89.timecapsule.data.CapsuleProtocol
import io.github.jesperandersson89.timecapsule.data.CapsuleStatus
import io.github.jesperandersson89.timecapsule.data.CapsuleView
import io.github.jesperandersson89.timecapsule.data.Envelope
import io.github.jesperandersson89.timecapsule.data.GroupMember
import io.github.jesperandersson89.timecapsule.data.GroupVerifier
import io.github.jesperandersson89.timecapsule.data.Me
import io.github.jesperandersson89.timecapsule.data.Note
import io.github.jesperandersson89.timecapsule.data.Person
import io.github.jesperandersson89.vesta.Base64Url
import io.github.jesperandersson89.vesta.ChannelKeyPair
import io.github.jesperandersson89.vesta.DeviceGroups
import io.github.jesperandersson89.vesta.SequencedEvent
import io.github.jesperandersson89.vesta.VestaEvent
import io.github.jesperandersson89.vesta.VestaIdentity
import io.github.jesperandersson89.vesta.createEvent
import java.time.Instant
import java.util.UUID
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The capsule format and the trust rules, with every party simulated on the JVM and an injected clock. */
class CapsuleBookTests {
    /** One person: a recovery seed (the paper), the identities and keys it derives, and one phone. */
    private class Party(val name: String) {
        val seed: ByteArray = ByteArray(32).also { java.security.SecureRandom().nextBytes(it) }
        val paper: VestaIdentity = VestaIdentity.fromPrivateKey(seed)
        val groupId: String = CapsuleProtocol.groupIdOf(seed)
        val inbox: ChannelKeyPair = CapsuleProtocol.inboxOf(seed)
        val phone: VestaIdentity = VestaIdentity.generate()
        val person: Person = Person(groupId, name, Base64Url.encode(inbox.publicKey), paper.publicKeyB64)
        val me: Me = Me(person, inbox)
        val card: String = CapsuleProtocol.encodeCard(person, paper)
        val groupEvents: List<VestaEvent> = listOf(
            DeviceGroups.buildAnnounce(paper, groupId, "Recovery phrase"),
            DeviceGroups.buildLink(paper, groupId, phone.publicKey, "phone"),
        )
    }

    /** A relay in memory: channel -> sequenced events, each received one second after the previous one. */
    private class Log {
        private val channels: MutableMap<String, MutableList<SequencedEvent>> = HashMap()
        private var sequence = 0L

        fun add(event: VestaEvent): VestaEvent {
            sequence++
            channels.getOrPut(event.channelId) { ArrayList() } += SequencedEvent(event, sequence, Instant.parse("2026-12-02T10:00:00Z").plusSeconds(sequence).toString())
            return event
        }

        fun events(channel: String): List<SequencedEvent> = channels[channel] ?: emptyList()

        fun join(vararg parties: Party) = parties.forEach { p -> p.groupEvents.forEach { add(it) } }
    }

    private val written: Instant = Instant.parse("2026-12-02T10:00:00Z")
    private val openAt: Instant = Instant.parse("2036-12-24T00:00:00Z")
    private val anna = Party("Anna")
    private val bo = Party("Bo")
    private val cleo = Party("Cleo")
    private val log = Log().also { it.join(anna, bo, cleo) }

    private fun book(party: Party, now: Instant): Book = CapsuleBook.compute(party.me, log::events, now)

    /** Anna writes to herself, Bo and Cleo, 2 of 3 to open, and tells each of them. */
    private fun send(signer: VestaIdentity = anna.phone): String {
        val id: String = UUID.randomUUID().toString()
        val recipients: List<Person> = listOf(anna.person, bo.person, cleo.person)
        val payload: JsonObject = CapsuleProtocol.buildCapsule(id, "For 2036", "Hello from 2026", openAt, anna.person, recipients, 2)
        log.add(createEvent(CapsuleProtocol.capsuleChannel(id), signer, CapsuleProtocol.CAPSULE, payload))
        for (r: Person in recipients) {
            log.add(createEvent(CapsuleProtocol.mailboxChannel(r.groupId), anna.phone, CapsuleProtocol.NOTE, CapsuleProtocol.notePayload(Note.CapsuleArrived(id), r)))
        }
        return id
    }

    private fun release(party: Party, envelope: Envelope, signer: VestaIdentity = party.phone, from: String = party.groupId) {
        log.add(
            createEvent(
                CapsuleProtocol.releaseChannel(envelope.capsuleId),
                signer,
                CapsuleProtocol.RELEASE,
                CapsuleProtocol.releasePayload(envelope, from),
            ),
        )
    }

    private fun capsule(party: Party, now: Instant): CapsuleView = book(party, now).capsules.single()

    @Test
    fun contactCard_roundTrips_andATamperedCardIsRejected() {
        assertEquals(anna.person, CapsuleProtocol.decodeCard(anna.card))
        val json: String = String(Base64Url.decode(anna.card.removePrefix("vtc1.")), Charsets.UTF_8).replace("\"Anna\"", "\"Mallory\"")
        assertNull(CapsuleProtocol.decodeCard("vtc1." + Base64Url.encode(json.toByteArray(Charsets.UTF_8))))
        assertNull(CapsuleProtocol.decodeCard("not a card"))
    }

    @Test
    fun keysDerivedFromThePhrase_areStable() {
        val again = VestaIdentity.fromRecoveryPhrase(anna.paper.toRecoveryPhrase())
        assertEquals(anna.groupId, CapsuleProtocol.groupIdOf(again.privateKey))
        assertEquals(Base64Url.encode(anna.inbox.publicKey), Base64Url.encode(CapsuleProtocol.inboxOf(again.privateKey).publicKey))
        assertTrue(CapsuleProtocol.isGroupId(anna.groupId))
    }

    @Test
    fun beforeTheDate_everyRecipientSeesTheTitleButNothingOpensOrReleases() {
        send()
        for (party: Party in listOf(anna, bo, cleo)) {
            val view: CapsuleView = capsule(party, written)
            assertEquals(CapsuleStatus.SEALED, view.status)
            assertEquals("For 2036", view.title)
            assertNull(view.text)
            assertTrue(book(party, written).dueReleases.isEmpty())
        }
    }

    @Test
    fun afterTheDate_oneShareIsNotEnough_twoOpenIt_andReleasesAreVisible() {
        send()
        val after: Instant = openAt.plusSeconds(1)
        assertEquals(CapsuleStatus.WAITING, capsule(cleo, after).status)
        assertEquals(1, capsule(cleo, after).sharesHeld)

        val boEnvelope: Envelope = book(bo, after).dueReleases.single()
        release(bo, boEnvelope)
        assertTrue("Bo's own release is recognised", book(bo, after).dueReleases.isEmpty())

        val opened: CapsuleView = capsule(cleo, after)
        assertEquals(CapsuleStatus.OPEN, opened.status)
        assertEquals("Hello from 2026", opened.text)
        assertEquals(setOf(bo.groupId), opened.releasedBy)
        assertEquals("Anna sees who released", setOf(bo.groupId), capsule(anna, after).releasedBy)
        assertEquals(CapsuleStatus.OPEN, capsule(anna, after).status)
        assertEquals("Bo needs a second share too", CapsuleStatus.WAITING, capsule(bo, after).status)
    }

    @Test
    fun aCapsuleSignedByAStranger_isIgnored() {
        send(signer = VestaIdentity.generate())
        assertTrue(book(bo, written).capsules.isEmpty())
    }

    @Test
    fun aReleaseSignedByAStrangerClaimingToBeBo_isIgnored() {
        send()
        val after: Instant = openAt.plusSeconds(1)
        release(bo, book(bo, after).dueReleases.single(), signer = VestaIdentity.generate())
        val view: CapsuleView = capsule(cleo, after)
        assertEquals(CapsuleStatus.WAITING, view.status)
        assertTrue(view.releasedBy.isEmpty())
    }

    @Test
    fun contactNotes_countOnlyFromMyOwnDevices() {
        val mailbox: String = CapsuleProtocol.mailboxChannel(anna.groupId)
        log.add(createEvent(mailbox, VestaIdentity.generate(), CapsuleProtocol.NOTE, CapsuleProtocol.notePayload(Note.ContactSaved(cleo.card), anna.person)))
        assertTrue(book(anna, written).contacts.isEmpty())

        log.add(createEvent(mailbox, anna.phone, CapsuleProtocol.NOTE, CapsuleProtocol.notePayload(Note.ContactSaved(bo.card), anna.person)))
        assertEquals(listOf("Bo"), book(anna, written).contacts.map { it.person.name })
        assertEquals(true, book(anna, written).contacts.single().verified)
    }

    @Test
    fun groupVerifier_ignoresForgedLinks_andRejectsAnotherFounder() {
        val stranger: VestaIdentity = VestaIdentity.generate()
        log.add(DeviceGroups.buildLink(stranger, anna.groupId, stranger.publicKey))
        val channel: String = DeviceGroups.deviceGroupChannel(anna.groupId)
        val members: Map<String, GroupMember> = GroupVerifier.members(anna.groupId, anna.paper.publicKey, log.events(channel))!!
        assertEquals(setOf(anna.paper.clientId, anna.phone.clientId), members.keys)
        assertNull(GroupVerifier.members(anna.groupId, stranger.publicKey, log.events(channel)))
    }

    @Test
    fun aRestoredPhoneReplacesTheOldOne_andItsReleaseCounts() {
        send()
        val newPhone: VestaIdentity = VestaIdentity.generate()
        log.add(DeviceGroups.buildLink(bo.paper, bo.groupId, newPhone.publicKey, "restored phone"))
        log.add(DeviceGroups.buildUnlink(bo.paper, bo.groupId, bo.phone.publicKey, "replaced"))
        val after: Instant = openAt.plusSeconds(1)
        val envelope: Envelope = book(bo, after).dueReleases.single()

        release(bo, envelope) // from the old, unlinked phone: no longer counts
        assertEquals(CapsuleStatus.WAITING, capsule(cleo, after).status)
        release(bo, envelope, signer = newPhone)
        assertEquals(CapsuleStatus.OPEN, capsule(cleo, after).status)
    }

    @Test
    fun aCapsuleToMyselfOnly_opensOnItsDateWithoutReleases() {
        val id: String = UUID.randomUUID().toString()
        log.add(
            createEvent(
                CapsuleProtocol.capsuleChannel(id),
                anna.phone,
                CapsuleProtocol.CAPSULE,
                CapsuleProtocol.buildCapsule(id, "Note to self", "Remember", openAt, anna.person, listOf(anna.person), 1),
            ),
        )
        log.add(createEvent(CapsuleProtocol.mailboxChannel(anna.groupId), anna.phone, CapsuleProtocol.NOTE, CapsuleProtocol.notePayload(Note.CapsuleArrived(id), anna.person)))
        assertEquals(CapsuleStatus.SEALED, capsule(anna, written).status)
        val after: CapsuleView = capsule(anna, openAt)
        assertEquals("Remember", after.text)
        assertTrue(book(anna, openAt).dueReleases.isEmpty())
    }

    @Test
    fun whatTheOldPhoneSignedBeforeARestore_stillCounts() {
        val mailbox: String = CapsuleProtocol.mailboxChannel(anna.groupId)
        log.add(createEvent(mailbox, anna.phone, CapsuleProtocol.NOTE, CapsuleProtocol.notePayload(Note.ContactSaved(bo.card), anna.person)))
        send() // signed by Anna's old phone
        val newPhone: VestaIdentity = VestaIdentity.generate()
        log.add(DeviceGroups.buildLink(anna.paper, anna.groupId, newPhone.publicKey, "restored phone"))
        log.add(DeviceGroups.buildUnlink(anna.paper, anna.groupId, anna.phone.publicKey, "replaced"))

        assertEquals(listOf("Bo"), book(anna, written).contacts.map { it.person.name })
        assertEquals(CapsuleStatus.SEALED, capsule(bo, written).status)
        assertEquals(CapsuleStatus.SEALED, capsule(anna, written).status)
        // ...but a capsule the old phone signs after it was replaced does not.
        send()
        assertEquals(1, book(bo, written).capsules.size)
    }

    @Test
    fun aStrangersCapsule_showsTheClaimedNameOnlyAsAClaim() {
        val mallory = Party("Mom").also { log.join(it) }
        val id: String = UUID.randomUUID().toString()
        log.add(
            createEvent(
                CapsuleProtocol.capsuleChannel(id),
                mallory.phone,
                CapsuleProtocol.CAPSULE,
                CapsuleProtocol.buildCapsule(id, "Love, Mom", "…", openAt, mallory.person, listOf(mallory.person, bo.person), 2),
            ),
        )
        log.add(createEvent(CapsuleProtocol.mailboxChannel(bo.groupId), mallory.phone, CapsuleProtocol.NOTE, CapsuleProtocol.notePayload(Note.CapsuleArrived(id), bo.person)))
        val view: CapsuleView = capsule(bo, written)
        assertFalse(view.authorKnown)

        // Anna's capsule to Bo, once Bo has Anna as a contact, carries Anna's own name.
        log.add(createEvent(CapsuleProtocol.mailboxChannel(bo.groupId), bo.phone, CapsuleProtocol.NOTE, CapsuleProtocol.notePayload(Note.ContactSaved(anna.card), bo.person)))
        val annas: String = send()
        assertTrue(book(bo, written).capsules.first { it.id == annas }.authorKnown)
    }

    @Test
    fun defaultThreshold_neverLetsOnePersonOpenASharedCapsule() {
        assertEquals(1, CapsuleProtocol.defaultThreshold(1))
        assertEquals(2, CapsuleProtocol.defaultThreshold(2))
        assertEquals(2, CapsuleProtocol.defaultThreshold(3))
        assertEquals(3, CapsuleProtocol.defaultThreshold(5))
        assertFalse((2..10).any { CapsuleProtocol.defaultThreshold(it) < 2 })
        assertNotNull(Envelope.fromJson(Envelope("00000000-0000-4000-8000-000000000000", "t", openAt, anna.person, 1, listOf(anna.person), io.github.jesperandersson89.vesta.ShamirShare(1, byteArrayOf(1))).toJson()))
    }
}
