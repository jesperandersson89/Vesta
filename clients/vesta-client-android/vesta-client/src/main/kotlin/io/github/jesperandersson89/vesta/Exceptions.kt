package io.github.jesperandersson89.vesta

/** Base type of the errors the SDK throws for protocol and usage problems. */
public open class VestaException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/** An operation needed an open, welcomed connection (and no local store could queue it). */
public class VestaNotConnectedException(message: String = "Not connected") : VestaException(message)

/** The relay answered a request with an `ERROR` message. */
public class VestaRelayException(public val error: ErrorMessage) : VestaException("${error.code}: ${error.message}")
