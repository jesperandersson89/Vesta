package io.github.jesperandersson89.vesta

/** Non-persistent [ProjectionStore]: for tests and short-lived sessions. */
public class InMemoryProjectionStore : ProjectionStore {
    private val lock = Any()
    private val snapshots = HashMap<String, ProjectionCheckpoint>()

    override suspend fun save(channelId: String, projectionId: String, snapshot: ProjectionCheckpoint) {
        synchronized(lock) { snapshots[keyFor(channelId, projectionId)] = snapshot }
    }

    override suspend fun load(channelId: String, projectionId: String): ProjectionCheckpoint? =
        synchronized(lock) { snapshots[keyFor(channelId, projectionId)] }

    override suspend fun delete(channelId: String, projectionId: String) {
        synchronized(lock) { snapshots.remove(keyFor(channelId, projectionId)) }
    }

    private fun keyFor(channelId: String, projectionId: String): String = "$channelId\u0000$projectionId"
}
