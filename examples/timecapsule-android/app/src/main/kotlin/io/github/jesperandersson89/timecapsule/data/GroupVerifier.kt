package io.github.jesperandersson89.timecapsule.data

import io.github.jesperandersson89.vesta.Base64Url
import io.github.jesperandersson89.vesta.DeviceGroupProjection
import io.github.jesperandersson89.vesta.SequencedEvent
import io.github.jesperandersson89.vesta.Signing
import io.github.jesperandersson89.vesta.VestaEvent
import java.time.Instant
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException

/** A device that is or was in a person's group; [removedAt] is when the relay received its unlink (null: still in). */
class GroupMember(val publicKey: ByteArray, val removedAt: Instant?)

/**
 * Who belongs to a person, checked on this phone rather than taken from the relay.
 *
 * A device group channel is public, so the relay (or anyone) could add events to it. [DeviceGroupProjection] leaves
 * signature checks to the caller; this does them, starting from the one key we trust: the founder key in the person's
 * signed contact card (or envelope). An event counts only when it is signed by a key that is already trusted, so a
 * forged `link` from a stranger, or a relay that rewrites history, cannot add a phone.
 *
 * Former members are kept with the time they were removed: what a lost phone signed *before* it was replaced still
 * counts (the capsules it sent, the contacts it saved), anything it signs afterwards does not.
 */
object GroupVerifier {
    /** Current and former members by client id, or null when the group's founder is not [founderKey]. */
    fun members(groupId: String, founderKey: ByteArray, events: List<SequencedEvent>): Map<String, GroupMember>? {
        val founderId: String = Signing.deriveClientId(founderKey)
        val projection = DeviceGroupProjection(groupId)
        val current: MutableMap<String, ByteArray> = linkedMapOf(founderId to founderKey)
        val former: MutableMap<String, GroupMember> = LinkedHashMap()
        for (sequenced: SequencedEvent in events) {
            val event: VestaEvent = sequenced.event
            val key: ByteArray = current[event.clientId] ?: continue
            if (!Signing.verifyEvent(event, key)) continue
            projection.apply(sequenced)
            val next: MutableMap<String, ByteArray> = LinkedHashMap()
            for ((clientId: String, publicKey: String) in projection.state.members) {
                next[clientId] = if (clientId == founderId) founderKey else Base64Url.decode(publicKey)
            }
            for ((clientId: String, publicKey: ByteArray) in current) {
                // An unlink only counts once the relay has sequenced it; a local copy has no time yet.
                if (clientId !in next) former[clientId] = GroupMember(publicKey, receivedAt(sequenced) ?: Instant.MIN)
            }
            next.keys.forEach { former.remove(it) }
            current.clear()
            current.putAll(next)
        }
        if (!projection.isMember(founderId)) return null
        return former + current.mapValues { (_, key: ByteArray) -> GroupMember(key, null) }
    }

    /**
     * True when [event] is signed by a member of the group at the time the relay received it. An event this phone has
     * not had sequenced yet (no `receivedAt`) counts only for current members.
     */
    fun signedByMember(event: SequencedEvent, members: Map<String, GroupMember>): Boolean {
        val member: GroupMember = members[event.event.clientId] ?: return false
        val removedAt: Instant? = member.removedAt
        if (removedAt != null) {
            val received: Instant = receivedAt(event) ?: return false
            if (!received.isBefore(removedAt)) return false
        }
        return Signing.verifyEvent(event.event, member.publicKey)
    }

    private fun receivedAt(event: SequencedEvent): Instant? = try {
        event.receivedAt.takeIf { it.isNotEmpty() }?.let { OffsetDateTime.parse(it).toInstant() }
    } catch (_: DateTimeParseException) {
        null
    }
}
