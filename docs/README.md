# Vesta Documentation

Reference docs for the Vesta protocol, SDK, and server. For the reasoning behind the design, read [design.md](design.md). For build and release notes, see [CONTRIBUTING.md](../CONTRIBUTING.md). For quick-start instructions, and for **who Vesta is for and what it is (not) a good fit for**, see the top-level [README.md](../README.md#who-vesta-is-for).

## Contents

| Doc                                                | Audience         | What it covers                                                                                |
| -------------------------------------------------- | ---------------- | --------------------------------------------------------------------------------------------- |
| [design.md](design.md)                             | Everyone         | Why Vesta is shaped the way it is: principles, protocol decisions, and what is left out        |
| [patterns.md](patterns.md)                         | App developers   | **Start here.** Which recipe fits which kind of app; one trusted writer (announcements, confirmations); durable state vs live signals; what the relay never validates; what happens if you stop maintaining the app |
| [events.md](events.md)                             | App developers   | The `VestaEvent` shape, signing, `metadata`, `replace`, `volatile`, TTL/ephemeral events      |
| [projections.md](projections.md)                   | App developers   | SDK conflict-resolution primitives (`EventReducer`, `AppendOnlyLog`, `LwwRegister`, `LwwMap`) |
| [identity.md](identity.md)                         | App developers   | Keys, backup and recovery: encrypted export, 24-word recovery phrase, relay-stored backup, pairing a second device, username/password accounts |
| [encryption.md](encryption.md)                     | App developers   | End-to-end encrypted channels: the admin/member key handshake, rotation and removal, what the relay can and cannot see |
| [protocol.md](protocol.md)                         | SDK implementers | Wire-level message types and the connection lifecycle                                         |
| [relay-recovery.md](relay-recovery.md)             | App devs, SDK implementers | What the user sees when every relay is down: the headless recovery session, peer cache, trust rules |
| [operating-a-relay.md](operating-a-relay.md)       | Relay operators only | Running the relay image for *other people's* apps. Not needed to build an app                 |
| [server-configuration.md](server-configuration.md) | Relay operators only | Environment variables, storage backends, ACL modes, background services                       |

## Status

These docs are a work in progress. The protocol itself is stable enough to build against; sections marked **draft** may still shift. When something here disagrees with the code, the code wins, so please open an issue or send a fix.
