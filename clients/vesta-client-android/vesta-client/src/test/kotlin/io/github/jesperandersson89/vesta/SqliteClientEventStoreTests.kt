package io.github.jesperandersson89.vesta

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SqliteClientEventStoreTests : ClientEventStoreContract() {
    override fun createStore(): ClientEventStore = SqliteClientEventStore(ApplicationProvider.getApplicationContext(), name = null)

    @Test
    fun open_versionOneDatabase_keepsItsEventsAndIgnoresTheirIdsFromThenOn() = runBlocking {
        val context: Context = ApplicationProvider.getApplicationContext()
        val file: java.io.File = context.getDatabasePath("version-one.db").also { it.parentFile?.mkdirs() }
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db: SQLiteDatabase ->
            db.execSQL(
                "CREATE TABLE events (channel_id TEXT NOT NULL, sequence INTEGER NOT NULL, received_at TEXT NOT NULL, " +
                    "event_json TEXT NOT NULL, PRIMARY KEY (channel_id, sequence))",
            )
            db.execSQL(
                "CREATE TABLE outbox (seq INTEGER PRIMARY KEY AUTOINCREMENT, event_id TEXT NOT NULL UNIQUE, " +
                    "event_json TEXT NOT NULL, created_at TEXT NOT NULL, status TEXT NOT NULL, rejection_code TEXT)",
            )
            // Version 1 could cache one event twice, under two sequences.
            for ((sequence: Int, id: String) in listOf(1 to "a", 2 to "b", 3 to "a")) {
                db.execSQL("INSERT INTO events VALUES ('a/b', ?, 't', ?)", arrayOf<Any>(sequence, Protocol.eventToJson(event(id)).toString()))
            }
            db.version = 1
        }

        SqliteClientEventStore(context, "version-one.db").use { store: SqliteClientEventStore ->
            store.storeEvent(SequencedEvent(event("b"), 4, "t"))
            store.storeEvent(SequencedEvent(event("c"), 5, "t"))
            assertEquals(listOf("a", "b", "a", "c"), store.getEvents("a/b", 0).map { it.event.id })
            assertEquals(emptyMap<String, List<TimelineSegment>>(), store.getTimelines())
            assertEquals(5L, store.getLatestSequence("a/b"))
            assertEquals(emptyList<SequencedEvent>(), store.getOwnEvents("a/b", 0, 100))
        }
    }

    private fun event(id: String): VestaEvent = VestaEvent(id, "a/b", "2026-01-02T03:04:05Z", "client", "t", JsonPrimitive(id))
}
