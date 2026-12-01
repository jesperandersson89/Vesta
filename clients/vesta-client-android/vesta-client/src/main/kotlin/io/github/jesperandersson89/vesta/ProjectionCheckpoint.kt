package io.github.jesperandersson89.vesta

/**
 * A captured snapshot of a projection's state at a specific relay-assigned [lastSequence]. [stateJson] is
 * owned by the reducer that produced it (the same shape the TypeScript and Python SDKs write).
 */
public data class ProjectionCheckpoint(
    val lastSequence: Long,
    val stateJson: String,
)
