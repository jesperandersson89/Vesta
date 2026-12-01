package io.github.jesperandersson89.vesta

import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SnapshotTests {
    @get:Rule
    val tmp: TemporaryFolder = TemporaryFolder()

    private fun evt(id: String, timestamp: String, type: String, payload: JsonElement): VestaEvent =
        testEvent(type, payload, timestamp, id, "test/snap")

    private fun seq(event: VestaEvent, sequence: Long): SequencedEvent = SequencedEvent(event, sequence, event.timestamp)

    private fun obj(vararg fields: Pair<String, JsonElement>): JsonObject = jsonObjectOf(*fields)

    private fun itemLog(): AppendOnlyLog<JsonElement> = AppendOnlyLog(SnapshotCodec.json) { e: VestaEvent ->
        if (e.eventType == "item-added") e.payload else null
    }

    private fun valueRegister(): LwwRegister<String> = LwwRegister(SnapshotCodec.string) { e: VestaEvent ->
        (e.payload as JsonObject)["value"]?.jsonPrimitive?.content
    }

    private fun intCodec(): SnapshotCodec<Int> = SnapshotCodec({ JsonPrimitive(it) }, { it.jsonPrimitive.content.toInt() })

    private fun keyValueMap(): LwwMap<String, Int> = LwwMap(SnapshotCodec.string, intCodec()) { e: VestaEvent ->
        val payload: JsonObject = e.payload as JsonObject
        val key: String = payload.getValue("key").jsonPrimitive.content
        when (e.eventType) {
            "set" -> LwwMapUpdate.Set(key, payload.getValue("value").jsonPrimitive.content.toInt())
            "remove" -> LwwMapUpdate.Remove(key)
            else -> null
        }
    }

    // EventReducer default

    @Test
    fun snapshot_reducerWithoutSupport_throwsSnapshotNotSupported() {
        val reducer = object : EventReducer<Any?>() {
            override val state: Any? get() = null

            override fun reduce(event: VestaEvent) {}
        }
        assertThrows(SnapshotNotSupportedException::class.java) { reducer.snapshot() }
        assertThrows(SnapshotNotSupportedException::class.java) { reducer.restore(ProjectionCheckpoint(1, "{}")) }
    }

    @Test
    fun snapshot_builtInReducerWithoutCodec_throwsSnapshotNotSupported() {
        val log: AppendOnlyLog<String> = AppendOnlyLog { it.id }
        assertThrows(SnapshotNotSupportedException::class.java) { log.snapshot() }
    }

    // AppendOnlyLog

    @Test
    fun appendOnlyLog_snapshotAndRestore_roundTripsItemsAndDedup() {
        val log: AppendOnlyLog<JsonElement> = itemLog()
        log.apply(seq(evt("id-1", "2026-01-01T00:00:00Z", "item-added", obj("title" to JsonPrimitive("a"))), 1))
        log.apply(seq(evt("id-2", "2026-01-01T00:00:01Z", "item-added", obj("title" to JsonPrimitive("b"))), 2))

        val snap: ProjectionCheckpoint = log.snapshot()
        assertEquals(2L, snap.lastSequence)

        val restored: AppendOnlyLog<JsonElement> = itemLog()
        restored.restore(snap)
        assertEquals(2L, restored.lastSequence)
        assertEquals(listOf<JsonElement>(obj("title" to JsonPrimitive("a")), obj("title" to JsonPrimitive("b"))), restored.state)

        restored.apply(seq(evt("id-1", "2026-01-01T00:00:00Z", "item-added", obj("title" to JsonPrimitive("a"))), 1))
        assertEquals(2, restored.state.size)
    }

    @Test
    fun appendOnlyLog_snapshot_usesTheSharedWireShape() {
        val log: AppendOnlyLog<JsonElement> = itemLog()
        log.apply(seq(evt("id-1", "2026-01-01T00:00:00Z", "item-added", JsonPrimitive("a")), 1))
        assertEquals("""{"items":["a"],"seenIds":["id-1"]}""", log.snapshot().stateJson)
    }

    // LwwRegister

    @Test
    fun lwwRegister_snapshotAndRestore_roundTripsValueAndTimestamp() {
        val reg: LwwRegister<String> = valueRegister()
        reg.apply(seq(evt("id-1", "2026-01-01T00:00:00Z", "set", obj("value" to JsonPrimitive("first"))), 1))
        reg.apply(seq(evt("id-2", "2026-01-01T00:00:05Z", "set", obj("value" to JsonPrimitive("second"))), 2))

        val restored: LwwRegister<String> = valueRegister()
        restored.restore(reg.snapshot())
        assertEquals("second", restored.state)
        assertEquals("2026-01-01T00:00:05Z", restored.lastModified)

        restored.apply(seq(evt("id-3", "2026-01-01T00:00:02Z", "set", obj("value" to JsonPrimitive("stale"))), 3))
        assertEquals("second", restored.state)
    }

    @Test
    fun lwwRegister_snapshotOfEmptyRegister_restoresEmpty() {
        val restored: LwwRegister<String> = valueRegister()
        restored.restore(valueRegister().snapshot())
        assertNull(restored.state)
        assertEquals("", restored.lastModified)
    }

    // LwwMap

    @Test
    fun lwwMap_snapshotAndRestore_preservesTombstones() {
        val map: LwwMap<String, Int> = keyValueMap()
        map.apply(seq(evt("id-1", "2026-01-01T00:00:00Z", "set", obj("key" to JsonPrimitive("a"), "value" to JsonPrimitive(1))), 1))
        map.apply(seq(evt("id-2", "2026-01-01T00:00:01Z", "set", obj("key" to JsonPrimitive("b"), "value" to JsonPrimitive(2))), 2))
        map.apply(seq(evt("id-3", "2026-01-01T00:00:02Z", "remove", obj("key" to JsonPrimitive("a"))), 3))

        val restored: LwwMap<String, Int> = keyValueMap()
        restored.restore(map.snapshot())

        assertEquals(mapOf("b" to 2), restored.state)
        assertEquals(3L, restored.lastSequence)

        restored.apply(seq(evt("id-4", "2026-01-01T00:00:00.500Z", "set", obj("key" to JsonPrimitive("a"), "value" to JsonPrimitive(99))), 4))
        assertNull(restored.tryGet("a"))
    }

    @Test
    fun lwwMap_snapshot_usesTheSharedWireShape() {
        val map: LwwMap<String, Int> = keyValueMap()
        map.apply(seq(evt("id-1", "2026-01-01T00:00:00Z", "set", obj("key" to JsonPrimitive("a"), "value" to JsonPrimitive(1))), 1))
        map.apply(seq(evt("id-2", "2026-01-01T00:00:01Z", "remove", obj("key" to JsonPrimitive("a"))), 2))
        map.apply(seq(evt("id-3", "2026-01-01T00:00:02Z", "set", obj("key" to JsonPrimitive("b"), "value" to JsonPrimitive(2))), 3))
        assertEquals(
            """[{"key":"a","timestamp":"2026-01-01T00:00:01Z","tombstoned":true},{"key":"b","value":2,"timestamp":"2026-01-01T00:00:02Z","tombstoned":false}]""",
            map.snapshot().stateJson,
        )
    }

    // ProjectionStore

    @Test
    fun inMemoryStore_saveLoadDeleteViaHelpers_roundTrips() = runBlocking {
        val store: ProjectionStore = InMemoryProjectionStore()
        val reg: LwwRegister<String> = valueRegister()
        reg.apply(seq(evt("id-1", "2026-01-01T00:00:00Z", "set", obj("value" to JsonPrimitive("hello"))), 7))

        store.saveProjection("chan-1", "greeting", reg)

        val fresh: LwwRegister<String> = valueRegister()
        assertTrue(store.restoreProjection("chan-1", "greeting", fresh))
        assertEquals("hello", fresh.state)
        assertEquals(7L, fresh.lastSequence)

        store.delete("chan-1", "greeting")
        assertNull(store.load("chan-1", "greeting"))
        assertFalse(store.restoreProjection("chan-1", "greeting", valueRegister()))
    }

    @Test
    fun inMemoryStore_distinctKeys_doNotCollide() = runBlocking {
        val store: ProjectionStore = InMemoryProjectionStore()
        store.save("chan-1", "proj-a", ProjectionCheckpoint(1, "{}"))
        store.save("chan-1", "proj-b", ProjectionCheckpoint(2, "{}"))
        store.save("chan-2", "proj-a", ProjectionCheckpoint(3, "{}"))

        assertEquals(1L, store.load("chan-1", "proj-a")?.lastSequence)
        assertEquals(2L, store.load("chan-1", "proj-b")?.lastSequence)
        assertEquals(3L, store.load("chan-2", "proj-a")?.lastSequence)
    }

    @Test
    fun fileStore_saveLoadDelete_roundTripsAcrossInstances() = runBlocking {
        val dir: File = File(tmp.root, "snapshots")
        val reg: LwwRegister<String> = valueRegister()
        reg.apply(seq(evt("id-1", "2026-01-01T00:00:00Z", "set", obj("value" to JsonPrimitive("häll\"o"))), 7))
        FileProjectionStore(dir).saveProjection("app/chan", "greeting", reg)

        val fresh: LwwRegister<String> = valueRegister()
        assertTrue(FileProjectionStore(dir).restoreProjection("app/chan", "greeting", fresh))
        assertEquals("häll\"o", fresh.state)
        assertEquals(7L, fresh.lastSequence)

        FileProjectionStore(dir).delete("app/chan", "greeting")
        assertNull(FileProjectionStore(dir).load("app/chan", "greeting"))
    }

    @Test
    fun fileStore_save_overwritesAndLeavesNoTempFiles() = runBlocking {
        val dir: File = File(tmp.root, "snapshots")
        val store = FileProjectionStore(dir)
        store.save("c", "p", ProjectionCheckpoint(1, "{}"))
        store.save("c", "p", ProjectionCheckpoint(2, "[1]"))

        assertEquals(ProjectionCheckpoint(2, "[1]"), store.load("c", "p"))
        assertEquals(1, dir.listFiles()?.size)
        assertTrue(dir.listFiles()!!.none { it.name.endsWith(".tmp") })
    }

    @Test
    fun fileStore_distinctKeys_doNotCollide() = runBlocking {
        val store = FileProjectionStore(File(tmp.root, "snapshots"))
        store.save("chan-1", "proj-a", ProjectionCheckpoint(1, "{}"))
        store.save("chan-1", "proj-b", ProjectionCheckpoint(2, "{}"))
        store.save("chan-2", "proj-a", ProjectionCheckpoint(3, "{}"))
        store.save("chan-1/proj", "a", ProjectionCheckpoint(4, "{}"))

        assertEquals(1L, store.load("chan-1", "proj-a")?.lastSequence)
        assertEquals(2L, store.load("chan-1", "proj-b")?.lastSequence)
        assertEquals(3L, store.load("chan-2", "proj-a")?.lastSequence)
        assertEquals(4L, store.load("chan-1/proj", "a")?.lastSequence)
    }

    @Test
    fun fileStore_missingOrCorruptSnapshot_loadsAsNull() = runBlocking {
        val dir: File = File(tmp.root, "snapshots")
        val store = FileProjectionStore(dir)
        assertNull(store.load("c", "p"))

        store.save("c", "p", ProjectionCheckpoint(1, "{}"))
        val file: File = dir.listFiles()!!.single()
        assertNotNull(store.load("c", "p"))
        file.writeText("{ not json")
        assertNull(store.load("c", "p"))
    }

    @Test
    fun fileStore_deleteMissing_isNoOp() = runBlocking {
        FileProjectionStore(File(tmp.root, "never-created")).delete("c", "p")
    }
}
