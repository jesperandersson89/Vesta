package io.github.jesperandersson89.vesta

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class IdentityBackupTests {
    private val fast: IdentityBackupOptions = IdentityBackupOptions(memoryKiB = 256, iterations = 1)

    private fun assertRejected(blob: String, password: String = "pw") {
        assertThrows(IdentityBackupException::class.java) { runBlocking { VestaIdentity.importEncrypted(blob, password) } }
    }

    @Test
    fun exportEncrypted_thenImport_restoresTheSameIdentity() = runBlocking {
        val identity: VestaIdentity = VestaIdentity.generate()

        val blob: String = identity.exportEncrypted("correct horse battery staple", fast)
        val restored: VestaIdentity = VestaIdentity.importEncrypted(blob, "correct horse battery staple")

        assertEquals(identity.clientId, restored.clientId)
        assertArrayEquals(identity.privateKey, restored.privateKey)
    }

    @Test
    fun exportEncrypted_blob_isVersionedJsonWithoutThePlaintextSeed() = runBlocking {
        val identity: VestaIdentity = VestaIdentity.generate()

        val blob: String = identity.exportEncrypted("pw", fast)

        val root: JsonObject = Json.parseToJsonElement(blob).jsonObject
        assertEquals("vesta-identity-backup", root.getValue("format").jsonPrimitive.content)
        assertEquals(1, root.getValue("version").jsonPrimitive.int)
        assertEquals(identity.clientId, root.getValue("clientId").jsonPrimitive.content)
        assertFalse(blob.contains(identity.privateKeyB64))
    }

    @Test
    fun exportEncrypted_blob_usesAes256GcmWithArgon2id() = runBlocking {
        val root: JsonObject = Json.parseToJsonElement(VestaIdentity.generate().exportEncrypted("pw", fast)).jsonObject

        assertEquals("argon2id", root.getValue("kdf").jsonObject.getValue("name").jsonPrimitive.content)
        assertEquals(256, root.getValue("kdf").jsonObject.getValue("memoryKiB").jsonPrimitive.int)
        assertEquals(1, root.getValue("kdf").jsonObject.getValue("iterations").jsonPrimitive.int)
        assertEquals(1, root.getValue("kdf").jsonObject.getValue("parallelism").jsonPrimitive.int)
        assertEquals("aes-256-gcm", root.getValue("cipher").jsonObject.getValue("name").jsonPrimitive.content)
        assertEquals(listOf("format", "version", "clientId", "kdf", "cipher", "ciphertext"), root.keys.toList())
    }

    @Test
    fun exportEncrypted_calledTwice_usesAFreshSaltAndNonce() = runBlocking {
        val identity: VestaIdentity = VestaIdentity.generate()

        assertNotEquals(identity.exportEncrypted("pw", fast), identity.exportEncrypted("pw", fast))
    }

    @Test
    fun importEncrypted_wrongPassword_throws() = runBlocking {
        val blob: String = VestaIdentity.generate().exportEncrypted("right", fast)

        assertRejected(blob, "wrong")
    }

    @Test
    fun importEncrypted_unicodePasswordForms_agree() = runBlocking {
        val identity: VestaIdentity = VestaIdentity.generate()
        val blob: String = identity.exportEncrypted("caf\u00e9", fast)

        val restored: VestaIdentity = VestaIdentity.importEncrypted(blob, "cafe\u0301")

        assertEquals(identity.clientId, restored.clientId)
    }

    @Test
    fun importEncrypted_tamperedClientId_throws() = runBlocking {
        val identity: VestaIdentity = VestaIdentity.generate()
        val other: VestaIdentity = VestaIdentity.generate()
        val blob: String = identity.exportEncrypted("pw", fast)

        assertRejected(blob.replace(identity.clientId, other.clientId))
    }

    @Test
    fun importEncrypted_tamperedCiphertext_throws() = runBlocking {
        val blob: String = VestaIdentity.generate().exportEncrypted("pw", fast)
        val ciphertext: String = Json.parseToJsonElement(blob).jsonObject.getValue("ciphertext").jsonPrimitive.content
        val flipped: String = (if (ciphertext[0] == 'A') 'B' else 'A') + ciphertext.substring(1)

        assertRejected(blob.replace(ciphertext, flipped))
    }

    @Test
    fun importEncrypted_malformedBlobs_failCleanly() {
        for (bad: String in listOf("not json", "{}", """{"format":"something-else","version":1}""", "[]", "42")) {
            assertRejected(bad)
        }
    }

    @Test
    fun importEncrypted_missingOrBadFields_failCleanly() = runBlocking {
        val blob: String = VestaIdentity.generate().exportEncrypted("pw", fast)
        val root: JsonObject = Json.parseToJsonElement(blob).jsonObject

        for (key: String in listOf("clientId", "kdf", "cipher", "ciphertext")) {
            assertRejected(JsonObject(root - key).toString())
        }
        assertRejected(JsonObject(root + ("ciphertext" to JsonPrimitive("AAAA"))).toString())
        assertRejected(blob.replace("\"parallelism\":1", "\"parallelism\":2"))
    }

    @Test
    fun importEncrypted_blobFromThePythonSdk_opens() = runBlocking {
        // Cross-language vector: seed 32 x 0x00, Argon2id 256 KiB / 1 pass, produced by vesta_client.
        val blob = """{"format":"vesta-identity-backup","version":1,"clientId":"E545QOZLVJFyIIjZoNdBYo","kdf":{"name":"argon2id","memoryKiB":256,"iterations":1,"parallelism":1,"salt":"fLzab7CqHEJ0INUixMow7Q"},"cipher":{"name":"aes-256-gcm","nonce":"wy1fc8r883p6G1jK"},"ciphertext":"ZodfWVd8VFyzpk827tteUJIGiultKBZBoPzSYyD0un4MRmLQSiWSxHQBfrIGtaIa"}"""

        val restored: VestaIdentity = VestaIdentity.importEncrypted(blob, "correct horse battery staple")

        assertEquals("E545QOZLVJFyIIjZoNdBYo", restored.clientId)
        assertArrayEquals(ByteArray(32), restored.privateKey)
    }

    @Test
    fun importEncrypted_abusiveKdfSettings_areRefusedBeforeRunningThem() = runBlocking {
        val blob: String = VestaIdentity.generate().exportEncrypted("pw", fast)

        assertRejected(blob.replace("\"memoryKiB\":256", "\"memoryKiB\":4000000"))
        assertRejected(blob.replace("\"iterations\":1", "\"iterations\":11"))
        assertRejected(blob.replace("\"memoryKiB\":256", "\"memoryKiB\":\"256\""))
    }

    @Test
    fun importEncrypted_unsupportedVersion_throws() = runBlocking {
        val blob: String = VestaIdentity.generate().exportEncrypted("pw", fast)

        assertRejected(blob.replace("\"version\":1", "\"version\":2"))
    }

    @Test
    fun exportEncrypted_costOutsideTheAllowedRange_throws() {
        val identity: VestaIdentity = VestaIdentity.generate()

        assertThrows(IdentityBackupException::class.java) {
            runBlocking { identity.exportEncrypted("pw", IdentityBackupOptions(memoryKiB = 1, iterations = 1)) }
        }
        assertThrows(IdentityBackupException::class.java) {
            runBlocking { identity.exportEncrypted("pw", IdentityBackupOptions(memoryKiB = 256, iterations = 0)) }
        }
        assertThrows(IdentityBackupException::class.java) {
            runBlocking { identity.exportEncrypted("pw", IdentityBackupOptions(memoryKiB = 524_289, iterations = 1)) }
        }
    }

    @Test
    fun exportEncrypted_defaultCost_roundTrips() = runBlocking {
        val identity: VestaIdentity = VestaIdentity.generate()

        val blob: String = identity.exportEncrypted("pw")

        val kdf: JsonObject = Json.parseToJsonElement(blob).jsonObject.getValue("kdf").jsonObject
        assertEquals(65536, kdf.getValue("memoryKiB").jsonPrimitive.int)
        assertEquals(3, kdf.getValue("iterations").jsonPrimitive.int)
        assertEquals(identity.clientId, VestaIdentity.importEncrypted(blob, "pw").clientId)
    }
}
