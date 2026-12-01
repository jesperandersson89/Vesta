package io.github.jesperandersson89.vesta

import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ChannelKeyStoreTests {
    private lateinit var directory: File

    @Before
    fun createDirectory() {
        directory = Files.createTempDirectory("vesta-keystore").toFile()
    }

    @After
    fun deleteDirectory() {
        directory.deleteRecursively()
    }

    private fun stores(): List<ChannelKeyStore> = listOf(InMemoryChannelKeyStore(), FileChannelKeyStore(File(directory, "nested")))

    @Test
    fun keys_SaveLoadOverwriteAndScopeByChannel_Work() = runBlocking {
        for (store: ChannelKeyStore in stores()) {
            val one: ChannelKey = ChannelCrypto.generateChannelKey(1)
            val two: ChannelKey = ChannelCrypto.generateChannelKey(2)
            store.saveKey("a/room", one)
            store.saveKey("a/room", two)
            store.saveKey("b/room", ChannelCrypto.generateChannelKey(1))

            val keys: List<ChannelKey> = store.loadKeys("a/room")
            assertEquals(listOf(1, 2), keys.map { it.epoch }.sorted())
            assertEquals(two, keys.single { it.epoch == 2 })

            val replaced: ChannelKey = ChannelCrypto.generateChannelKey(2)
            store.saveKey("a/room", replaced)
            assertEquals(replaced, store.loadKeys("a/room").single { it.epoch == 2 })
            assertTrue(store.loadKeys("never/opened").isEmpty())
        }
    }

    @Test
    fun members_SaveLoadRemove_Work() = runBlocking {
        for (store: ChannelKeyStore in stores()) {
            val key: ByteArray = ByteArray(32) { 7 }
            store.saveMember("a/room", "alice", key)
            store.saveMember("a/room", "bob", ByteArray(32))

            val members: Map<String, ByteArray> = store.loadMembers("a/room")
            assertEquals(2, members.size)
            assertArrayEquals(key, members["alice"])

            store.removeMember("a/room", "alice")
            assertEquals(setOf("bob"), store.loadMembers("a/room").keys)
            store.removeMember("a/room", "nobody")
            assertTrue(store.loadMembers("other/room").isEmpty())
        }
    }

    @Test
    fun fileStore_NewInstanceOnSameDirectory_SeesPersistedKeysAndMembers() = runBlocking {
        val first: FileChannelKeyStore = FileChannelKeyStore(directory)
        val saved: ChannelKey = ChannelCrypto.generateChannelKey(4)
        first.saveKey("a/room", saved)
        first.saveMember("a/room", "alice", ByteArray(32) { 9 })

        val second: FileChannelKeyStore = FileChannelKeyStore(directory)
        assertEquals(saved, second.loadKeys("a/room").single())
        assertArrayEquals(ByteArray(32) { 9 }, second.loadMembers("a/room").getValue("alice"))
        assertEquals(listOf("channel-keys.json"), directory.list()!!.toList())
    }

    @Test
    fun fileStore_CorruptFile_IsTreatedAsEmpty() = runBlocking {
        File(directory, "channel-keys.json").writeText("not json{")
        val store: FileChannelKeyStore = FileChannelKeyStore(directory)
        assertTrue(store.loadKeys("a/room").isEmpty())
        store.saveKey("a/room", ChannelCrypto.generateChannelKey(1))
        assertEquals(1, store.loadKeys("a/room").size)
    }
}
