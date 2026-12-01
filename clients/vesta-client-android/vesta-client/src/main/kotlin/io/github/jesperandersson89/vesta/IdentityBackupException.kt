package io.github.jesperandersson89.vesta

/** A backup cannot be opened or made: wrong password, corrupted or unsupported blob, or an out-of-range Argon2id cost. */
public class IdentityBackupException(message: String) : Exception(message)
