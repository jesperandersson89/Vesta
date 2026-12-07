package io.github.jesperandersson89.vesta

import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * RFC 8785 JSON Canonicalization Scheme: object keys sorted by UTF-16 code units, no whitespace, strings
 * escaped minimally and numbers formatted as ECMAScript does. Output is byte-identical to the C#, TS and
 * Python SDKs, which is what makes event signatures portable.
 */
public object Jcs {
    public fun canonicalize(value: JsonElement): String = StringBuilder().also { write(it, value) }.toString()

    private fun write(out: StringBuilder, value: JsonElement) {
        when (value) {
            is JsonNull -> out.append("null")
            is JsonPrimitive -> when {
                value.isString -> writeString(out, value.content)
                value.content == "true" || value.content == "false" -> out.append(value.content)
                else -> out.append(formatNumber(value.content.toDouble()))
            }
            is JsonArray -> {
                out.append('[')
                value.forEachIndexed { index: Int, element: JsonElement ->
                    if (index > 0) out.append(',')
                    write(out, element)
                }
                out.append(']')
            }
            is JsonObject -> {
                out.append('{')
                var first = true
                for (key: String in value.keys.sorted()) {
                    if (!first) out.append(',')
                    first = false
                    writeString(out, key)
                    out.append(':')
                    write(out, value.getValue(key))
                }
                out.append('}')
            }
        }
    }

    private fun writeString(out: StringBuilder, text: String) {
        out.append('"')
        for (c: Char in text) {
            when {
                c == '"' -> out.append("\\\"")
                c == '\\' -> out.append("\\\\")
                c == '\b' -> out.append("\\b")
                c == '\t' -> out.append("\\t")
                c == '\n' -> out.append("\\n")
                c == '\u000c' -> out.append("\\f")
                c == '\r' -> out.append("\\r")
                c.code < 0x20 -> out.append("\\u").append(c.code.toString(16).padStart(4, '0'))
                else -> out.append(c)
            }
        }
        out.append('"')
    }

    /** ECMAScript `Number::toString` (the algorithm RFC 8785 section 3.2.2.3 mandates). */
    internal fun formatNumber(d: Double): String {
        require(d.isFinite()) { "Cannot canonicalize a non-finite number" }
        if (d == 0.0) return "0"
        val sign: String = if (d < 0) "-" else ""
        val exact = BigDecimal(Math.abs(d))
        var shortest: BigDecimal = exact
        for (precision: Int in 1..17) {
            val candidate: BigDecimal = exact.round(MathContext(precision, RoundingMode.HALF_EVEN))
            if (candidate.toDouble() == Math.abs(d)) {
                shortest = candidate
                break
            }
        }
        val stripped: BigDecimal = shortest.stripTrailingZeros()
        val digits: String = stripped.unscaledValue().toString()
        val k: Int = digits.length
        val n: Int = k - stripped.scale()
        val body: String = when {
            n in k..21 -> digits + "0".repeat(n - k)
            n in 1..21 -> digits.substring(0, n) + "." + digits.substring(n)
            n in -5..0 -> "0." + "0".repeat(-n) + digits
            else -> {
                val exponent: Int = n - 1
                val mantissa: String = if (k == 1) digits else digits[0] + "." + digits.substring(1)
                mantissa + "e" + (if (exponent < 0) "-" else "+") + Math.abs(exponent)
            }
        }
        return sign + body
    }
}
