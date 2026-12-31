package dev.zerotermux.files.data

import android.content.Intent
import dev.zerotermux.files.ConflictChoice
import dev.zerotermux.files.FileEntry
import dev.zerotermux.files.FileFailure
import dev.zerotermux.files.FileKind
import dev.zerotermux.files.FileOperationException
import dev.zerotermux.files.SharedFile
import dev.zerotermux.files.SharedFiles
import dev.zerotermux.files.TransferProgress
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SharedFileIntakeTest {
    @Test
    fun `manifest and main activity wire system share into shareRequest`() {
        val manifest = File("src/main/AndroidManifest.xml").readText()
        val mainActivityBlock = Regex("""android:name="\.MainActivity"[\s\S]*?</activity>""")
            .find(manifest)?.value.orEmpty()
        assertTrue(mainActivityBlock.contains("android.intent.action.SEND"))
        assertTrue(mainActivityBlock.contains("android.intent.action.SEND_MULTIPLE"))
        assertTrue(mainActivityBlock.contains("""android:mimeType="*/*""""))

        val mainActivity = File("src/main/java/dev/zerotermux/MainActivity.kt").readText()
        assertEquals(2, Regex("""sharedFilesFrom\(this,\s*intent\)""").findAll(mainActivity).count())
    }

    @Test
    fun `single content share keeps provider name and size`() {
        val result = resolveSharedFiles(
            action = Intent.ACTION_SEND,
            flags = 0,
            streams = listOf(
                RawSharedStream(
                    uri = "content://media/external/images/media/42",
                    scheme = "content",
                    filePath = "/external/images/media/42",
                    lastPathSegment = "42",
                ),
            ),
            allowedFileRoots = emptyList(),
            queryMeta = { QueriedStreamMeta("photo.png", 1234L) },
        )
        assertEquals(
            SharedFiles(listOf(SharedFile("content://media/external/images/media/42", "photo.png", 1234L))),
            result,
        )
    }

    @Test
    fun `multiple shares resolve in order`() {
        val result = resolveSharedFiles(
            action = Intent.ACTION_SEND_MULTIPLE,
            flags = 0,
            streams = listOf(
                RawSharedStream("content://p/1", "content", "/1", "1"),
                RawSharedStream("content://p/2", "content", "/2", "2"),
            ),
            allowedFileRoots = emptyList(),
            queryMeta = { raw ->
                if (raw.uri.endsWith("1")) QueriedStreamMeta("a.txt", 10L) else QueriedStreamMeta("b.txt", 20L)
            },
        )
        assertEquals(
            SharedFiles(
                listOf(
                    SharedFile("content://p/1", "a.txt", 10L),
                    SharedFile("content://p/2", "b.txt", 20L),
                ),
            ),
            result,
        )
    }

    @Test
    fun `missing display name falls back to last path segment or shared index`() {
        val result = resolveSharedFiles(
            action = Intent.ACTION_SEND_MULTIPLE,
            flags = 0,
            streams = listOf(
                RawSharedStream("content://p/doc/primary%3Anotes.md", "content", null, "primary:dir/notes.md"),
                RawSharedStream("content://p/unknown", "content", null, null),
            ),
            allowedFileRoots = emptyList(),
            queryMeta = { null },
        )
        assertEquals(
            SharedFiles(
                listOf(
                    SharedFile("content://p/doc/primary%3Anotes.md", "notes.md", null),
                    SharedFile("content://p/unknown", "shared-2", null),
                ),
            ),
            result,
        )
    }

    @Test
    fun `invalid file names sanitize slashes and NUL or fall back`() {
        val result = resolveSharedFiles(
            action = Intent.ACTION_SEND_MULTIPLE,
            flags = 0,
            streams = listOf(
                RawSharedStream("content://p/1", "content", null, "1"),
                RawSharedStream("content://p/2", "content", null, "2"),
                RawSharedStream("content://p/3", "content", null, "3"),
            ),
            allowedFileRoots = emptyList(),
            queryMeta = { raw ->
                when (raw.lastPathSegment) {
                    "1" -> QueriedStreamMeta("a/b\u0000c.txt", 5L)
                    "2" -> QueriedStreamMeta("..", 6L)
                    else -> QueriedStreamMeta(".", 7L)
                }
            },
        )
        assertEquals(
            listOf("a_b_c.txt", "shared-2", "shared-3"),
            result?.files?.map { it.name },
        )
    }

    @Test
    fun `file uris outside app directories and sdcard are dropped`() {
        val tempRoot = Files.createTempDirectory("share-test").toFile()
        try {
            val appDir = File(tempRoot, "app-files").apply { mkdirs() }
            val sdcardDir = File(tempRoot, "sdcard").apply { mkdirs() }
            val outsideFile = File(tempRoot, "secret.txt").apply { writeText("secret") }
            val insideAppFile = File(appDir, "in-app.txt").apply { writeText("ok") }
            val insideSdcardFile = File(sdcardDir, "photo.jpg").apply { writeText("img") }
            val traversalPath = File(sdcardDir, "../secret.txt").absolutePath

            val result = resolveSharedFiles(
                action = Intent.ACTION_SEND_MULTIPLE,
                flags = 0,
                streams = listOf(
                    RawSharedStream(outsideFile.toURI().toString(), "file", outsideFile.absolutePath, "secret.txt"),
                    RawSharedStream("file://$traversalPath", "file", traversalPath, "secret.txt"),
                    RawSharedStream(insideAppFile.toURI().toString(), "file", insideAppFile.absolutePath, "in-app.txt"),
                    RawSharedStream(insideSdcardFile.toURI().toString(), "file", insideSdcardFile.absolutePath, "photo.jpg"),
                ),
                allowedFileRoots = listOf(appDir.absolutePath, sdcardDir.absolutePath),
                queryMeta = { raw -> QueriedStreamMeta(File(raw.filePath!!).name, 2L) },
            )
            assertEquals(listOf("in-app.txt", "photo.jpg"), result?.files?.map { it.name })
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun `text only share or recents redelivery returns null`() {
        assertNull(
            resolveSharedFiles(
                action = Intent.ACTION_SEND,
                flags = 0,
                streams = emptyList(),
                allowedFileRoots = emptyList(),
                queryMeta = { null },
            ),
        )
        assertNull(
            resolveSharedFiles(
                action = Intent.ACTION_SEND,
                flags = Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY,
                streams = listOf(RawSharedStream("content://p/1", "content", null, "a.txt")),
                allowedFileRoots = emptyList(),
                queryMeta = { QueriedStreamMeta("a.txt", 1L) },
            ),
        )
    }

    @Test
    fun `sendSharedFiles handles replace and skip conflicts`() = runBlocking {
        val fs = InMemoryFileSystem()
        fs.files["/dest/replace.txt"] = "old".encodeToByteArray()
        fs.files["/dest/skip.txt"] = "keep".encodeToByteArray()

        val batch = SharedFiles(
            listOf(
                SharedFile("content://1", "replace.txt", 3L),
                SharedFile("content://2", "skip.txt", 4L),
                SharedFile("content://3", "new.txt", 3L),
            ),
        )
        val payloads = mapOf(
            "content://1" to "new1".encodeToByteArray(),
            "content://2" to "ignored".encodeToByteArray(),
            "content://3" to "new3".encodeToByteArray(),
        )
        val result = sendSharedFiles(
            files = batch,
            target = fs,
            directory = "/dest",
            openStream = { uri -> ByteArrayInputStream(payloads.getValue(uri)) },
            conflict = { name -> if (name == "replace.txt") ConflictChoice.Replace else ConflictChoice.Skip },
            progress = {},
        )
        assertEquals(2, result.completed)
        assertEquals(1, result.skipped)
        assertNull(result.failure)
        assertArrayEquals("new1".encodeToByteArray(), fs.files["/dest/replace.txt"])
        assertArrayEquals("keep".encodeToByteArray(), fs.files["/dest/skip.txt"])
        assertArrayEquals("new3".encodeToByteArray(), fs.files["/dest/new.txt"])
        assertFalse(fs.lastExecutable ?: true)
    }

    @Test
    fun `sendSharedFiles stops on first failure and maps unreadable uri to NotFound`() = runBlocking {
        val fs = InMemoryFileSystem()
        val batch = SharedFiles(
            listOf(
                SharedFile("content://1", "first.txt", 2L),
                SharedFile("content://2", "missing.txt", 2L),
                SharedFile("content://3", "third.txt", 2L),
            ),
        )
        val result = sendSharedFiles(
            files = batch,
            target = fs,
            directory = "/dest",
            openStream = { uri ->
                when (uri) {
                    "content://1" -> ByteArrayInputStream("ok".encodeToByteArray())
                    "content://2" -> throw SecurityException("denied")
                    else -> ByteArrayInputStream("never".encodeToByteArray())
                }
            },
            conflict = { ConflictChoice.Replace },
            progress = {},
        )
        assertEquals(1, result.completed)
        assertEquals(0, result.skipped)
        assertEquals(FileFailure.NotFound, result.failure)
        assertEquals("missing.txt", result.failedName)
        assertFalse("/dest/third.txt" in fs.files)

        val fnfResult = sendSharedFiles(
            files = SharedFiles(listOf(SharedFile("content://2", "missing.txt", 2L))),
            target = fs,
            directory = "/dest",
            openStream = { throw FileNotFoundException("gone") },
            conflict = { ConflictChoice.Replace },
            progress = {},
        )
        assertEquals(FileFailure.NotFound, fnfResult.failure)
    }

    @Test
    fun `sendSharedFiles leaves no partial file when cancelled`() = runBlocking {
        val fs = InMemoryFileSystem()
        val batch = SharedFiles(listOf(SharedFile("content://1", "big.bin", null)))
        var job: Job? = null
        val slowStream = object : InputStream() {
            var count = 0
            override fun read(): Int = 1
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                count++
                if (count == 2) {
                    job?.cancel()
                    throw CancellationException("cancelled")
                }
                b[off] = 42
                return 1
            }
        }
        job = launch {
            try {
                sendSharedFiles(
                    files = batch,
                    target = fs,
                    directory = "/dest",
                    openStream = { slowStream },
                    conflict = { ConflictChoice.Replace },
                    progress = {},
                )
            } catch (_: CancellationException) {
                // Expected cancellation.
            }
        }
        job.join()
        assertFalse("/dest/big.bin" in fs.files)
    }

    @Test
    fun `sendSharedFiles throttles progress to 100 ms`() = runBlocking {
        val fs = InMemoryFileSystem()
        var clock = 0L
        val chunkStream = object : InputStream() {
            var reads = 0
            override fun read(): Int = -1
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                reads++
                if (reads > 5) return -1
                clock += 40L
                b[off] = reads.toByte()
                return 1
            }
        }
        val events = mutableListOf<TransferProgress>()
        val result = sendSharedFiles(
            files = SharedFiles(listOf(SharedFile("content://1", "stream.bin", 5L))),
            target = fs,
            directory = "/dest",
            openStream = { chunkStream },
            conflict = { ConflictChoice.Replace },
            progress = { events += it },
            nowMs = { clock },
        )
        assertEquals(1, result.completed)
        // Initial emit at 0ms, throttled during 40/80ms, emit at 120ms, throttled at 160ms, final emit at 200ms.
        assertEquals(3, events.size)
        assertEquals(5L, events.last().doneBytes)
    }
}

private class InMemoryFileSystem : FileSystem {
    override val top: String = "/"
    val files = linkedMapOf<String, ByteArray>()
    var lastExecutable: Boolean? = null

    override suspend fun start(): String = "/"

    override suspend fun list(directory: String): List<FileEntry> = emptyList()

    override suspend fun stat(path: String): FileEntry? {
        val data = files[path] ?: return null
        return FileEntry(
            name = path.substringAfterLast('/'),
            path = path,
            kind = FileKind.File,
            sizeBytes = data.size.toLong(),
            modifiedAt = 0L,
        )
    }

    override suspend fun makeDirectory(path: String) = Unit

    override suspend fun rename(path: String, target: String) {
        val data = files.remove(path) ?: throw FileOperationException(FileFailure.NotFound, path)
        files[target] = data
    }

    override suspend fun delete(path: String, onRemoved: (String) -> Unit) {
        files.remove(path)
    }

    override suspend fun removeFile(path: String, noFollowFrom: String?) {
        if (files.remove(path) == null) {
            throw FileOperationException(FileFailure.NotFound, path)
        }
    }

    override suspend fun removeEmptyDirectory(path: String, noFollowFrom: String?) {
        throw FileOperationException(
            if (path in files) FileFailure.Failed else FileFailure.NotFound,
            path,
        )
    }

    override suspend fun makeLink(path: String, target: String) = Unit

    override suspend fun read(path: String, sink: suspend (ByteArray, Int) -> Unit): Long {
        val data = files[path] ?: throw FileOperationException(FileFailure.NotFound, path)
        sink(data, data.size)
        return data.size.toLong()
    }

    override suspend fun write(
        path: String,
        executable: Boolean,
        source: suspend (suspend (ByteArray, Int) -> Unit) -> Unit,
    ) {
        lastExecutable = executable
        val out = ByteArrayOutputStream()
        source { buf, len -> out.write(buf, 0, len) }
        files[path] = out.toByteArray()
    }
}
