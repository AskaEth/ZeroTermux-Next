package dev.zerotermux.download

import java.io.File
import java.io.RandomAccessFile
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Per-block SHA-256 verification for catalog files that carry `chunks`. */
class DownloaderChunksTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val servers = mutableListOf<TestHttpServer>()

    @After
    fun tearDown() {
        servers.forEach { it.stop() }
        servers.clear()
    }

    private fun site(
        data: ByteArray,
        configure: TestHttpServer.() -> Unit = {},
    ): TestHttpServer {
        val server = TestHttpServer(data).apply(configure).start()
        servers += server
        return server
    }

    private fun targetFile(name: String = "download.bin") = File(temporaryFolder.root, name)

    private fun chunksFor(data: ByteArray, chunkSize: Long): DownloadChunks {
        val hashes = mutableListOf<String>()
        var offset = 0
        while (offset < data.size) {
            val length = minOf(chunkSize, (data.size - offset).toLong()).toInt()
            hashes += testSha256(data, offset, length)
            offset += length
        }
        return DownloadChunks(chunkSize = chunkSize, sha256 = hashes)
    }

    @Test
    fun aBadBlockIsFetchedAgainWhileTheRestIsNot() = runBlocking {
        val data = testContent(1024 * 1024, seed = 101)
        val chunkSize = 256L * 1024
        val blockStart = chunkSize
        val blockEnd = chunkSize * 2
        val chunks = chunksFor(data, chunkSize)
        val server = site(data)
        // Flip every byte of block 1 for exactly one request; the redo comes back clean.
        server.corruptOnceRanges = listOf(blockStart until blockEnd)
        server.corruptRequestsRemaining.set(1)
        val downloader = testDownloader(listOf(server.site))
        val target = targetFile()

        val result = withTimeout(20_000) {
            downloader.download(
                testRequestFor(data, chunks = chunks),
                target,
            ).await()
        }

        assertTrue(result is DownloadResult.Success)
        assertArrayEquals(data, target.readBytes())
        // One initial request plus exactly one redo covering only the bad block.
        assertEquals(2, server.requests.size)
        assertTrue(
            server.requests.any {
                it.hasRange && it.rangeStart == blockStart && it.rangeEnd == blockEnd - 1
            },
        )
    }

    @Test
    fun aBlockThatNeverVerifiesFailsTheDownload() = runBlocking {
        val data = testContent(1024 * 1024, seed = 103)
        val chunkSize = 256L * 1024
        val blockStart = chunkSize
        val blockEnd = chunkSize * 2
        val chunks = chunksFor(data, chunkSize)
        val server = site(data)
        // Every request overlapping block 1 serves corrupted bytes, so its hash can
        // never match; after chunkMaxAttempts the download must fail.
        server.corruptOnceRanges = listOf(blockStart until blockEnd)
        server.corruptRequestsRemaining.set(Int.MAX_VALUE)
        val downloader = testDownloader(
            listOf(server.site),
            chunkMaxAttempts = 3,
        )
        val target = targetFile()

        val result = withTimeout(20_000) {
            downloader.download(
                testRequestFor(data, chunks = chunks),
                target,
            ).await()
        }

        assertTrue(result is DownloadResult.IoError)
        assertTrue(
            (result as DownloadResult.IoError).message.contains("chunk 1"),
        )
        // The initial request plus exactly two block-1 redos before giving up.
        assertEquals(
            2,
            server.requests.count { it.rangeStart == blockStart },
        )
    }

    @Test
    fun progressNeverExceedsTheFileSizeWhenARedoOverlaps() = runBlocking {
        val data = testContent(1024 * 1024, seed = 109)
        val chunkSize = 256L * 1024
        val blockStart = chunkSize
        val blockEnd = chunkSize * 2
        val chunks = chunksFor(data, chunkSize)
        val server = site(data)
        server.corruptOnceRanges = listOf(blockStart until blockEnd)
        server.corruptRequestsRemaining.set(1)
        val downloader = testDownloader(listOf(server.site))
        val target = targetFile()

        val session = downloader.download(
            testRequestFor(data, chunks = chunks),
            target,
        )
        val result = withTimeout(30_000) { session.await() }

        assertTrue(result is DownloadResult.Success)
        // The redo segment overlaps the original segment that already covered the
        // block; the reported total must count that coverage once, not twice.
        val last = session.progress.first()
        assertTrue(
            "progress counted overlapping coverage twice: ${last.downloadedBytes} " +
                "of ${data.size}",
            last.downloadedBytes <= data.size.toLong(),
        )
    }

    @Test
    fun aBlockThatFailsVerificationIsNotTrustedOnResume() = runBlocking {
        val data = testContent(1024 * 1024, seed = 113)
        val chunkSize = 256L * 1024
        val blockStart = chunkSize
        val blockEnd = chunkSize * 2
        val chunks = chunksFor(data, chunkSize)
        val server = site(data)
        val downloader = testDownloader(listOf(server.site))
        val target = targetFile()

        // A saved state claims the whole file is covered, but block 1's bytes on
        // disk are wrong — the shape a persisted bad block leaves behind. Resume
        // must hash-check covered blocks instead of trusting the coverage blindly.
        val corrupted = data.copyOf()
        for (i in blockStart.toInt() until blockEnd.toInt()) {
            corrupted[i] = (corrupted[i].toInt() xor 0xFF).toByte()
        }
        File(target.parentFile, target.name + ".part").writeBytes(corrupted)
        File(target.parentFile, target.name + ".part.json").writeText(
            """{"sha256":"${testSha256(data)}","size":${data.size},""" +
                """"segments":[{"s":0,"e":${data.size},"d":${data.size}}]}""",
        )

        val result = withTimeout(30_000) {
            downloader.download(
                testRequestFor(data, chunks = chunks),
                target,
            ).await()
        }

        assertTrue(result is DownloadResult.Success)
        assertArrayEquals(data, target.readBytes())
        // Only the bad block may be fetched again.
        assertEquals(1, server.requests.size)
        assertTrue(
            server.requests[0].hasRange &&
                server.requests[0].rangeStart == blockStart &&
                server.requests[0].rangeEnd == blockEnd - 1,
        )
    }

    @Test
    fun chunksThatDoNotTileTheFileAreRejectedBeforeAnyRequest() = runBlocking {
        val data = testContent(1024 * 1024, seed = 107)
        val server = site(data)
        val downloader = testDownloader(listOf(server.site))
        val target = targetFile()
        val badChunks = DownloadChunks(
            chunkSize = 256L * 1024,
            sha256 = listOf(testSha256(data)), // one hash for a four-block file
        )

        val result = downloader.download(
            testRequestFor(data, chunks = badChunks),
            target,
        ).await()

        assertTrue(result is DownloadResult.IoError)
        assertEquals(0, server.requests.size)
        assertEquals(0, server.accepted.get())
    }

    @Test
    fun cancellingDuringResumeVerificationReturnsPromptly() = runBlocking {
        // A saved state claiming the whole file covered makes resume hash every chunk
        // block before any worker starts. The sparse .part keeps the fixture cheap; the
        // hash pass is what a cancel must interrupt, so the result has to arrive fast.
        val size = 8L * 1024 * 1024 * 1024
        val chunkSize = 4L * 1024 * 1024
        val blockCount = (size / chunkSize).toInt()
        val sha = "a".repeat(64)
        val chunks = DownloadChunks(chunkSize, List(blockCount) { "0".repeat(64) })
        val target = targetFile()
        val partFile = File(target.parentFile, target.name + ".part")
        RandomAccessFile(partFile, "rw").use { it.setLength(size) }
        File(target.parentFile, target.name + ".part.json").writeText(
            """{"sha256":"$sha","size":$size,""" +
                """"segments":[{"s":0,"e":$size,"d":$size}]}""",
        )
        // No server is involved: the download must end inside the verification scan.
        val downloader = testDownloader(
            sites = listOf(DownloadSite("https://example.com/")),
            availableSpaceBytes = { Long.MAX_VALUE },
        )
        val request = DownloadRequest(path = "file.bin", sha256 = sha, size = size, chunks = chunks)

        val session = downloader.download(request, target)
        val started = System.nanoTime()
        session.cancel()
        val result = withTimeout(30_000) { session.await() }
        val elapsedMs = (System.nanoTime() - started) / 1_000_000

        assertTrue(result is DownloadResult.Cancelled)
        assertTrue(
            "resume verification ignored the cancel for ${elapsedMs}ms",
            elapsedMs < 2_000,
        )
    }
}
