package dev.zerotermux.remote.data

import android.content.res.AssetManager
import dev.zerotermux.remote.RemoteErrorKind
import dev.zerotermux.remote.RemoteResponse
import java.io.FileNotFoundException
import java.io.InputStream
import java.net.URLDecoder

/** One loaded static asset from `assets/remote/`. */
internal data class RemoteAsset(
    val bytes: ByteArray,
    val contentType: String,
    val isText: Boolean,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is RemoteAsset) return false
        return bytes.contentEquals(other.bytes) &&
            contentType == other.contentType &&
            isText == other.isText
    }

    override fun hashCode(): Int {
        var result = bytes.contentHashCode()
        result = 31 * result + contentType.hashCode()
        result = 31 * result + isText.hashCode()
        return result
    }
}

/**
 * Serves static web files packaged under `assets/remote/`.
 *
 * Paths are normalized strictly inside `assets/remote/`: any traversal (`..`, backslashes,
 * null bytes, or encoded equivalents) and `/api/` paths are rejected, returning 404.
 */
internal class RemoteAssets(
    private val openAsset: (assetPath: String) -> InputStream?,
) {
    fun read(requestPath: String): RemoteAsset? {
        val relativePath = normalizePath(requestPath) ?: return null
        val stream = try {
            openAsset("$ASSET_ROOT/$relativePath")
        } catch (_: FileNotFoundException) {
            null
        } ?: return null
        val bytes = stream.use { it.readBytes() }
        val (contentType, isText) = contentTypeFor(relativePath)
        return RemoteAsset(bytes = bytes, contentType = contentType, isText = isText)
    }

    fun serve(requestPath: String): RemoteResponse {
        val asset = read(requestPath) ?: return RemoteResponse(
            status = 404,
            body = RemoteJson.error(RemoteErrorKind.NOT_FOUND).toString(),
            contentType = "application/json; charset=utf-8",
        )
        return if (asset.isText) {
            RemoteResponse(
                status = 200,
                body = asset.bytes.toString(Charsets.UTF_8),
                contentType = asset.contentType,
            )
        } else {
            RemoteResponse(
                status = 200,
                body = null,
                contentType = asset.contentType,
                bodyBytes = asset.bytes,
            )
        }
    }

    companion object {
        private const val ASSET_ROOT = "remote"
        private const val INDEX_FILE = "index.html"

        fun fromAssetManager(assets: AssetManager): RemoteAssets = RemoteAssets { path ->
            try {
                assets.open(path)
            } catch (_: FileNotFoundException) {
                null
            }
        }

        /**
         * Normalizes a request path to a relative path under `assets/remote/`, or returns null
         * if the path attempts traversal or belongs to `/api/`.
         */
        internal fun normalizePath(rawPath: String): String? {
            val clean = rawPath.substringBefore('?').substringBefore('#')
            if (clean.contains('\u0000') || clean.contains('\\')) return null
            val rawSegments = clean.split('/')
            val normalized = ArrayList<String>(rawSegments.size)
            for (rawSegment in rawSegments) {
                if (rawSegment.isEmpty()) continue
                val segment = decodeSegment(rawSegment) ?: return null
                if (segment.isEmpty() || segment == ".") continue
                if (segment == ".." || segment.contains('/') || segment.contains('\\') || segment.contains('\u0000')) {
                    return null
                }
                normalized.add(segment)
            }
            if (normalized.isEmpty()) return INDEX_FILE
            if (normalized.first() == "api") return null
            return normalized.joinToString("/")
        }

        private fun decodeSegment(segment: String): String? {
            if (!segment.contains('%')) return segment
            return try {
                // Replace '+' literally before URLDecoder since '+' in URL path is not a space.
                URLDecoder.decode(segment.replace("+", "%2B"), "UTF-8")
            } catch (_: IllegalArgumentException) {
                null
            }
        }

        internal fun contentTypeFor(path: String): Pair<String, Boolean> {
            val ext = path.substringAfterLast('.', "").lowercase()
            return when (ext) {
                "html" -> "text/html; charset=utf-8" to true
                "js", "mjs" -> "application/javascript; charset=utf-8" to true
                "css" -> "text/css; charset=utf-8" to true
                "svg" -> "image/svg+xml" to true
                "woff2" -> "font/woff2" to false
                "json" -> "application/json; charset=utf-8" to true
                "txt" -> "text/plain; charset=utf-8" to true
                else -> "application/octet-stream" to false
            }
        }
    }
}
