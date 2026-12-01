package io.github.jesperandersson89.vesta

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Test

class JcsTests {
    @Test
    fun canonicalize_numbers_followEcmaScriptFormatting() {
        val input = Json.parseToJsonElement("""{"a":[100,1e21,1e-7,0.1,123456789012345680000,4.5,-0,1e-6,123e-20,1e300,5e-324]}""")
        assertEquals(
            """{"a":[100,1e+21,1e-7,0.1,123456789012345680000,4.5,0,0.000001,1.23e-18,1e+300,5e-324]}""",
            Jcs.canonicalize(input),
        )
    }

    @Test
    fun canonicalize_keysSortedByUtf16CodeUnits() {
        // U+FF5E (BMP) sorts after U+1F600's high surrogate D83D in UTF-16 order, unlike code point order.
        val input = Json.parseToJsonElement("{\"\uff5e\":1,\"\ud83d\ude00\":2,\"b\":3,\"a\":4}")
        assertEquals("{\"a\":4,\"b\":3,\"\ud83d\ude00\":2,\"\uff5e\":1}", Jcs.canonicalize(input))
    }

    @Test
    fun canonicalize_controlCharactersAndQuotes_areEscapedMinimally() {
        val input = Json.parseToJsonElement("""{"s":"a\"b\\c\u0001\u007f\n/"}""")
        assertEquals("{\"s\":\"a\\\"b\\\\c\\u0001\u007f\\n/\"}", Jcs.canonicalize(input))
    }

    @Test
    fun canonicalize_nestedStructures_haveNoWhitespace() {
        val input = Json.parseToJsonElement("""{ "z": [ 1, { "b": true, "a": null } ], "a": "x" }""")
        assertEquals("""{"a":"x","z":[1,{"a":null,"b":true}]}""", Jcs.canonicalize(input))
    }
}
