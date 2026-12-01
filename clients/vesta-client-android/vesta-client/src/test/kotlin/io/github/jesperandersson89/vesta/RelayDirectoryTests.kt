package io.github.jesperandersson89.vesta

import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class RelayDirectoryTests {
    private val owner: VestaIdentity = VestaIdentity.generate()
    private val tempDirs: MutableList<File> = mutableListOf()

    private fun config(): VestaAppConfig =
        VestaAppConfig("chess", owner.publicKeyB64, listOf("wss://default.example/ws"))

    private fun manifest(
        version: Int,
        vararg urls: String,
        fallbacks: List<EscapeFallback> = emptyList(),
        signer: VestaIdentity = owner,
    ): RelayManifest = signManifest(
        RelayManifest(
            "chess",
            version,
            "2026-01-01T00:00:00Z",
            urls.mapIndexed { index: Int, url: String -> RelayEndpoint(url, index) },
            fallbacks,
        ),
        signer,
    )

    private fun tempDir(): File = Files.createTempDirectory("vesta-relays-").toFile().also { tempDirs.add(it) }

    @After
    fun cleanUp() {
        tempDirs.forEach { it.deleteRecursively() }
    }

    @Test
    fun resolveRelayCandidates_overrideManifestDefaults_ordersByPrecedenceAndDeduplicates() {
        val result: List<String> = resolveRelayCandidates(
            listOf("wss://default.example/ws"),
            "wss://override.example/ws",
            listOf("wss://m1.example/ws", "wss://default.example/ws"),
        )

        assertEquals(
            listOf("wss://override.example/ws", "wss://m1.example/ws", "wss://default.example/ws"),
            result,
        )
    }

    @Test
    fun resolveRelayCandidates_nothingToResolve_throws() {
        assertThrows(IllegalStateException::class.java) { resolveRelayCandidates(emptyList()) }
    }

    @Test
    fun tryApplyManifest_newerAcceptedOlderAndEqualRejected() {
        val directory: RelayDirectory = RelayDirectory(config())

        assertTrue(directory.tryApplyManifest(manifest(3, "wss://m3.example/ws")))
        assertFalse(directory.tryApplyManifest(manifest(3, "wss://m3b.example/ws")))
        assertFalse(directory.tryApplyManifest(manifest(2, "wss://m2.example/ws")))
        assertEquals(3, directory.currentManifest?.version)
    }

    @Test
    fun tryApplyManifest_signedByAnotherKey_isRejected() {
        val directory: RelayDirectory = RelayDirectory(config())

        assertFalse(directory.tryApplyManifest(manifest(1, "wss://evil.example/ws", signer = VestaIdentity.generate())))
        assertNull(directory.currentManifest)
    }

    @Test
    fun tryApplyManifest_otherAppId_isRejected() {
        val directory: RelayDirectory = RelayDirectory(config())
        val other: RelayManifest = signManifest(
            RelayManifest("checkers", 1, "2026-01-01T00:00:00Z", listOf(RelayEndpoint("wss://x/ws", 0))),
            owner,
        )

        assertFalse(directory.tryApplyManifest(other))
    }

    @Test
    fun resolveCandidates_manifestApplied_putsManifestRelaysAboveDefaults() {
        val directory: RelayDirectory = RelayDirectory(config())

        directory.tryApplyManifest(manifest(1, "wss://m1.example/ws", "wss://m2.example/ws"))

        assertEquals(
            listOf("wss://m1.example/ws", "wss://m2.example/ws", "wss://default.example/ws"),
            directory.resolveCandidates(),
        )
    }

    @Test
    fun resolveCandidates_escapeFallback_onlyOnceValidFromHasPassed() {
        val fallback: EscapeFallback = EscapeFallback("wss://escape.example/ws", "2026-06-01T00:00:00Z")
        val before: Long = java.time.Instant.parse("2026-05-31T23:59:59Z").toEpochMilli()
        val after: Long = java.time.Instant.parse("2026-06-01T00:00:00Z").toEpochMilli()
        val early: RelayDirectory = RelayDirectory(config(), now = { before })
        val late: RelayDirectory = RelayDirectory(config(), now = { after })
        val signed: RelayManifest = manifest(1, "wss://m1.example/ws", fallbacks = listOf(fallback))

        early.tryApplyManifest(signed)
        late.tryApplyManifest(signed)

        assertEquals(listOf("wss://m1.example/ws", "wss://default.example/ws"), early.resolveCandidates())
        assertEquals(
            listOf("wss://m1.example/ws", "wss://escape.example/ws", "wss://default.example/ws"),
            late.resolveCandidates(),
        )
    }

    @Test
    fun resolveCandidates_manifestRelays_areSortedByPriority() {
        val directory: RelayDirectory = RelayDirectory(config())
        val unsorted: RelayManifest = signManifest(
            RelayManifest(
                "chess", 1, "2026-01-01T00:00:00Z",
                listOf(RelayEndpoint("wss://low.example/ws", 5), RelayEndpoint("wss://high.example/ws", 1)),
            ),
            owner,
        )

        directory.tryApplyManifest(unsorted)

        assertEquals(
            listOf("wss://high.example/ws", "wss://low.example/ws", "wss://default.example/ws"),
            directory.resolveCandidates(),
        )
    }

    @Test
    fun constructor_cachedManifest_isRestoredOnlyWhenItVerifies() {
        val good: InMemoryManifestStore = InMemoryManifestStore().also { it.save(manifest(4, "wss://cached.example/ws")) }
        val forged: InMemoryManifestStore =
            InMemoryManifestStore().also { it.save(manifest(9, "wss://evil.example/ws", signer = VestaIdentity.generate())) }
        val tampered: InMemoryManifestStore = InMemoryManifestStore().also {
            it.save(manifest(4, "wss://cached.example/ws").copy(version = 50))
        }

        assertEquals(4, RelayDirectory(config(), manifestStore = good).currentManifest?.version)
        assertNull(RelayDirectory(config(), manifestStore = forged).currentManifest)
        assertNull(RelayDirectory(config(), manifestStore = tampered).currentManifest)
    }

    @Test
    fun tryApplyManifest_accepted_isSavedToTheManifestStore() {
        val store: InMemoryManifestStore = InMemoryManifestStore()
        val directory: RelayDirectory = RelayDirectory(config(), manifestStore = store)

        directory.tryApplyManifest(manifest(2, "wss://m.example/ws"))

        assertEquals(2, store.getCached()?.version)
    }

    @Test
    fun setUserOverride_persisted_winsOverManifestAndDefaults() {
        val store: InMemoryRelayOverrideStore = InMemoryRelayOverrideStore()
        val directory: RelayDirectory = RelayDirectory(config(), store)
        directory.tryApplyManifest(manifest(1, "wss://m1.example/ws"))

        directory.setUserOverride(RelayOverride("wss://mine.example/ws", "chess-2", true))

        assertEquals(RelayOverride("wss://mine.example/ws", "chess-2", true), store.getOverride())
        assertEquals(store.getOverride(), directory.activeOverride)
        assertEquals("wss://mine.example/ws", directory.resolveCandidates().first())
    }

    @Test
    fun setUserOverride_persistWithoutStore_throws() {
        val directory: RelayDirectory = RelayDirectory(config())

        assertThrows(IllegalStateException::class.java) { directory.setUserOverride(RelayOverride("wss://a/ws")) }
    }

    @Test
    fun setUserOverride_pending_isActiveButNotPersistedUntilCommitted() {
        val store: InMemoryRelayOverrideStore = InMemoryRelayOverrideStore()
        val directory: RelayDirectory = RelayDirectory(config(), store)
        val pending: RelayOverride = RelayOverride("wss://alt.example/ws", "chess-2")

        directory.setUserOverride(pending, persist = false)

        assertEquals(pending, directory.activeOverride)
        assertTrue(directory.hasPendingOverride)
        assertNull(store.getOverride())

        directory.commitPendingOverride()

        assertEquals(pending, store.getOverride())
        assertFalse(directory.hasPendingOverride)
    }

    @Test
    fun discardPendingOverride_pending_restoresPreviousPersistedOverride() {
        val store: InMemoryRelayOverrideStore = InMemoryRelayOverrideStore()
        val previous: RelayOverride = RelayOverride("wss://old.example/ws")
        store.setOverride(previous)
        val directory: RelayDirectory = RelayDirectory(config(), store)

        directory.setUserOverride(RelayOverride("wss://alt.example/ws"), persist = false)
        directory.discardPendingOverride()

        assertEquals(previous, directory.activeOverride)
    }

    @Test
    fun commitPendingOverride_withoutStore_keepsTheChoiceInMemory() {
        val directory: RelayDirectory = RelayDirectory(config())
        val pending: RelayOverride = RelayOverride("wss://alt.example/ws")

        directory.setUserOverride(pending, persist = false)
        directory.commitPendingOverride()

        assertEquals(pending, directory.activeOverride)
    }

    @Test
    fun clearUserOverride_pendingAndPersisted_clearsBoth() {
        val store: InMemoryRelayOverrideStore = InMemoryRelayOverrideStore()
        store.setOverride(RelayOverride("wss://old.example/ws"))
        val directory: RelayDirectory = RelayDirectory(config(), store)
        directory.setUserOverride(RelayOverride("wss://alt.example/ws"), persist = false)

        directory.clearUserOverride()

        assertNull(directory.activeOverride)
        assertNull(store.getOverride())
    }

    @Test
    fun createDefault_withDirectory_persistsOverrideManifestAndPeersAcrossInstances() {
        val dir: File = tempDir()
        val first: RelayDirectory = RelayDirectory.createDefault(config(), dir)
        first.setUserOverride(RelayOverride("wss://mine.example/ws", "chess-2", true))
        first.tryApplyManifest(manifest(7, "wss://m7.example/ws"))
        first.peerCache!!.save(listOf(DiscoveredRelay("k", listOf("wss://peer.example/ws"), true, "2026-01-01T00:00:00Z")))

        val second: RelayDirectory = RelayDirectory.createDefault(config(), dir)

        assertEquals(RelayOverride("wss://mine.example/ws", "chess-2", true), second.activeOverride)
        assertEquals(7, second.currentManifest?.version)
        assertEquals(listOf("wss://peer.example/ws"), second.peerCache!!.load().single().urls)
    }

    @Test
    fun createDefault_withoutDirectory_keepsStateInMemory() {
        val directory: RelayDirectory = RelayDirectory.createDefault(config(), null)

        directory.setUserOverride(RelayOverride("wss://mine.example/ws"))

        assertEquals("wss://mine.example/ws", directory.activeOverride?.relay)
        assertTrue(RelayDirectory.createDefault(config(), null).activeOverride == null)
    }

    @Test
    fun manifestChannel_directory_isDerivedFromAppId() {
        assertEquals("chess/vesta/relays", RelayDirectory(config()).manifestChannel)
    }
}
