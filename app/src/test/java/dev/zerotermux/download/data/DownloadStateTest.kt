package dev.zerotermux.download.data

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Resume-time block re-verification must stay answerable to the download's stop signal. */
class DownloadStateTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun blockVerificationStopsWhenTheDownloadIsStopped() {
        // The whole file is claimed covered, so every block gets hashed; throwing from
        // checkActive on the third block must end the scan instead of running all 64.
        val partFile = File(temporaryFolder.root, "part.bin")
        partFile.writeBytes(ByteArray(64 * 1024))
        var checks = 0

        try {
            rejectedBlockRanges(
                covered = listOf(0L to partFile.length().toLong()),
                chunkSize = 1024L,
                expectedSha256 = List(64) { "0".repeat(64) },
                fileSize = partFile.length().toLong(),
                partFile = partFile,
            ) {
                checks++
                if (checks == 3) throw AbortDownload()
            }
            fail("the stop check must abort the scan")
        } catch (e: AbortDownload) {
            // expected
        }

        assertEquals("the scan must stop at the third block, not run all 64", 3, checks)
    }

    @Test
    fun blockVerificationWithoutAStopCheckScansEveryCoveredBlock() {
        val partFile = File(temporaryFolder.root, "part.bin")
        partFile.writeBytes(ByteArray(4 * 1024))
        var checks = 0

        val rejected = rejectedBlockRanges(
            covered = listOf(0L to partFile.length().toLong()),
            chunkSize = 1024L,
            expectedSha256 = List(4) { "0".repeat(64) },
            fileSize = partFile.length().toLong(),
            partFile = partFile,
        ) {
            checks++
        }

        assertEquals(4, checks)
        // Zero bytes never hash to the zero hex string, so every block is rejected.
        assertEquals(4, rejected.size)
        assertTrue(rejected.all { it.first % 1024L == 0L })
    }
}
