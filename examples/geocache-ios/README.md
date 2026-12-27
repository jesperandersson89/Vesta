# Geocache (iOS)

A geocaching app in SwiftUI. Hide a container somewhere, and others find it on the map and sign its log.

It shows what the [Swift client](../../clients/vesta-client-swift/README.md) is good for: there is no signal in the forest, so hiding a cache and logging a find work without one and are sent later. There is no account, only a key in the Keychain and 24 words that bring it back on another phone.

## Run it

You need Xcode 16 or later. Start a relay from the root of the repository:

```
docker compose up
```

Then open `Geocache.xcodeproj` and run it on a simulator. Choose a place under *Features > Location* in the simulator's menu, because the app hides caches where you stand.

The relay is the developer's choice, so the app has no setting for it. Change the build setting `VESTA_RELAY_URL`, or pass it to `xcodebuild`. For a real phone it must be a `wss://` address:

```
xcodebuild -scheme Geocache VESTA_RELAY_URL=wss://relay.example.com/ws
```

## How a find is proven

A find has to show that someone held the container, without giving the code away to everyone else.

1. Hiding a cache makes a random code of 12 characters, which you write on a note in the container. The app turns the code into an Ed25519 key pair and publishes only the public key with the cache. A random salt, published too, makes sure that guessing a code only helps against one cache at a time.
2. Whoever finds the container types the code. Their app makes the same key pair and signs "this person found this cache" with it.
3. Every phone checks that signature against the cache's public key, and ignores a find without a valid one.

The code itself is never sent. A proof names the finder, so copying someone else's gives you nothing. Anyone who has the code can log a find from their sofa, though, so do not post it.

## The events

All caches are on the public channel `geocache/world`. The relay only stores events. The rules are in [CacheBook.swift](Geocache/CacheBook.swift), which gives the same result in whatever order they arrive.

| Type | Payload | Counts when |
| --- | --- | --- |
| `geocache.hide` | `name`, `hint`, `lat`, `lon`, `salt`, `findKey` | always; the event id becomes the cache's id |
| `geocache.find` | `cacheId`, `finder`, `note`, `proof` | the proof is valid; one per person |
| `geocache.archive` | `cacheId` | sent by whoever hid the cache |

"Sent by" relies on the relay checking signatures, so run it with `Protocol__RequireSignedEvents=true`.

## Privacy

The position of a cache is public, and so is the time of a find. The app only publishes a position when you hide a cache, never where you are otherwise.
