package dev.zerotermux.runtime

import dev.zerotermux.runtime.data.elfArchitecture
import org.junit.Assert.assertEquals
import org.junit.Test

class LegacyBackupTest {

    @Test
    fun readsElfMachineForEachArchitecture() {
        assertEquals(ElfArchitecture.Arm64, elfArchitecture(elfHeader(2, 1, 183)))
        assertEquals(ElfArchitecture.Arm, elfArchitecture(elfHeader(1, 1, 40)))
        assertEquals(ElfArchitecture.X86_64, elfArchitecture(elfHeader(2, 1, 62)))
        assertEquals(ElfArchitecture.X86, elfArchitecture(elfHeader(1, 1, 3)))
    }

    @Test
    fun readsBigEndianElfHeaders() {
        assertEquals(ElfArchitecture.Arm64, elfArchitecture(elfHeader(2, 2, 183)))
        assertEquals(ElfArchitecture.Arm, elfArchitecture(elfHeader(1, 2, 40)))
        assertEquals(ElfArchitecture.X86_64, elfArchitecture(elfHeader(2, 2, 62)))
        assertEquals(ElfArchitecture.X86, elfArchitecture(elfHeader(1, 2, 3)))
    }

    @Test
    fun reportsUnknownForNonElfHeaders() {
        assertEquals(ElfArchitecture.Unknown, elfArchitecture(ByteArray(64)))
        assertEquals(ElfArchitecture.Unknown, elfArchitecture("not an elf header".toByteArray()))
        assertEquals(ElfArchitecture.Unknown, elfArchitecture(ByteArray(10)))
    }

    @Test
    fun reportsUnknownForMalformedOrUnsupportedElves() {
        assertEquals(ElfArchitecture.Unknown, elfArchitecture(elfHeader(0, 1, 183)))
        assertEquals(ElfArchitecture.Unknown, elfArchitecture(elfHeader(2, 0, 183)))
        assertEquals(ElfArchitecture.Unknown, elfArchitecture(elfHeader(2, 3, 183)))
        assertEquals(ElfArchitecture.Unknown, elfArchitecture(elfHeader(2, 1, 8)))
        assertEquals(ElfArchitecture.Unknown, elfArchitecture(elfHeader(2, 1, 243)))
    }

    private fun elfHeader(elfClass: Int, byteOrder: Int, machine: Int): ByteArray {
        val header = ByteArray(64)
        header[0] = 0x7F.toByte()
        header[1] = 'E'.code.toByte()
        header[2] = 'L'.code.toByte()
        header[3] = 'F'.code.toByte()
        header[4] = elfClass.toByte()
        header[5] = byteOrder.toByte()
        header[6] = 1
        if (byteOrder == 1) {
            header[18] = (machine and 0xFF).toByte()
            header[19] = (machine shr 8).toByte()
        } else {
            header[18] = (machine shr 8).toByte()
            header[19] = (machine and 0xFF).toByte()
        }
        return header
    }
}
