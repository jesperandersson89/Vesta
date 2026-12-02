package io.github.jesperandersson89.timecapsule.data

import io.github.jesperandersson89.vesta.Base64Url
import io.github.jesperandersson89.vesta.ConnectionState
import io.github.jesperandersson89.vesta.RecoveryPhrase
import io.github.jesperandersson89.vesta.VestaIdentity
import java.time.Instant

/** A refusal or failure worth showing to the user as is. */
class CapsuleException(message: String) : Exception(message)

/**
 * What this phone keeps between launches. The recovery phrase is not here: after setup only the paper holds it.
 * The inbox private key is (it is an app content key derived from the phrase, see README "Keys").
 */
class Account(
    val relayUrl: String,
    val person: Person,
    val phone: VestaIdentity,
    inboxPrivateKey: ByteArray,
    /** My signed contact card, made by the recovery identity during setup or restore. */
    val card: String,
) {
    private val inboxBytes: ByteArray = inboxPrivateKey.copyOf()

    val inboxPrivateKey: ByteArray get() = inboxBytes.copyOf()

    val inboxPrivateKeyB64: String get() = Base64Url.encode(inboxBytes)

    override fun toString(): String = "Account(group=${person.groupId}, phone=${phone.clientId})"
}

interface AccountVault {
    fun load(): Account?

    fun save(account: Account)

    fun clear()
}

/** Schedules the "a capsule opens today" notification; the Android implementation uses WorkManager. */
interface Reminders {
    fun schedule(capsule: CapsuleView)

    fun cancelAll()

    object None : Reminders {
        override fun schedule(capsule: CapsuleView) = Unit

        override fun cancelAll() = Unit
    }
}

/**
 * A setup in progress: the recovery seed lives only here, in memory, until the user has written the phrase down and
 * confirmed three of its words. Then it is used once and wiped.
 */
class PendingSetup internal constructor(val name: String, paperSeed: ByteArray, val phone: VestaIdentity) {
    private val seed: ByteArray = paperSeed.copyOf()

    val words: List<String> = RecoveryPhrase.fromSeed(seed).split(" ")

    /** Three distinct word positions (0-based) the user must type back. */
    val quiz: List<Int> = words.indices.shuffled().take(3).sorted()

    internal fun seed(): ByteArray = seed.copyOf()

    internal fun wipe() = seed.fill(0)

    fun checks(answers: List<String>): Boolean =
        answers.size == quiz.size && quiz.zip(answers).all { (i: Int, answer: String) -> words[i] == answer.trim().lowercase() }
}

/** A capsule the user is about to send. [recipients] are contact group ids; I am added when [includeMe]. */
data class Draft(
    val title: String,
    val text: String,
    val openAt: Instant,
    val recipients: List<String>,
    val includeMe: Boolean,
    val threshold: Int,
)

data class CapsuleUiState(
    val me: Person? = null,
    val card: String? = null,
    val connection: ConnectionState = ConnectionState.DISCONNECTED,
    val contacts: List<Contact> = emptyList(),
    val capsules: List<CapsuleView> = emptyList(),
)
