package io.github.jesperandersson89.vesta

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

/**
 * A [ClientEventStore] backed by the platform SQLite: the event cache and the outbox survive process death,
 * so offline publishes are flushed on the next launch. All work runs on [Dispatchers.IO].
 *
 * @param name database file name inside the app's database directory; `null` keeps it in memory.
 */
public class SqliteClientEventStore(context: Context, name: String? = "vesta-client.db") : ClientEventStore, AutoCloseable {
    private val helper: Helper = Helper(context.applicationContext, name)

    private class Helper(context: Context, name: String?) : SQLiteOpenHelper(context, name, null, 2) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE events (channel_id TEXT NOT NULL, sequence INTEGER NOT NULL, received_at TEXT NOT NULL, " +
                    "event_json TEXT NOT NULL, PRIMARY KEY (channel_id, sequence))",
            )
            db.execSQL(
                "CREATE TABLE outbox (seq INTEGER PRIMARY KEY AUTOINCREMENT, event_id TEXT NOT NULL UNIQUE, " +
                    "event_json TEXT NOT NULL, created_at TEXT NOT NULL, status TEXT NOT NULL, rejection_code TEXT)",
            )
            addTimelines(db)
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            if (oldVersion >= 2) return
            addTimelines(db)
            db.rawQuery("SELECT channel_id, sequence, event_json FROM events", null).use { cursor: Cursor ->
                while (cursor.moveToNext()) {
                    val id: String = Protocol.eventFromJson(Json.parseToJsonElement(cursor.getString(2)).jsonObject).id
                    // An id cached twice under version 1 stays NULL the second time, which the index allows.
                    db.updateWithOnConflict(
                        "events", ContentValues().apply { put("event_id", id) }, "channel_id = ? AND sequence = ?",
                        arrayOf(cursor.getString(0), cursor.getLong(1).toString()), SQLiteDatabase.CONFLICT_IGNORE,
                    )
                }
            }
        }

        private fun addTimelines(db: SQLiteDatabase) {
            db.execSQL("ALTER TABLE events ADD COLUMN event_id TEXT")
            db.execSQL("CREATE UNIQUE INDEX idx_events_event_id ON events (event_id)")
            db.execSQL("CREATE TABLE timelines (channel_id TEXT NOT NULL PRIMARY KEY, segments TEXT NOT NULL)")
        }
    }

    override fun close() {
        helper.close()
    }

    override suspend fun storeEvent(sequenced: SequencedEvent): Unit = withContext(Dispatchers.IO) {
        insertEvent(helper.writableDatabase, sequenced)
    }

    override suspend fun storeEvents(events: List<SequencedEvent>): Unit = withContext(Dispatchers.IO) {
        val db: SQLiteDatabase = helper.writableDatabase
        db.beginTransaction()
        try {
            for (event: SequencedEvent in events) insertEvent(db, event)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun insertEvent(db: SQLiteDatabase, sequenced: SequencedEvent) {
        val values = ContentValues().apply {
            put("channel_id", sequenced.event.channelId)
            put("sequence", sequenced.sequence)
            put("event_id", sequenced.event.id)
            put("received_at", sequenced.receivedAt)
            put("event_json", Protocol.eventToJson(sequenced.event).toString())
        }
        db.insertWithOnConflict("events", null, values, SQLiteDatabase.CONFLICT_IGNORE)
    }

    override suspend fun getEvents(channelId: String, fromSequence: Long, limit: Int): List<SequencedEvent> =
        withContext(Dispatchers.IO) {
            val result = ArrayList<SequencedEvent>()
            helper.readableDatabase.query(
                "events", arrayOf("sequence", "received_at", "event_json"), "channel_id = ? AND sequence >= ?",
                arrayOf(channelId, fromSequence.toString()), null, null, "sequence ASC", limit.toString(),
            ).use { cursor: Cursor ->
                while (cursor.moveToNext()) {
                    result += SequencedEvent(
                        event = Protocol.eventFromJson(Json.parseToJsonElement(cursor.getString(2)).jsonObject),
                        sequence = cursor.getLong(0),
                        receivedAt = cursor.getString(1),
                    )
                }
            }
            result
        }

    override suspend fun getLatestSequence(channelId: String): Long = withContext(Dispatchers.IO) {
        helper.readableDatabase.rawQuery("SELECT MAX(sequence) FROM events WHERE channel_id = ?", arrayOf(channelId)).use { cursor: Cursor ->
            if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getLong(0) else 0L
        }
    }

    override suspend fun getChannelPositions(): Map<String, Long> = withContext(Dispatchers.IO) {
        val result = LinkedHashMap<String, Long>()
        helper.readableDatabase.rawQuery("SELECT channel_id, MAX(sequence) FROM events GROUP BY channel_id", null).use { cursor: Cursor ->
            while (cursor.moveToNext()) result[cursor.getString(0)] = cursor.getLong(1)
        }
        result
    }

    override suspend fun getTimelines(): Map<String, List<TimelineSegment>> = withContext(Dispatchers.IO) {
        val result = LinkedHashMap<String, List<TimelineSegment>>()
        helper.readableDatabase.rawQuery("SELECT channel_id, segments FROM timelines", null).use { cursor: Cursor ->
            while (cursor.moveToNext()) {
                result[cursor.getString(0)] = Json.parseToJsonElement(cursor.getString(1)).jsonArray.map {
                    val fields: JsonArray = it.jsonArray
                    TimelineSegment(fields[0].jsonPrimitive.content, fields[1].jsonPrimitive.long, fields[2].jsonPrimitive.long)
                }
            }
        }
        result
    }

    override suspend fun saveTimeline(channelId: String, segments: List<TimelineSegment>): Unit = withContext(Dispatchers.IO) {
        val encoded = JsonArray(
            segments.map { JsonArray(listOf(JsonPrimitive(it.epoch), JsonPrimitive(it.relayStart), JsonPrimitive(it.localStart))) },
        )
        val values = ContentValues().apply {
            put("channel_id", channelId)
            put("segments", encoded.toString())
        }
        helper.writableDatabase.insertWithOnConflict("timelines", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    override suspend fun enqueueOutbox(event: VestaEvent): Unit = withContext(Dispatchers.IO) {
        val values = ContentValues().apply {
            put("event_id", event.id)
            put("event_json", Protocol.eventToJson(event).toString())
            put("created_at", nowTimestamp())
            put("status", OutboxStatus.PENDING.name)
        }
        helper.writableDatabase.insertWithOnConflict("outbox", null, values, SQLiteDatabase.CONFLICT_IGNORE)
    }

    override suspend fun getPendingOutbox(): List<OutboxEntry> = withContext(Dispatchers.IO) {
        val result = ArrayList<OutboxEntry>()
        helper.readableDatabase.query(
            "outbox", arrayOf("event_json", "created_at", "status"), "status IN (?, ?)",
            arrayOf(OutboxStatus.PENDING.name, OutboxStatus.SENT.name), null, null, "seq ASC",
        ).use { cursor: Cursor ->
            while (cursor.moveToNext()) {
                result += OutboxEntry(
                    event = Protocol.eventFromJson(Json.parseToJsonElement(cursor.getString(0)).jsonObject),
                    createdAt = cursor.getString(1),
                    status = OutboxStatus.valueOf(cursor.getString(2)),
                )
            }
        }
        result
    }

    override suspend fun markOutboxSent(eventId: String): Unit = withContext(Dispatchers.IO) {
        val values = ContentValues().apply { put("status", OutboxStatus.SENT.name) }
        helper.writableDatabase.update("outbox", values, "event_id = ? AND status = ?", arrayOf(eventId, OutboxStatus.PENDING.name))
    }

    override suspend fun markOutboxConfirmed(eventId: String): Unit = withContext(Dispatchers.IO) {
        helper.writableDatabase.delete("outbox", "event_id = ?", arrayOf(eventId))
    }

    override suspend fun markOutboxRejected(eventId: String, code: String): Unit = withContext(Dispatchers.IO) {
        val values = ContentValues().apply {
            put("status", OutboxStatus.REJECTED.name)
            put("rejection_code", code)
        }
        helper.writableDatabase.update("outbox", values, "event_id = ?", arrayOf(eventId))
    }
}
