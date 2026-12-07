package io.github.jesperandersson89.vesta

/** Unpadded base64url (RFC 4648 section 5), the encoding used for keys, signatures and client ids on the wire. */
public object Base64Url {
    private const val ALPHABET: String = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

    private val reverse: IntArray = IntArray(128) { -1 }.also { table ->
        ALPHABET.forEachIndexed { index: Int, c: Char -> table[c.code] = index }
    }

    public fun encode(bytes: ByteArray): String {
        val out = StringBuilder((bytes.size * 4 + 2) / 3)
        var i = 0
        while (i + 2 < bytes.size) {
            val n: Int = (bytes[i].toInt() and 0xff shl 16) or (bytes[i + 1].toInt() and 0xff shl 8) or (bytes[i + 2].toInt() and 0xff)
            out.append(ALPHABET[n shr 18 and 63]).append(ALPHABET[n shr 12 and 63]).append(ALPHABET[n shr 6 and 63]).append(ALPHABET[n and 63])
            i += 3
        }
        when (bytes.size - i) {
            1 -> {
                val n: Int = bytes[i].toInt() and 0xff shl 16
                out.append(ALPHABET[n shr 18 and 63]).append(ALPHABET[n shr 12 and 63])
            }
            2 -> {
                val n: Int = (bytes[i].toInt() and 0xff shl 16) or (bytes[i + 1].toInt() and 0xff shl 8)
                out.append(ALPHABET[n shr 18 and 63]).append(ALPHABET[n shr 12 and 63]).append(ALPHABET[n shr 6 and 63])
            }
        }
        return out.toString()
    }

    /** Decodes unpadded (or padded) base64url; throws [IllegalArgumentException] on any other character. */
    public fun decode(text: String): ByteArray {
        val s: String = text.trimEnd('=')
        require(s.length % 4 != 1) { "Invalid base64url length" }
        val out = ByteArray(s.length * 3 / 4)
        var acc = 0
        var bits = 0
        var o = 0
        for (c: Char in s) {
            val v: Int = if (c.code < 128) reverse[c.code] else -1
            require(v >= 0) { "Invalid base64url character '$c'" }
            acc = (acc shl 6) or v
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out[o++] = (acc shr bits and 0xff).toByte()
            }
        }
        return out
    }
}
