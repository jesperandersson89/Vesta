package io.github.jesperandersson89.vesta

/** Creates a device group with this connection's identity as founder; returns the new group id. Needs an identity. */
public suspend fun VestaConnection.createDeviceGroup(deviceName: String? = null): String {
    val identity: VestaIdentity = requireIdentity("createDeviceGroup")
    val groupId: String = DeviceGroups.generateGroupId()
    publish(DeviceGroups.buildAnnounce(identity, groupId, deviceName))
    return groupId
}

/** Vouches for another device as a member of [groupId]. Needs an identity. */
public suspend fun VestaConnection.linkDevice(groupId: String, targetPublicKey: ByteArray, reason: String? = null) {
    val identity: VestaIdentity = requireIdentity("linkDevice")
    publish(DeviceGroups.buildLink(identity, groupId, targetPublicKey, reason))
}

/** Announces this identity as joining an existing group. Needs an identity. */
public suspend fun VestaConnection.joinDeviceGroup(groupId: String, deviceName: String? = null) {
    val identity: VestaIdentity = requireIdentity("joinDeviceGroup")
    publish(DeviceGroups.buildAnnounce(identity, groupId, deviceName))
}

/** Removes a device from the group. Needs an identity. */
public suspend fun VestaConnection.unlinkDevice(groupId: String, targetPublicKey: ByteArray, reason: String? = null) {
    val identity: VestaIdentity = requireIdentity("unlinkDevice")
    publish(DeviceGroups.buildUnlink(identity, groupId, targetPublicKey, reason))
}

/**
 * Fetches the whole identity channel of [groupId] (every page), replays it and returns the current
 * membership. A one-shot snapshot: it does not subscribe. [timeoutMs] applies per page.
 */
public suspend fun VestaConnection.getDeviceGroupMembers(groupId: String, timeoutMs: Long = 10_000): DeviceGroup {
    val projection = DeviceGroupProjection(groupId)
    projection.applyBatch(fetchAll(DeviceGroups.deviceGroupChannel(groupId), pageTimeoutMs = timeoutMs))
    return projection.state
}

/**
 * Fetches the channel of [backup] (every page) and returns the identity from the first blob that decrypts
 * under its keys, or null when the relay holds no backup for that (app, username, password).
 */
public suspend fun VestaConnection.restoreIdentity(backup: RelayBackup, pageTimeoutMs: Long = 10_000): VestaIdentity? =
    backup.restore(fetchAll(backup.channelId, pageTimeoutMs = pageTimeoutMs).map { it.event })

/**
 * One call for "I lost every device": derives the backup keys from (app, [username], [password]), connects
 * with a throwaway identity, fetches the backup and returns the real identity, or null when there is no
 * matching backup (a wrong password looks like an unknown username). The derivation takes about a second of
 * CPU. Throws when no relay can be reached within [connectTimeoutMs].
 *
 * [connection] supplies the relay options (`appConfig`, `serverUrl`, `relays`, `socketFactory`); its channels,
 * identity and client id are replaced. [appId] defaults to `connection.appConfig.appId`.
 */
public suspend fun recoverIdentity(
    username: String,
    password: String,
    connection: VestaConnectionOptions,
    appId: String? = connection.appConfig?.appId,
    backupOptions: IdentityBackupOptions = IdentityBackupOptions(),
    connectTimeoutMs: Long = 15_000,
    pageTimeoutMs: Long = 10_000,
): VestaIdentity? {
    val resolvedAppId: String = appId ?: throw IllegalArgumentException("recoverIdentity needs an appId or connection.appConfig.")
    val backup: RelayBackup = RelayBackup.derive(resolvedAppId, username, password, backupOptions)
    val throwaway: VestaConnection = VestaConnection(
        connection.copy(channels = emptyList(), identity = VestaIdentity.generate(), clientId = null, autoReconnect = false),
    )
    try {
        val outcome: kotlinx.coroutines.CompletableDeferred<String?> = kotlinx.coroutines.CompletableDeferred()
        val removeConnected: () -> Unit = throwaway.onConnected { outcome.complete(null) }
        val removeDisconnected: () -> Unit = throwaway.onDisconnected { reason: String -> outcome.complete(reason) }
        try {
            throwaway.connect()
            val failure: String? = try {
                kotlinx.coroutines.withTimeout(connectTimeoutMs) { outcome.await() }
            } catch (_: kotlinx.coroutines.TimeoutCancellationException) {
                "Timed out connecting to the relay."
            }
            if (failure != null) throw VestaException("Could not connect to the relay: $failure")
        } finally {
            removeConnected()
            removeDisconnected()
        }
        return throwaway.restoreIdentity(backup, pageTimeoutMs)
    } finally {
        throwaway.dispose()
    }
}
