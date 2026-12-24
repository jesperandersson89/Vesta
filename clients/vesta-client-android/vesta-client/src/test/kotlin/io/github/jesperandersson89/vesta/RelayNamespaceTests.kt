package io.github.jesperandersson89.vesta

import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RelayNamespaceTests {
    private val tempDirs: MutableList<File> = mutableListOf()

    private fun tempDir(): File = Files.createTempDirectory("vesta-relay-stores-").toFile().also { tempDirs.add(it) }

    @After
    fun cleanUp() {
        tempDirs.forEach { it.deleteRecursively() }
    }

    @Test
    fun parseRelayOverride_objectForm_readsAllFields() {
        val parsed: RelayOverride? = parseRelayOverride("""{"relay":"wss://a/ws","appId":"chess-2","registerApp":true}""")

        assertEquals(RelayOverride("wss://a/ws", "chess-2", true), parsed)
    }

    @Test
    fun parseRelayOverride_legacyPlainUrlAndUrlObject_areAccepted() {
        assertEquals(RelayOverride("wss://a/ws"), parseRelayOverride("wss://a/ws\n"))
        assertEquals(RelayOverride("wss://a/ws", null, false), parseRelayOverride("""{"url":"wss://a/ws"}"""))
    }

    @Test
    fun parseRelayOverride_emptyAndMalformedInput_returnsNull() {
        assertNull(parseRelayOverride(null))
        assertNull(parseRelayOverride(""))
        assertNull(parseRelayOverride("{ not json"))
        assertNull(parseRelayOverride("""{"appId":"x"}"""))
        assertNull(parseRelayOverride("""{"relay":""}"""))
    }

    @Test
    fun remapChannel_namespaceSegment_isRewrittenOnly() {
        assertEquals("chess-2/room", remapChannel("chess/room", "chess", "chess-2"))
        assertEquals("chess-2/a/b", remapChannel("chess/a/b", "chess", "chess-2"))
        assertEquals("chess-2", remapChannel("chess", "chess", "chess-2"))
        assertEquals("chessboard/room", remapChannel("chessboard/room", "chess", "chess-2"))
    }

    @Test
    fun remapChannel_protocolChannelsAndIdenticalOrMissingNamespaces_areLeftAlone() {
        assertEquals("vesta/relay-manifest", remapChannel("vesta/relay-manifest", "vesta", "x"))
        assertEquals("chess/room", remapChannel("chess/room", "chess", "chess"))
        assertEquals("chess/room", remapChannel("chess/room", null, "x"))
        assertEquals("chess/room", remapChannel("chess/room", "chess", null))
    }

    @Test
    fun isValidAppId_slugs_acceptedAndEverythingElseRejected() {
        assertTrue(isValidAppId("chess"))
        assertTrue(isValidAppId("chess-2"))
        assertTrue(isValidAppId("a"))
        assertTrue(isValidAppId("a".repeat(64)))
        assertFalse(isValidAppId("a".repeat(65)))
        assertFalse(isValidAppId("Not Valid!"))
        assertFalse(isValidAppId("-chess"))
        assertFalse(isValidAppId("vesta"))
        assertFalse(isValidAppId("chess-"))
        assertFalse(isValidAppId(""))
        assertFalse(isValidAppId(null))
    }

    @Test
    fun fileRelayOverrideStore_roundTripsAndClears() {
        val dir: File = tempDir()
        val store: FileRelayOverrideStore = FileRelayOverrideStore(dir, "chess")
        assertNull(store.getOverride())

        store.setOverride(RelayOverride("wss://a/ws", "chess-2", true))

        assertEquals(RelayOverride("wss://a/ws", "chess-2", true), FileRelayOverrideStore(dir, "chess").getOverride())
        store.clearOverride()
        assertNull(store.getOverride())
    }

    @Test
    fun fileRelayOverrideStore_corruptFile_readsAsNoOverride() {
        val dir: File = tempDir()
        File(dir, "chess.override.json").writeText("{ not json")

        assertNull(FileRelayOverrideStore(dir, "chess").getOverride())
    }

    @Test
    fun filePeerCacheStore_roundTripsPeersAndToleratesCorruptFile() {
        val dir: File = tempDir()
        val peer: DiscoveredRelay = DiscoveredRelay("key", listOf("wss://a.example/ws"), true, "2026-01-01T00:00:00Z", acceptsUnregisteredApps = false)
        FilePeerCacheStore(dir, "chess").save(listOf(peer))

        assertEquals(listOf(peer), FilePeerCacheStore(dir, "chess").load())

        File(dir, "corrupt.peers.json").writeText("{ not json")
        assertEquals(emptyList<DiscoveredRelay>(), FilePeerCacheStore(dir, "corrupt").load())
    }

    @Test
    fun filePeerCacheStore_save_keepsAtMost64PeersAndNoTempFilesRemain() {
        val dir: File = tempDir()
        val peers: List<DiscoveredRelay> =
            (1..70).map { DiscoveredRelay("k$it", listOf("wss://r$it.example/ws"), false, "2026-01-01T00:00:00Z") }

        FilePeerCacheStore(dir, "chess").save(peers)

        assertEquals(64, FilePeerCacheStore(dir, "chess").load().size)
        assertEquals(listOf("chess.peers.json"), dir.list()!!.toList())
    }

    @Test
    fun fileManifestStore_roundTripsAndCorruptFileReadsAsNull() {
        val dir: File = tempDir()
        val manifest: RelayManifest = signManifest(
            RelayManifest("chess", 1, "2026-01-01T00:00:00Z", listOf(RelayEndpoint("wss://a/ws", 0, "x"))),
            VestaIdentity.generate(),
        )
        FileManifestStore(dir, "chess").save(manifest)

        assertEquals(manifest, FileManifestStore(dir, "chess").getCached())

        File(dir, "bad.manifest.json").writeText("[1,2")
        assertNull(FileManifestStore(dir, "bad").getCached())
    }
}
