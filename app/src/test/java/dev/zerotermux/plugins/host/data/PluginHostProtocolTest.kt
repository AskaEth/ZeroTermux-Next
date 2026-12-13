package dev.zerotermux.plugins.host.data

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginHostProtocolTest {

    // region decodeRequest

    @Test
    fun decodeRequestReadsIdCallAndArgs() {
        val decoded = PluginHostProtocol.decodeRequest(
            """{"id":"req-1","call":"notify","args":{"title":"Hi","body":"There","n":3}}""",
        )
        val request = (decoded as PluginHostProtocol.HostDecode.Request).request
        assertEquals("req-1", request.id)
        assertEquals("notify", request.call)
        assertEquals("Hi", request.args["title"])
        assertEquals("There", request.args["body"])
        assertEquals(3, request.args["n"])
    }

    @Test
    fun decodeRequestAcceptsNumericAndBooleanIds() {
        // JSONObject hands back BigDecimal for decimals on some runtimes, so the
        // id's exact Java type is not stable; its text form is.
        for ((raw, expected) in listOf(
            """{"id":42,"call":"vibrate","args":{"ms":10}}""" to "42",
            """{"id":4.5,"call":"vibrate","args":{"ms":10}}""" to "4.5",
            """{"id":true,"call":"vibrate","args":{"ms":10}}""" to "true",
        )) {
            val request = (PluginHostProtocol.decodeRequest(raw)
                as PluginHostProtocol.HostDecode.Request).request
            assertEquals(expected, request.id.toString())
        }
    }

    @Test
    fun decodeRequestTreatsMissingArgsAsEmpty() {
        for (line in listOf(
            """{"id":"a","call":"clipboard.get"}""",
            """{"id":"a","call":"clipboard.get","args":null}""",
            """{"id":"a","call":"clipboard.get","args":{}}""",
        )) {
            val request = (PluginHostProtocol.decodeRequest(line)
                as PluginHostProtocol.HostDecode.Request).request
            assertTrue(request.args.isEmpty())
        }
    }

    @Test
    fun decodeRequestReadsNestedArgs() {
        val request = (PluginHostProtocol.decodeRequest(
            """{"id":"a","call":"call","args":{"plugin":"p","operation":"o","args":{"x":[1,{"y":null}]}}}""",
        ) as PluginHostProtocol.HostDecode.Request).request
        val nested = request.args["args"] as Map<*, *>
        assertEquals("p", request.args["plugin"])
        assertEquals("o", request.args["operation"])
        assertEquals(listOf(1, mapOf("y" to null)), nested["x"])
    }

    @Test
    fun decodeRequestRejectsMalformedLines() {
        for (line in listOf(
            "",
            "   ",
            "not json",
            "[1,2,3]",
            "\"text\"",
            """{"id":"a"}""",                    // no call
            """{"id":"a","call":""}""",          // blank call
            """{"id":"a","call":5}""",           // non-string call
            """{"id":"a","call":"x","args":[1]}""", // args not an object
            """{"id":"a","call":"x","args":"s"}""",
        )) {
            val decoded = PluginHostProtocol.decodeRequest(line)
            assertTrue("expected Invalid for <$line>", decoded is PluginHostProtocol.HostDecode.Invalid)
        }
    }

    @Test
    fun decodeRequestRejectsDeeplyNestedArgs() {
        // Brackets inside the args value push nesting past the cap; the line is
        // refused before org.json's recursive parse can overflow the stack.
        val deep = """{"id":"a","call":"vibrate","args":{"ms":1,"pad":""" +
            "[".repeat(120) + "1" + "]".repeat(120) + "}}"
        val decoded = PluginHostProtocol.decodeRequest(deep)
        assertTrue(decoded is PluginHostProtocol.HostDecode.Invalid)
    }

    @Test
    fun decodeRequestEchoesUsableIdOnInvalidRequests() {
        val decoded = PluginHostProtocol.decodeRequest("""{"id":"r9","args":5}""")
            as PluginHostProtocol.HostDecode.Invalid
        assertEquals("r9", decoded.id)
        assertEquals("missing call", decoded.detail)

        // An id of an unusable shape reads as absent.
        val objectId = PluginHostProtocol.decodeRequest("""{"id":{"x":1},"call":"vibrate"}""")
            as PluginHostProtocol.HostDecode.Request
        assertNull(objectId.request.id)
    }

    @Test
    fun decodeRequestIgnoresUnknownFields() {
        val request = (PluginHostProtocol.decodeRequest(
            """{"id":"a","call":"vibrate","extra":{"deep":[1]},"args":{"ms":5},"future":true}""",
        ) as PluginHostProtocol.HostDecode.Request).request
        assertEquals("vibrate", request.call)
        assertEquals(5, request.args["ms"])
    }

    // endregion

    // region encode

    @Test
    fun encodeResponseWritesOkResultAndEchoesId() {
        val json = JSONObject(
            PluginHostProtocol.encodeResponse("req-7", mapOf("text" to "hi", "n" to 2)),
        )
        assertEquals("req-7", json.getString("id"))
        assertTrue(json.getBoolean("ok"))
        assertEquals("hi", json.getJSONObject("result").getString("text"))
        assertEquals(2, json.getJSONObject("result").getInt("n"))
    }

    @Test
    fun encodeResponseWritesNullResultAndNullId() {
        val json = JSONObject(PluginHostProtocol.encodeResponse(null, null))
        assertTrue(json.isNull("id"))
        assertTrue(json.getBoolean("ok"))
        assertTrue(json.isNull("result"))
    }

    @Test
    fun encodeErrorWritesOkFalseAndMessage() {
        val json = JSONObject(PluginHostProtocol.encodeError(9, "capability not allowed"))
        assertEquals(9, json.getInt("id"))
        assertTrue(!json.getBoolean("ok"))
        assertEquals("capability not allowed", json.getString("error"))
    }

    // endregion
}
