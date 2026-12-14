package dev.zerotermux.plugins

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PluginRunTest {

    @Test
    fun `a succeeded run rebuilds the response the script answered`() {
        // The run registry keeps a ui.event answer's every field; rebuilding the
        // PluginResponse must hand them all back or the page never sees items/options.
        val succeeded = PluginRunResult.Succeeded(
            message = "done",
            open = "https://example.com",
            values = mapOf("title" to "Hi"),
            page = "stats",
            close = false,
            items = listOf(mapOf("id" to "tuna", "title" to "TUNA")),
            options = mapOf("proto" to listOf(mapOf("value" to "https", "label" to "HTTPS"))),
        )
        val response = succeeded.toPluginResponse()
        assertEquals(true, response.ok)
        assertEquals("done", response.message)
        assertEquals("https://example.com", response.open)
        assertEquals(mapOf("title" to "Hi"), response.values)
        assertEquals("stats", response.page)
        assertEquals(false, response.close)
        assertEquals(succeeded.items, response.items)
        assertEquals(succeeded.options, response.options)
        assertNull(response.error)
        assertNull(response.apply)
        assertNull(response.environment)
    }

    @Test
    fun `a bare succeeded run rebuilds an empty ok response`() {
        val response = PluginRunResult.Succeeded(null, null).toPluginResponse()
        assertEquals(true, response.ok)
        assertNull(response.message)
        assertNull(response.values)
        assertNull(response.items)
        assertNull(response.options)
        assertNull(response.page)
        assertNull(response.close)
    }
}
