package dev.zerotermux.remote.data

import dev.zerotermux.remote.RemoteErrorKind
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.FileNotFoundException
import java.io.IOException

class RemoteAssetsTest {

    private val files: Map<String, ByteArray> = mapOf(
        "remote/index.html" to "<html><body>ok</body></html>".toByteArray(),
        "remote/assets/app.js" to "console.log('hi');".toByteArray(),
        "remote/assets/app.css" to "body { margin: 0; }".toByteArray(),
        "remote/favicon.svg" to "<svg></svg>".toByteArray(),
        "remote/fonts/mono.woff2" to byteArrayOf(0x77, 0x4f, 0x46, 0x32),
        "remote/manifest.json" to """{"ok":true}""".toByteArray(),
        "remote/licenses/xterm-MIT.txt" to "MIT License".toByteArray(),
        "licenses.json" to """{"secret":"outside remote/"}""".toByteArray(),
    )

    private val assets = RemoteAssets { path ->
        files[path]?.let { ByteArrayInputStream(it) }
    }

    @Test
    fun rootMapsToIndexHtml() {
        val resp = assets.serve("/")
        assertEquals(200, resp.status)
        assertEquals("text/html; charset=utf-8", resp.contentType)
        assertEquals("<html><body>ok</body></html>", resp.body)
        assertNull(resp.bodyBytes)
    }

    @Test
    fun contentTypesMatchRequiredExtensions() {
        val js = assets.serve("/assets/app.js")
        assertEquals(200, js.status)
        assertEquals("application/javascript; charset=utf-8", js.contentType)

        val css = assets.serve("/assets/app.css")
        assertEquals(200, css.status)
        assertEquals("text/css; charset=utf-8", css.contentType)

        val svg = assets.serve("/favicon.svg")
        assertEquals(200, svg.status)
        assertEquals("image/svg+xml", svg.contentType)

        val woff2 = assets.serve("/fonts/mono.woff2")
        assertEquals(200, woff2.status)
        assertEquals("font/woff2", woff2.contentType)
        assertNull(woff2.body)
        assertArrayEquals(byteArrayOf(0x77, 0x4f, 0x46, 0x32), woff2.bodyBytes)

        val json = assets.serve("/manifest.json")
        assertEquals(200, json.status)
        assertEquals("application/json; charset=utf-8", json.contentType)

        val txt = assets.serve("/licenses/xterm-MIT.txt")
        assertEquals(200, txt.status)
        assertEquals("text/plain; charset=utf-8", txt.contentType)
    }

    @Test
    fun missingPathsReturn404() {
        val resp = assets.serve("/does/not/exist.js")
        assertEquals(404, resp.status)
        assertEquals(RemoteErrorKind.NOT_FOUND, JSONObject(resp.body!!).getJSONObject("error").getString("kind"))
    }

    @Test
    fun traversalPathsAreRejectedWith404() {
        val attacks = listOf(
            "/../licenses.json",
            "/assets/../../licenses.json",
            "/%2e%2e/licenses.json",
            "/%2e%2e%2flicenses.json",
            "/assets/..%5clicenses.json",
            "/assets\\app.js",
            "/index.html\u0000.js",
        )
        for (path in attacks) {
            val resp = assets.serve(path)
            assertEquals("Expected 404 for traversal path: $path", 404, resp.status)
            assertNull("Expected null asset for traversal path: $path", assets.read(path))
        }
    }

    @Test
    fun apiPathsAreNotServedByRemoteAssets() {
        assertNull(assets.read("/api"))
        assertNull(assets.read("/api/environments"))
        assertNull(assets.read("/api/pairing"))
        assertEquals(404, assets.serve("/api/environments").status)
    }

    @Test
    fun fileNotFoundIs404WhileOtherIoErrorsPropagate() {
        val missingByException = RemoteAssets { throw FileNotFoundException("missing") }
        assertNull(missingByException.read("/index.html"))
        assertEquals(404, missingByException.serve("/index.html").status)

        val brokenAssets = RemoteAssets { throw IOException("corrupt asset") }
        assertThrows(IOException::class.java) {
            brokenAssets.read("/index.html")
        }
        assertThrows(IOException::class.java) {
            brokenAssets.serve("/index.html")
        }
    }
}
