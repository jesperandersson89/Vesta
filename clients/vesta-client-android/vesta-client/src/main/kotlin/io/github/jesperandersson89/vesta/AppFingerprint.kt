package io.github.jesperandersson89.vesta

import java.security.MessageDigest

/**
 * Names an app independently of where it is hosted: `base64url(sha256("vesta-app-v1\n{appId}\n{ownerClientId}"))[:22]`,
 * matches C# `AppFingerprint.Compute`. It is public and proves nothing; it keeps clients off a relay that hosts a
 * different app under the same name.
 */
public fun computeAppFingerprint(appId: String, ownerClientId: String): String {
    val digest: ByteArray = MessageDigest.getInstance("SHA-256").digest("vesta-app-v1\n$appId\n$ownerClientId".toByteArray())
    return Base64Url.encode(digest).take(22)
}
