package io.github.jesperandersson89.timecapsule

import android.app.Application
import io.github.jesperandersson89.timecapsule.data.CapsuleRepository
import io.github.jesperandersson89.vesta.SqliteClientEventStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/** Owns the one [CapsuleRepository]; it outlives any activity so the connection survives rotation. */
class CapsuleApplication : Application() {
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val repository: CapsuleRepository by lazy {
        CapsuleRepository(
            scope = scope,
            vault = AndroidAccountVault(this),
            // Every capsule, share and contact this phone has seen is kept here too, so the relay is not the only copy.
            storeFactory = { clientId -> SqliteClientEventStore(this, "capsules-$clientId.db") },
            discardStore = { clientId -> deleteDatabase("capsules-$clientId.db") },
            reminders = WorkManagerReminders(this),
        )
    }
}
