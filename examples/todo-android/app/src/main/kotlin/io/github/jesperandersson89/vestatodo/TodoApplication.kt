package io.github.jesperandersson89.vestatodo

import android.app.Application
import io.github.jesperandersson89.vesta.SqliteClientEventStore
import io.github.jesperandersson89.vestatodo.data.TodoRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/** Owns the one [TodoRepository]; it outlives any activity so the connection survives rotation. */
class TodoApplication : Application() {
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val repository: TodoRepository by lazy {
        TodoRepository(
            scope = scope,
            vault = AndroidIdentityVault(this),
            // One database per account, so signing out can delete it and two accounts never share a cache.
            storeFactory = { clientId -> SqliteClientEventStore(this, "todo-$clientId.db") },
            discardStore = { clientId -> deleteDatabase("todo-$clientId.db") },
        )
    }
}
