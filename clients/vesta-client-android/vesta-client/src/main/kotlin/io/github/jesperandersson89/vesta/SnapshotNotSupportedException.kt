package io.github.jesperandersson89.vesta

/** Thrown by [EventReducer.snapshot] / [EventReducer.restore] when a reducer has not opted in to snapshotting. */
public class SnapshotNotSupportedException(reducerName: String) : UnsupportedOperationException(
    "Reducer $reducerName does not support snapshotting. Override snapshot() and restoreState() (or supply a SnapshotCodec) to opt in.",
)
