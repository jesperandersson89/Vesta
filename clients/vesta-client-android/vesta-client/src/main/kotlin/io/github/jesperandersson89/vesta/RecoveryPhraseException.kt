package io.github.jesperandersson89.vesta

/** A recovery phrase is malformed or its checksum does not match. */
public class RecoveryPhraseException(message: String) : Exception(message)
