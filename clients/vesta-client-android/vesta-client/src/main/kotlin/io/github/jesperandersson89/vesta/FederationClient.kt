package io.github.jesperandersson89.vesta

import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Pulls signed [ServerDescriptor] records from a relay's public federation HTTP surface (`/federation/peers`
 * and `/federation/apps/{appId}`) so a client
 * whose relays are failing can discover other relays in the mesh.
 *
 * Every descriptor is verified two ways before being surfaced: its signature (the relay key authored it)
 * and its ownership (the advertised `ownerClientId` must equal the client id derived from the app's
 * compiled-in `ownerPublicKey`; a relay claiming the app under a different owner is dropped as a spoof).
 * Results are show-only: never auto-adopted. Network and parse failures yield an empty list.
 */
public class FederationClient(
    private val appConfig: VestaAppConfig,
    httpClient: OkHttpClient = OkHttpClient(),
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val http: OkHttpClient = httpClient.newBuilder().callTimeout(FETCH_TIMEOUT_MS, TimeUnit.MILLISECONDS).build()
    private val expectedOwnerClientId: String = Signing.deriveClientId(Base64Url.decode(appConfig.ownerPublicKey))

    /** Asks a reachable relay which relays (itself included) host this app. */
    public suspend fun discoverRelaysForApp(federationBaseUrl: String): List<DiscoveredRelay> {
        val url: HttpUrl = endpoint(federationBaseUrl, "apps", appConfig.appId) ?: return emptyList()
        val results: List<DiscoveredRelay> = fetchDescriptors(url)
            .filter { isAuthentic(it) && advertisesAppForOwner(it) }
            .map { toDiscoveredRelay(it, hostsRequestedApp = true) }
        return orderNewestFirst(results)
    }

    /** Browses every relay a reachable relay knows about. */
    public suspend fun listAllRelays(federationBaseUrl: String): List<DiscoveredRelay> {
        val url: HttpUrl = endpoint(federationBaseUrl, "peers") ?: return emptyList()
        val results: List<DiscoveredRelay> = fetchDescriptors(url)
            .filter { isAuthentic(it) }
            .map { toDiscoveredRelay(it, hostsRequestedApp = advertisesAppForOwner(it)) }
        return orderNewestFirst(results)
    }

    private fun endpoint(baseUrl: String, vararg segments: String): HttpUrl? {
        val builder: HttpUrl.Builder = baseUrl.toHttpUrlOrNull()?.newBuilder()?.encodedPath("/")?.query(null)?.fragment(null) ?: return null
        builder.addPathSegment("federation")
        for (segment: String in segments) builder.addPathSegment(segment)
        return builder.build()
    }

    private suspend fun fetchDescriptors(url: HttpUrl): List<ServerDescriptor> {
        return try {
            val request: Request = Request.Builder().url(url).get().build()
            val body: String = http.newCall(request).await().use { response ->
                if (!response.isSuccessful) return emptyList()
                response.body.string()
            }
            val array: JsonArray = Json.parseToJsonElement(body) as? JsonArray ?: return emptyList()
            array.mapNotNull { element: JsonElement -> ServerDescriptor.fromJson(element) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun isAuthentic(descriptor: ServerDescriptor): Boolean =
        !isDescriptorExpired(descriptor, now()) && verifyDescriptor(descriptor)

    private fun advertisesAppForOwner(descriptor: ServerDescriptor): Boolean =
        descriptor.apps.any { it.appId == appConfig.appId && it.ownerClientId == expectedOwnerClientId }

    private fun toDiscoveredRelay(descriptor: ServerDescriptor, hostsRequestedApp: Boolean): DiscoveredRelay = DiscoveredRelay(
        relayPublicKey = descriptor.relayPublicKey,
        urls = descriptor.urls,
        hostsRequestedApp = hostsRequestedApp,
        issuedAt = descriptor.issuedAt,
        acceptsUnregisteredApps = descriptor.acceptsUnregisteredApps,
    )

    private fun orderNewestFirst(relays: List<DiscoveredRelay>): List<DiscoveredRelay> =
        relays.sortedByDescending { issuedAtMillis(it.issuedAt) }

    private fun issuedAtMillis(issuedAt: String): Long = try {
        java.time.OffsetDateTime.parse(issuedAt).toInstant().toEpochMilli()
    } catch (_: RuntimeException) {
        Long.MIN_VALUE
    }

    public companion object {
        private const val FETCH_TIMEOUT_MS: Long = 10_000

        /**
         * Derives the HTTP(S) federation base URL from a relay's WebSocket URL: `ws` to `http`, `wss` to
         * `https`, with any path/query stripped. Null if [relayUrl] is not a ws/wss/http/https address.
         */
        public fun toFederationBaseUrl(relayUrl: String): String? {
            val parsed: ParsedRelayUrl = ParsedRelayUrl.parse(relayUrl) ?: return null
            val scheme: String = when (parsed.scheme) {
                "ws", "http" -> "http"
                "wss", "https" -> "https"
                else -> return null
            }
            return "$scheme://${parsed.hostAndPort}/"
        }
    }
}
