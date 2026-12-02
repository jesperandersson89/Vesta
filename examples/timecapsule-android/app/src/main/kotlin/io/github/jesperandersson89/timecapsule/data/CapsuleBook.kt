package io.github.jesperandersson89.timecapsule.data

import io.github.jesperandersson89.vesta.Base64Url
import io.github.jesperandersson89.vesta.ChannelKeyPair
import io.github.jesperandersson89.vesta.DeviceGroups
import io.github.jesperandersson89.vesta.SequencedEvent
import io.github.jesperandersson89.vesta.Shamir
import io.github.jesperandersson89.vesta.ShamirShare
import java.time.Instant
import kotlinx.serialization.json.JsonObject

/** What this phone knows about its owner: enough to read the mailbox, open envelopes and recognise its own releases. */
data class Me(val person: Person, val inbox: ChannelKeyPair) {
    val groupId: String get() = person.groupId
}

/** Everything derived from the cached events at one instant. */
data class Book(
    val contacts: List<Contact>,
    val capsules: List<CapsuleView>,
    /** Channels this phone should hold and follow, given what it knows so far. */
    val channels: Set<String>,
    /** Capsules whose date has passed and whose share I have not released yet. */
    val dueReleases: List<Envelope>,
)

/** A contact and whether their card matches their device group: true, false (a forged card) or null (still checking). */
data class Contact(val person: Person, val verified: Boolean?)

enum class CapsuleStatus { VERIFYING, SEALED, WAITING, OPEN, BROKEN }

data class CapsuleView(
    val id: String,
    val title: String,
    val openAt: Instant,
    val author: Person,
    val recipients: List<Person>,
    val threshold: Int,
    /** When the relay received the capsule: the author could not backdate it. */
    val writtenAt: String,
    val status: CapsuleStatus,
    /** Recipients (by group id) known to have released their share, me included. */
    val releasedBy: Set<String>,
    /** Distinct shares this phone holds: my own plus those released to me. */
    val sharesHeld: Int,
    val text: String? = null,
    /**
     * True when the author is me or one of my verified contacts, and [author] then carries the name from *their* card.
     * Otherwise the name is only what the sender claims, and the UI says so.
     */
    val authorKnown: Boolean = false,
)

/**
 * Turns the events this phone holds into contacts and capsules. Pure: the same events and clock give the same book,
 * which is what the JVM tests drive.
 *
 * Trust rules (the relay never looks at payloads, and three of the four channel kinds are open):
 * - a contact note in my mailbox counts only when signed by one of my own devices;
 * - a capsule counts only when its event is signed by a member of the author's device group, where the group is
 *   verified from the founder key in the envelope ([GroupVerifier]); the author's *name* is believed only from my own
 *   or a contact's card (a stranger can sign a capsule from their own group and call themselves anything);
 * - a released share counts only when the release is signed by a member of the group it claims to come from, and
 *   that group is one of the capsule's recipients.
 */
object CapsuleBook {
    fun compute(me: Me, events: (String) -> List<SequencedEvent>, now: Instant): Book {
        val channels: MutableSet<String> = linkedSetOf(
            CapsuleProtocol.mailboxChannel(me.groupId),
            DeviceGroups.deviceGroupChannel(me.groupId),
        )
        val groups = GroupCache(events)
        val myDevices: Map<String, GroupMember> = groups.members(me.person) ?: emptyMap()

        val capsuleIds: MutableList<String> = ArrayList()
        val contacts: MutableMap<String, Person> = LinkedHashMap()
        for (sequenced: SequencedEvent in events(CapsuleProtocol.mailboxChannel(me.groupId))) {
            if (sequenced.event.eventType != CapsuleProtocol.NOTE) continue
            when (val note: Note? = CapsuleProtocol.openNote(sequenced.event.payload, me.groupId, me.inbox)) {
                is Note.CapsuleArrived -> if (note.capsuleId !in capsuleIds) capsuleIds += note.capsuleId
                is Note.ContactSaved -> {
                    if (!GroupVerifier.signedByMember(sequenced, myDevices)) continue
                    val person: Person = CapsuleProtocol.decodeCard(note.card) ?: continue
                    if (person.groupId != me.groupId) contacts[person.groupId] = person
                }
                null -> Unit
            }
        }

        val capsules: MutableList<CapsuleView> = ArrayList()
        val due: MutableList<Envelope> = ArrayList()
        for (capsuleId: String in capsuleIds) {
            channels += CapsuleProtocol.capsuleChannel(capsuleId)
            val found: Found = findCapsule(me, capsuleId, events(CapsuleProtocol.capsuleChannel(capsuleId)), groups) ?: continue
            channels += DeviceGroups.deviceGroupChannel(found.envelope.author.groupId)
            // An envelope's author is only a claim; a name is believed only from my own card or a contact's card.
            val claimed: Person = found.envelope.author
            val known: Person? = when {
                claimed.groupId == me.groupId && claimed.founderKey == me.person.founderKey -> me.person
                else -> contacts[claimed.groupId]?.takeIf { it.founderKey == claimed.founderKey }
            }
            fun named(view: CapsuleView): CapsuleView = if (known != null) view.copy(author = known, authorKnown = true) else view
            if (found.verified != true) {
                // Unverifiable yet: show it only when it claims to come from someone I know.
                if (found.verified == null && known != null) capsules += named(view(found, CapsuleStatus.VERIFYING, emptySet(), 1))
                continue
            }
            channels += CapsuleProtocol.releaseChannel(capsuleId)
            found.envelope.recipients.forEach { channels += DeviceGroups.deviceGroupChannel(it.groupId) }
            val (view: CapsuleView, releasedByMe: Boolean) = evaluate(me, found, events(CapsuleProtocol.releaseChannel(capsuleId)), groups, myDevices, now)
            capsules += named(view)
            if (!releasedByMe && now >= found.envelope.openAt && found.envelope.recipients.size > 1) due += found.envelope
        }
        capsules.sortWith(compareBy<CapsuleView> { it.status == CapsuleStatus.OPEN }.thenBy { it.openAt })
        val contactViews: List<Contact> = contacts.values.sortedBy { it.name.lowercase() }.map { person: Person ->
            channels += DeviceGroups.deviceGroupChannel(person.groupId)
            Contact(person, if (groups.hasEvents(person)) groups.members(person) != null else null)
        }
        return Book(contactViews, capsules, channels, due)
    }

    private class Found(val envelope: Envelope, val body: JsonObject, val writtenAt: String, val verified: Boolean?)

    /** The first capsule event that holds an envelope for me and is signed by its author's group (null: not checkable yet). */
    private fun findCapsule(me: Me, capsuleId: String, events: List<SequencedEvent>, groups: GroupCache): Found? {
        var pending: Found? = null
        for (sequenced: SequencedEvent in events) {
            if (sequenced.event.eventType != CapsuleProtocol.CAPSULE) continue
            val (envelope: Envelope, body: JsonObject) = CapsuleProtocol.openCapsule(sequenced.event.payload, capsuleId, me.groupId, me.inbox) ?: continue
            val writtenAt: String = sequenced.receivedAt.ifEmpty { sequenced.event.timestamp }
            val authors: Map<String, GroupMember>? = groups.members(envelope.author)
            when {
                authors == null -> if (pending == null && !groups.hasEvents(envelope.author)) pending = Found(envelope, body, writtenAt, null)
                GroupVerifier.signedByMember(sequenced, authors) -> return Found(envelope, body, writtenAt, true)
            }
        }
        return pending
    }

    private fun evaluate(
        me: Me,
        found: Found,
        releases: List<SequencedEvent>,
        groups: GroupCache,
        myDevices: Map<String, GroupMember>,
        now: Instant,
    ): Pair<CapsuleView, Boolean> {
        val envelope: Envelope = found.envelope
        val recipients: Map<String, Person> = envelope.recipients.associateBy { it.groupId }
        val shares: MutableMap<String, ShamirShare> = linkedMapOf(me.groupId to envelope.share)
        val releasedBy: MutableSet<String> = LinkedHashSet()
        for (sequenced: SequencedEvent in releases) {
            if (sequenced.event.eventType != CapsuleProtocol.RELEASE) continue
            if (GroupVerifier.signedByMember(sequenced, myDevices)) {
                releasedBy += me.groupId
                continue
            }
            val released: ReleasedShare = CapsuleProtocol.openRelease(sequenced.event.payload, envelope.capsuleId, me.groupId, me.inbox) ?: continue
            val sender: Person = recipients[released.from]?.takeIf { it.groupId != me.groupId } ?: continue
            val senders: Map<String, GroupMember> = groups.members(sender) ?: continue
            if (!GroupVerifier.signedByMember(sequenced, senders)) continue
            releasedBy += sender.groupId
            shares.putIfAbsent(sender.groupId, released.share)
        }
        val releasedByMe: Boolean = me.groupId in releasedBy
        val due: Boolean = now >= envelope.openAt
        val text: String? = if (due && shares.size >= envelope.threshold) open(envelope, found.body, shares.values.toList()) else null
        val status: CapsuleStatus = when {
            !due -> CapsuleStatus.SEALED
            text != null -> CapsuleStatus.OPEN
            shares.size >= envelope.threshold -> CapsuleStatus.BROKEN
            else -> CapsuleStatus.WAITING
        }
        return view(found, status, releasedBy, shares.size, text) to releasedByMe
    }

    /** Combines the shares; if a bad share spoils the result, tries every threshold-sized subset before giving up. */
    private fun open(envelope: Envelope, body: JsonObject, shares: List<ShamirShare>): String? {
        val distinct: List<ShamirShare> = shares.distinctBy { it.index }
        CapsuleProtocol.decryptBody(Shamir.combine(distinct), envelope.capsuleId, body)?.let { return it }
        if (distinct.size == envelope.threshold) return null
        for (subset: List<ShamirShare> in subsets(distinct, envelope.threshold)) {
            CapsuleProtocol.decryptBody(Shamir.combine(subset), envelope.capsuleId, body)?.let { return it }
        }
        return null
    }

    private fun <T> subsets(items: List<T>, size: Int): Sequence<List<T>> = sequence {
        if (size == 0) {
            yield(emptyList())
            return@sequence
        }
        for (i: Int in 0..items.size - size) {
            for (rest: List<T> in subsets(items.subList(i + 1, items.size), size - 1)) yield(listOf(items[i]) + rest)
        }
    }

    private fun view(found: Found, status: CapsuleStatus, releasedBy: Set<String>, sharesHeld: Int, text: String? = null): CapsuleView =
        CapsuleView(
            id = found.envelope.capsuleId,
            title = found.envelope.title,
            openAt = found.envelope.openAt,
            author = found.envelope.author,
            recipients = found.envelope.recipients,
            threshold = found.envelope.threshold,
            writtenAt = found.writtenAt,
            status = status,
            releasedBy = releasedBy,
            sharesHeld = sharesHeld,
            text = text,
        )

    /** Verifies each person's device group once per computation. */
    private class GroupCache(private val events: (String) -> List<SequencedEvent>) {
        private val cache: MutableMap<String, Map<String, GroupMember>?> = HashMap()

        fun hasEvents(person: Person): Boolean = events(DeviceGroups.deviceGroupChannel(person.groupId)).isNotEmpty()

        fun members(person: Person): Map<String, GroupMember>? = cache.getOrPut("${person.groupId}/${person.founderKey}") {
            GroupVerifier.members(person.groupId, Base64Url.decode(person.founderKey), events(DeviceGroups.deviceGroupChannel(person.groupId)))
        }
    }
}
