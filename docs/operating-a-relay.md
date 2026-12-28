# Operating a relay

> **Who is this for? Relay operators only, probably not you.**
>
> If you are **building an app** with Vesta, you do **not** deploy a relay. You install a client SDK and point it at a relay URL that *someone else operates*, for example an Atrium managed endpoint. While developing, you can run a throwaway local relay with `docker compose up` (see [Local development relay](#local-development-relay)); that is a dev tool, not a hosting recipe.
>
> This page is for the rare case where you are the **operator**: a company, community, or service that runs a relay *for other people's apps to connect to* and takes on uptime, backups, TLS, quotas, and abuse handling. If that isn't you, stop here and go to the [README](../README.md).

## The two roles

| Role | You do | You need |
| --- | --- | --- |
| **App developer** (almost everyone) | Build an app, give it an identity, connect to a relay URL | A client SDK (`VestaProtocol.Client`, `vesta-client`) and **a relay URL from an operator** |
| **Relay operator** (rare) | Run `VestaServer` for others to connect to | The `ghcr.io/<owner>/vesta-server` image and this page |

Connecting to a managed relay and to one you run yourself is the same act (a WebSocket URL plus your Ed25519 identity), so you can switch later without changing app code.

## Local development relay

The repo-root [docker-compose.yml](../docker-compose.yml) starts a relay plus PostgreSQL in **open mode** with throwaway credentials and no TLS:

```bash
docker compose up --build   # relay on ws://localhost:5150/ws
```

Do not expose this stack to a network you don't control.

## The relay image

Operators run the published image:

```bash
docker pull ghcr.io/<owner>/vesta-server:<version>
```

| Tag | Meaning |
| --- | --- |
| `X.Y.Z` | Immutable release, published from a `server-vX.Y.Z` git tag |
| `latest` | Newest stable release (never a pre-release). **Pin an explicit version in production.** |
| `sha-<short>` | A commit on `main` that changed the relay; for testing, not for production |

The image version is independent of the SDK package version (`vX.Y.Z` tags publish NuGet/npm/PyPI; `server-vX.Y.Z` tags publish the image). The image listens on port **8080** as a non-root user, is stateless, and keeps all data in PostgreSQL. It does not terminate TLS.

Build it yourself from the repository root:

```bash
docker build -f src/VestaServer/Dockerfile -t vesta-server .
```

## Minimum production configuration

All keys are ordinary ASP.NET Core configuration; in containers set them as environment variables with `__` for nesting. See [server-configuration.md](server-configuration.md) for every key.

| Variable | Why |
| --- | --- |
| `ConnectionStrings__Vesta` | PostgreSQL connection string. Migrations run at startup. Without it the relay refuses to start (set `UseInMemoryStore=true` only for throwaway dev). |
| `Admin__BootstrapPublicKeys__0` | Operator Ed25519 public key for the `/admin/*` API. Generate a pair with `dotnet run .github/scripts/new-relay-keypair.cs`. |
| `Protocol__RequireSignedEvents=true` | Reject unsigned events. |
| `Protocol__RequireAppRegistration=true` | Every channel namespace must belong to a registered app (or pin `Protocol__AllowedApps__0=...` for a closed relay). |
| `Protocol__AllowAppRegistration=false` | Only you create apps, through `POST /admin/apps`. Without it anyone who can reach the relay can claim a namespace, and it has no quotas until you set them. See [Closing registration](server-configuration.md#closing-registration). |
| `Discovery__SigningKey` | Only if `Discovery__Enabled=true`. Without it the relay generates a key under `/app/.vesta/`, which is lost when the container is replaced. |
| `EventCleanup__Enabled`, `AppQuotaPruner__Enabled`, `ChannelDeletionPruner__Enabled`, `AppDeletionPruner__Enabled` | Turn on the background sweeps you rely on. `AppQuotaPruner` also drives quota alerts and the usage history; `AppDeletionPruner` permanently purges apps an operator deleted (after `AppDeletionPruner__GracePeriod`, default 7 days). |
| `ForwardedHeaders__Enabled=true` | Only if the relay is reachable exclusively through your TLS-terminating proxy: lets the `/admin/auth/*` rate limit see real client IPs instead of the proxy's. |

The admin GUI is served at `/admin/` and the admin API under `/admin/*`; both carry bearer tokens, so expose them over HTTPS only (or keep them off the public internet entirely).

## Deploying

Bring your own platform. The requirements are: run the container, provide PostgreSQL 16+, terminate TLS in front of it, and **forward WebSocket upgrades** on `/ws`. Do not scale beyond one instance yet, because rate-limit buckets and admin tokens are in-process.

### TLS

The relay speaks plain HTTP/WebSocket on 8080 and never holds a certificate. Put it behind something that does, such as Caddy or nginx with Let's Encrypt, a cloud platform's ingress (App Service, Fly, Cloud Run) or a CDN. Then hand app developers the resulting **`wss://`** URL. This is not optional for real users:

- Mobile apps require it. iOS (App Transport Security) and Android (cleartext traffic blocked since API 28) refuse plain `ws://` to public hosts. A relay that only offers `ws://` cannot be used from a phone.
- TLS protects the connection, **not the stored data**. Payloads on ordinary channels are stored as sent and are readable by you, the operator. [Encrypted channels](encryption.md) are the exception: the relay stores ciphertext only. Tell developers not to put secrets in events on ordinary channels.

Health endpoints for orchestrators:

- `GET /health` reports liveness (the process is up).
- `GET /health/ready` reports readiness (storage reachable).

## Upgrading

Pin the new `X.Y.Z`, restart. Schema migrations are applied automatically at startup and are forward-only, so back up PostgreSQL first.

## Restoring from a backup

A restored database is behind the clients that kept talking to the relay after the backup was taken, and it will hand out sequence numbers they have already seen. Give it a new epoch before starting the relay on it, so that every client catches up from the start instead of skipping events:

```sql
DELETE FROM relay_metadata WHERE key = 'epoch';
```

The relay creates a new one at startup. Without this step the relay still notices a client that is ahead of it, but not one that reconnects after the relay has caught up with the old numbers. An empty database gets its own epoch, and moving a database to another host or URL needs nothing: the epoch moves with it. See [protocol.md](protocol.md#positions-and-relay-epochs).
