package io.github.jesperandersson89.vesta

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ProjectionTests {
    private class Counter : EventReducer<Int>() {
        private var n: Int = 0

        override val state: Int get() = synchronized(lock) { n }

        override fun reduce(event: VestaEvent) {
            n++
        }
    }

    private fun textLog(): AppendOnlyLog<String> = AppendOnlyLog { e: VestaEvent ->
        if (e.eventType == "msg") (e.payload as JsonObject)["text"]?.jsonPrimitive?.content else null
    }

    private fun textRegister(): LwwRegister<String> = LwwRegister { e: VestaEvent ->
        (e.payload as JsonObject)["text"]?.jsonPrimitive?.content
    }

    private fun scoreMap(): LwwMap<String, Int> = LwwMap { e: VestaEvent ->
        val payload: JsonObject = e.payload as JsonObject
        val key: String = payload.getValue("key").jsonPrimitive.content
        when (e.eventType) {
            "set" -> LwwMapUpdate.Set(key, payload.getValue("value").jsonPrimitive.content.toInt())
            "remove" -> LwwMapUpdate.Remove(key)
            else -> null
        }
    }

    private fun setScore(key: String, value: Int, timestamp: String, id: String): VestaEvent =
        testEvent("set", jsonObjectOf("key" to JsonPrimitive(key), "value" to JsonPrimitive(value)), timestamp, id)

    private fun removeScore(key: String, timestamp: String, id: String): VestaEvent =
        testEvent("remove", jsonObjectOf("key" to JsonPrimitive(key)), timestamp, id)

    // EventReducer base contract

    @Test
    fun apply_sequencedEvent_advancesLastSequence() {
        val r = Counter()
        r.apply(testSequenced(testEvent("x"), 5))
        assertEquals(1, r.state)
        assertEquals(5L, r.lastSequence)
    }

    @Test
    fun apply_outOfOrderSequence_doesNotRegressLastSequence() {
        val r = Counter()
        r.apply(testSequenced(testEvent("x", id = "a"), 5))
        r.apply(testSequenced(testEvent("x", id = "b"), 3))
        assertEquals(5L, r.lastSequence)
        assertEquals(2, r.state)
    }

    @Test
    fun applyLocal_event_doesNotAdvanceLastSequence() {
        val r = Counter()
        r.applyLocal(testEvent("x"))
        assertEquals(1, r.state)
        assertEquals(0L, r.lastSequence)
    }

    @Test
    fun applyBatch_events_appliesAllAndAdvancesLastSequence() {
        val r = Counter()
        r.applyBatch((1L..3L).map { i: Long -> testSequenced(testEvent("x", id = "e$i"), i) })
        assertEquals(3, r.state)
        assertEquals(3L, r.lastSequence)
    }

    // AppendOnlyLog

    @Test
    fun appendOnlyLog_events_appendsInOrder() {
        val log: AppendOnlyLog<String> = textLog()
        log.apply(testSequenced(testEvent("msg", textPayload("hello"), id = "1"), 1))
        log.apply(testSequenced(testEvent("msg", textPayload("world"), id = "2"), 2))
        assertEquals(listOf("hello", "world"), log.state)
        assertEquals(2, log.count)
        assertEquals(2L, log.lastSequence)
    }

    @Test
    fun appendOnlyLog_irrelevantEvents_areSkipped() {
        val log: AppendOnlyLog<String> = textLog()
        log.apply(testSequenced(testEvent("msg", textPayload("a"), id = "1"), 1))
        log.apply(testSequenced(testEvent("other", textPayload("b"), id = "2"), 2))
        log.apply(testSequenced(testEvent("msg", textPayload("c"), id = "3"), 3))
        assertEquals(listOf("a", "c"), log.state)
        assertEquals(3L, log.lastSequence)
    }

    @Test
    fun appendOnlyLog_localThenSequencedSameId_deduplicates() {
        val log: AppendOnlyLog<String> = textLog()
        val local: VestaEvent = testEvent("msg", textPayload("once"), id = "dup-id")
        log.applyLocal(local)
        log.apply(testSequenced(local, 1))
        assertEquals(listOf("once"), log.state)
        assertEquals(1L, log.lastSequence)
    }

    // LwwRegister

    @Test
    fun lwwRegister_newerTimestamp_wins() {
        val reg: LwwRegister<String> = textRegister()
        reg.apply(testSequenced(testEvent("set", textPayload("first"), "2026-01-01T00:00:00.000Z", "1"), 1))
        reg.apply(testSequenced(testEvent("set", textPayload("second"), "2026-01-01T00:00:10.000Z", "2"), 2))
        assertEquals("second", reg.state)
        assertEquals("2026-01-01T00:00:10.000Z", reg.lastModified)
    }

    @Test
    fun lwwRegister_olderTimestamp_isIgnored() {
        val reg: LwwRegister<String> = textRegister()
        reg.apply(testSequenced(testEvent("set", textPayload("newer"), "2026-01-01T00:00:10.000Z", "1"), 1))
        reg.apply(testSequenced(testEvent("set", textPayload("older"), "2026-01-01T00:00:00.000Z", "2"), 2))
        assertEquals("newer", reg.state)
    }

    @Test
    fun lwwRegister_equalTimestamp_keepsExistingValue() {
        val reg: LwwRegister<String> = textRegister()
        reg.apply(testSequenced(testEvent("set", textPayload("first"), id = "1"), 1))
        reg.apply(testSequenced(testEvent("set", textPayload("tie"), id = "2"), 2))
        assertEquals("first", reg.state)
    }

    @Test
    fun lwwRegister_noEvents_isEmpty() {
        val reg: LwwRegister<String> = LwwRegister { null }
        assertNull(reg.state)
        assertEquals("", reg.lastModified)
    }

    // LwwMap

    @Test
    fun lwwMap_setThenOverwrite_keepsLatest() {
        val m: LwwMap<String, Int> = scoreMap()
        m.apply(testSequenced(setScore("a", 1, "2026-01-01T00:00:00.000Z", "1"), 1))
        m.apply(testSequenced(setScore("a", 99, "2026-01-01T00:00:10.000Z", "2"), 2))
        assertEquals(99, m.state["a"])
    }

    @Test
    fun lwwMap_earlierSet_isIgnored() {
        val m: LwwMap<String, Int> = scoreMap()
        m.apply(testSequenced(setScore("a", 100, "2026-01-01T00:00:10.000Z", "1"), 1))
        m.apply(testSequenced(setScore("a", 1, "2026-01-01T00:00:00.000Z", "2"), 2))
        assertEquals(100, m.state["a"])
    }

    @Test
    fun lwwMap_remove_tombstonesKey() {
        val m: LwwMap<String, Int> = scoreMap()
        m.apply(testSequenced(setScore("a", 1, "2026-01-01T00:00:00.000Z", "1"), 1))
        m.apply(testSequenced(removeScore("a", "2026-01-01T00:00:01.000Z", "2"), 2))
        assertEquals(0, m.state.size)
        assertNull(m.tryGet("a"))
    }

    @Test
    fun lwwMap_staleSetAfterRemove_isIgnored() {
        val m: LwwMap<String, Int> = scoreMap()
        m.apply(testSequenced(removeScore("a", "2026-01-01T00:00:10.000Z", "1"), 1))
        m.apply(testSequenced(setScore("a", 1, "2026-01-01T00:00:00.000Z", "2"), 2))
        assertEquals(0, m.state.size)
    }

    @Test
    fun lwwMap_setAfterRemove_reanimatesKey() {
        val m: LwwMap<String, Int> = scoreMap()
        m.apply(testSequenced(setScore("a", 1, "2026-01-01T00:00:00.000Z", "1"), 1))
        m.apply(testSequenced(removeScore("a", "2026-01-01T00:00:01.000Z", "2"), 2))
        m.apply(testSequenced(setScore("a", 42, "2026-01-01T00:00:02.000Z", "3"), 3))
        assertEquals(42, m.state["a"])
    }

    @Test
    fun lwwMap_missingKey_tryGetReturnsNull() {
        assertNull(scoreMap().tryGet("missing"))
    }
}
