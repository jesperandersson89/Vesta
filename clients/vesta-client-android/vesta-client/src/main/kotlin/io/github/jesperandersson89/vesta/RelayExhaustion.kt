package io.github.jesperandersson89.vesta

/** A failed connection attempt against one relay candidate. */
public data class RelayAttempt(
    val relay: String,
    /** Short, human-readable failure reason. */
    val reason: String,
)

/** A relay outage the client cannot heal on its own: every candidate failed [passes] full passes. */
public data class RelaysExhaustedInfo(
    val attempts: List<RelayAttempt>,
    val passes: Int,
)
