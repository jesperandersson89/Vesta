package io.github.jesperandersson89.vesta

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class Base64UrlTests {
    @Test
    fun encode_allLengths_matchesJavaBase64WithoutPadding() {
        val random = java.util.Random(42)
        for (length: Int in 0..70) {
            val bytes = ByteArray(length).also { random.nextBytes(it) }
            val expected: String = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
            assertEquals(expected, Base64Url.encode(bytes))
            assertArrayEquals(bytes, Base64Url.decode(expected))
        }
    }

    @Test
    fun decode_invalidCharacter_throws() {
        assertThrows(IllegalArgumentException::class.java) { Base64Url.decode("ab+/") }
    }
}
