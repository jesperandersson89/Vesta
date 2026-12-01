package io.github.jesperandersson89.vesta

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

/**
 * A [ClientEventStore] backed by the platform SQLite: the event cache and the outbox survive process death,
 * so offline publishes are flushed on the next launch. All work runs on [Dispatchers.IO].
 *
 * @param name database file name inside the app's database directory; `null` keeps it in memory.
 */
public class SqliteClientEventStore(context: Context, name: String? = "vesta-client.db") : ClientEventStore, AutoCloseable {
    private val helper: Helper = Helper(context.applicationContext, name)

    private class Helper(context: Context, name: String?) : SQLiteOpenHelper(context, name, null, 1) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE events (channel_id TEXT NOT NULL, sequence INTEGER NOT NULL, received_at TEXT NOT NULL, " +
                    "event_json TEXT NOT NULL, PRIMARY KEY (channel_id, sequence))",
            )
            db.execSQL(
                "CREATE TABLE outbox (seq INTEGER PRIMARY KEY AUTOINCREMENT, event_id TEXT NOT NULL UNIQUE, " +
                    "event_json TEXT NOT NULL, created_at TEXT NOT NULL, status TEXT NOT NULL, rejection_code TEXT)",
            )
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {}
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
