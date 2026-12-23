package io.github.jesperandersson89.vesta

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SqliteClientEventStoreTests : ClientEventStoreContract() {
    override fun createStore(): ClientEventStore = SqliteClientEventStore(ApplicationProvider.getApplicationContext(), name = null)

    @Test
    fun open_databaseFromAnOlderSdk_failsAndLeavesItIntact() {
        val context: Context = ApplicationProvider.getApplicationContext()
        val file: java.io.File = context.getDatabasePath("older.db").also { it.parentFile?.mkdirs() }
        SQLiteDatabase.openOrCreateDatabase(file, null).use { it.version = 1 }

        SqliteClientEventStore(context, "older.db").use { store: SqliteClientEventStore ->
            val error: VestaException = assertThrows(VestaException::class.java) { runBlocking { store.getTimelines() } }
            assertTrue(error.message.orEmpty().contains("deleteDatabase"))
        }
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use { assertEquals(1, it.version) }
    }
}
