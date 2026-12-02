# timecapsule-android

Write a letter to your friends "to be opened on 2036-12-24". Nobody can open it before that date on their own: not
you, not the server, not one impatient friend. On the day, every recipient's app adds its piece of the key, and once
enough pieces have come together the letter opens on everyone's phone.

The app's promise is the project's promise: **it has to work in ten years**, after its developer, its server and maybe
its app store listing are gone. That is something a hosted app cannot honestly promise, and it is what Vesta is for.

Jetpack Compose on top of the published [`vesta-client`](../../clients/vesta-client-android/README.md) library
(`io.github.jesperandersson89:vesta-client`, see [`gradle/libs.versions.toml`](gradle/libs.versions.toml)); it needs
**0.5.0 or newer**, the first release with `Shamir` and `Sealing`. Design and rationale: PLANNING.md #35.

## Choose your relay (this is your decision as the developer)

As in [todo-android](../todo-android/README.md#choose-your-relay-this-is-your-decision-as-the-developer), the relay is
compiled in and users never see it:

```powershell
.\gradlew.bat :app:assembleRelease -PvestaRelay=wss://relay.example.com/ws
```

Debug builds default to `ws://10.0.2.2:5150/ws` (the emulator's route to `docker compose up` on your machine); a
release build without `-PvestaRelay` fails on purpose.

**Retention is the real enemy of this app.** A relay may delete old events: a self-hosted relay with the
`AppQuotaPruner` enabled deletes events older than the app's `retention_days`, and managed tiers commonly keep 30 to
365 days. A capsule on such a relay is gone long before it opens on the relay, and only the phones' own copies are
left. **Use a relay with no retention for the `timecapsule` app.** Every recipient's phone keeps the capsule and its
share locally, so a pruned relay does not lose a letter while those phones survive, but a new phone restored from a
recovery phrase can only find what the relay still has.

## Run it

```powershell
docker compose up --build        # in the repository root: ws://localhost:5150/ws, open mode, dev only
```

Then open this folder in Android Studio (JDK 17, Android SDK 36) and run `app` on an emulator, or
`.\gradlew.bat :app:assembleDebug`. Two emulators (or an emulator and a phone) on the same relay are enough to try the
whole story: add each other on the Friends tab, write a capsule "In 2 minutes (try it)", wait, open the app.

## How it works

### You are a recovery phrase, not an account

There is no username and no password. On first launch the app makes:

- a **phone key** (an Ed25519 identity that never leaves the phone), and
- a **recovery key**, shown once as **24 words** for you to write on paper. The app asks for three of them back,
  then forgets the words.

The recovery key founds your **device group** (`vesta/identity/{groupId}`, the SDK's device groups) and vouches for
the phone key; then it is deleted. It is effectively a *paper device*: still a member of your group, and the only one
that can vouch for a new phone. Typing the phrase on a new phone brings it back, links the new phone and unlinks every
other phone, which is how a lost or stolen phone stops counting.

Everything else is derived from the phrase, so the phrase alone recovers it:

| Derived | How |
| --- | --- |
| group id | `hex(HKDF-SHA256(seed, info = "vesta-timecapsule-group-v1"))`, first 16 bytes |
| inbox key (X25519) | `HKDF-SHA256(seed, info = "vesta-timecapsule-inbox-v1")` as the private key |
| recovery identity | the seed itself as an Ed25519 key (it signs your contact card) |

The phone stores its own key, the inbox private key and your card in a file encrypted with an Android Keystore key.

### Friends are cards

Your **card** (Friends tab: QR, share or copy) holds your name, group id, inbox public key and recovery public key,
signed by the recovery key. It is not a secret. A friend scans or pastes it; their app checks the signature, then
checks against your device group on the relay that the card's recovery key really founded that group ("Verified").
There is no directory and no usernames.

### Sealing a capsule

1. A random 32-byte **content key** encrypts the letter (AES-256-GCM).
2. The key is split with **Shamir's secret sharing** into one share per recipient; any *k* of the *n* recipients
   rebuild it, and *k* − 1 learn nothing. You choose *k*; it is at least 2 whenever there is more than one recipient,
   and you are a recipient by default (which keeps a copy and gives you one share, never more).
3. Each recipient gets an **envelope** (title, opening time, the recipient list, their share) **sealed** to their inbox
   key. The relay sees neither the date nor the title.
4. The capsule goes to `timecapsule/c/{capsuleId}` and a sealed "a capsule for you" note to each recipient's mailbox.

### Opening

The opening date is known when a capsule arrives, so the phone schedules its own reminder (WorkManager): no push
service. On or after the date, opening the app **releases** this phone's share: it is sealed again to every other
recipient's inbox key, never published in the clear, so the relay cannot collect shares. When a phone holds *k*
shares it rebuilds the content key and shows the letter, with "written on" taken from the relay's `receivedAt`, which
the author cannot backdate. Everyone sees who has released so far.

### Channels

| Channel | Visibility | Holds |
| --- | --- | --- |
| `vesta/identity/{groupId}` | public (SDK device groups) | founder, links, unlinks: who belongs to a person |
| `timecapsule/m/{groupId}` | open | sealed notes to that person: capsules for them, and their own saved contacts |
| `timecapsule/c/{capsuleId}` | broadcast (only the author writes) | the encrypted letter and one sealed envelope per recipient |
| `timecapsule/r/{capsuleId}` | open | released shares, each sealed to one other recipient |

Confidentiality comes from cryptography, not from the relay's access control: an ACL names phones, and a capsule must
stay readable for phones that do not exist yet and after its author is gone. So the trust rules are checked on the
phone, against device groups verified from a key you already trust (the founder key on a card or in an envelope):

- a capsule counts only when signed by a phone in the author's group;
- a released share counts only when signed by a phone in the group it claims to come from, and that group is a
  recipient;
- a contact in my mailbox counts only when one of my own phones saved it (the mailbox is open, my inbox key is not
  secret);
- "in the group" means at the time the relay received the event: what a replaced phone signed before the restore (the
  capsules it sent, the contacts it saved, the shares it released) still counts, anything it signs afterwards does not;
- an author's **name** is believed only from your own card or a friend's: anyone with your card can seal a capsule to
  you and call themselves "Mom", so a capsule from someone who is not in your friends says so.

Mailboxes are created as public channels at setup and release channels when a capsule is sent, so nobody who learns a
group id or capsule id can claim the channel first and lock it. A capsule for a single friend without yourself is
refused: with one share, that share is the key.

### What the relay still sees

Who writes to which mailbox and release channel, and when (the social graph), and sizes. Not names, titles, dates or
letters.

## The threat model: honest friends

Nobody can open a capsule **alone** before its date. *k* recipients who collude with a modified app can open it early;
the app says so ("your friends promise not to peek"). Phone clocks are trusted: setting yours forward releases only
*your* share early, which the model already allows. Rejected alternatives, with reasons, are in PLANNING.md #35 (drand
timelock, author-held release, time-lock puzzles).

Known costs, accepted for v1: a lost phone keeps the inbox key (rotating it would need every author to re-seal); there
is no forward secrecy; a capsule cannot be retracted yet.

## Lasting ten years

- The relay is not the only copy: every recipient's phone keeps capsules and shares in its local event store.
- The mailbox is the index a restored phone rebuilds everything from.
- [FORMAT.md](FORMAT.md) documents the format so a script can open a capsule without this app.

Not in this version (see PLANNING.md #35): adding a second phone by pairing (only restore-from-phrase), relay
independence with `VestaAppConfig` + owner-signed manifests, a `.vcapsule` export file, a reference opener script, an
offline "open together" by QR in one room, retraction, and photos.

## Tests

```powershell
.\gradlew.bat :app:testDebugUnitTest
```

`CapsuleBookTests` (13, JVM) cover the card, the key derivation, before/after the date, 1 share vs 2, forged capsule,
forged release, contact notes from strangers, forged group links, a phone replaced by restore (its earlier signatures
still count, later ones do not) and a stranger's capsule claiming a friend's name. `TimeCapsuleFlowTests`
runs the whole story against a real relay (three people, a 2-of-3 capsule, Bo and Anna, the author, both restore their
phones from their phrases before the date, everyone opens it) with an injected clock, skipped unless `VESTA_RELAY_URL` is set:

```powershell
$env:UseInMemoryStore = "true"; $env:ASPNETCORE_URLS = "http://127.0.0.1:5199"
$env:Protocol__RequireSignedEvents = "true"; $env:Protocol__RequireHelloProof = "true"
dotnet run --no-launch-profile --project src/VestaServer/VestaServer.csproj    # in the repo root, then:
$env:VESTA_RELAY_URL = "ws://127.0.0.1:5199/ws"; .\gradlew.bat :app:testDebugUnitTest
```
