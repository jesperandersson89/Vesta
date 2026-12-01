package io.github.jesperandersson89.vesta

/**
 * Creates an end-to-end encrypted (private) channel with this identity as admin, waits for the relay to
 * confirm it, generates the first epoch key and returns the channel ready to publish. Add members with
 * [VestaConnection.grantAccess] (or [EncryptedChannelOptions.members]); they receive keys when they open the
 * channel. Needs an identity and a relay that advertises [RelayFeatures.ENCRYPTED_CHANNELS]. Throws
 * [VestaRelayException] when the relay refuses (for example `CHANNEL_EXISTS`) and
 * [kotlinx.coroutines.TimeoutCancellationException] when no answer arrives within
 * [EncryptedChannelOptions.createTimeoutMs].
 */
public suspend fun VestaConnection.createEncryptedChannel(
    channelId: String,
    options: EncryptedChannelOptions = EncryptedChannelOptions(),
): EncryptedChannel {
    val identity: VestaIdentity = requireIdentity("createEncryptedChannel")
    val adminOptions: EncryptedChannelOptions = options.copy(isAdmin = true)
    awaitControlAck(channelId, options.createTimeoutMs) {
        createChannel(channelId, ChannelVisibility.PRIVATE, options.members, encrypted = true)
    }
    val channel = EncryptedChannel(this, identity, channelId, adminOptions)
    try {
        channel.createInitialKey()
        channel.initialize()
    } catch (error: Throwable) {
        channel.close()
        throw error
    }
    return channel
}

/**
 * Opens an existing encrypted channel. A member passes the admin public keys it trusts in
 * [EncryptedChannelOptions.adminPublicKeys]; it subscribes, publishes a key request if it holds no key yet, and
 * starts decrypting once an admin answers ([EncryptedChannel.waitForKey]). An admin re-opening its channel sets
 * [EncryptedChannelOptions.isAdmin] and brings the same key store. Needs an identity.
 */
public suspend fun VestaConnection.openEncryptedChannel(channelId: String, options: EncryptedChannelOptions): EncryptedChannel {
    val identity: VestaIdentity = requireIdentity("openEncryptedChannel")
    val channel = EncryptedChannel(this, identity, channelId, options)
    try {
        channel.initialize()
    } catch (error: Throwable) {
        channel.close()
        throw error
    }
    return channel
}
