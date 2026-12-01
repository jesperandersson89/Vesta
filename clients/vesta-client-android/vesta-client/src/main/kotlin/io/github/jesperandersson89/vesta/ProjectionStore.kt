package io.github.jesperandersson89.vesta

/**
 * Persistent store for [ProjectionCheckpoint]s so projections can resume from the last known sequence on a
 * cold start instead of replaying a whole channel. Snapshots are keyed by `(channelId, projectionId)`: one
 * channel can have several projections (e.g. chat history and a presence map), each saved independently.
 */
public interface ProjectionStore {
    /** Saves (or overwrites) the snapshot for a channel + projection. */
    public suspend fun save(channelId: String, projectionId: String, snapshot: ProjectionCheckpoint)

    /** The saved snapshot for a channel + projection, or null if none exists. */
    public suspend fun load(channelId: String, projectionId: String): ProjectionCheckpoint?

    /** Deletes the snapshot for a channel + projection; a no-op if absent. */
    public suspend fun delete(channelId: String, projectionId: String)
}

/** Captures [reducer]'s current state and persists it. */
public suspend fun ProjectionStore.saveProjection(channelId: String, projectionId: String, reducer: EventReducer<*>) {
    save(channelId, projectionId, reducer.snapshot())
}

/** Loads the snapshot (if any) into [reducer]. Returns true if a snapshot was found. */
public suspend fun ProjectionStore.restoreProjection(channelId: String, projectionId: String, reducer: EventReducer<*>): Boolean {
    val snapshot: ProjectionCheckpoint = load(channelId, projectionId) ?: return false
    reducer.restore(snapshot)
    return true
}
