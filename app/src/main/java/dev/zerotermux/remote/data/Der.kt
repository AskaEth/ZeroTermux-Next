package dev.zerotermux.remote.data

import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.util.Date

/**
 * The tiny DER codec certificate import needs: enough TLV to wrap PKCS#1 and SEC1 keys into
 * PKCS#8, to read an AlgorithmIdentifier's OID, and — in tests — to build self-signed
 * certificates without a crypto library. Encoding follows X.690; decoding reads one TLV at
 * a time and reports offsets, so callers walk structures explicitly instead of a DOM.
 */
internal object Der {

    // --- writing -----------------------------------------------------------

    fun tlv(tag: Int, content: ByteArray): ByteArray {
        val length = encodeLength(content.size)
        return ByteBuffer.allocate(1 + length.size + content.size)
            .put(tag.toByte())
            .put(length)
            .put(content)
            .array()
    }

    fun seq(vararg parts: ByteArray): ByteArray = tlv(TAG_SEQUENCE, concat(parts))

    fun setOf(vararg parts: ByteArray): ByteArray = tlv(TAG_SET, concat(parts))

    fun integer(value: BigInteger): ByteArray {
        var bytes = value.toByteArray()
        // Strip redundant sign-extension bytes, then re-add one 0x00 when the high bit
        // would otherwise read as negative.
        var start = 0
        while (bytes.size - start > 1 &&
            ((bytes[start] == 0.toByte() && bytes[start + 1].toInt() and 0x80 == 0) ||
                (bytes[start] == 0xFF.toByte() && bytes[start + 1].toInt() and 0x80 != 0))
        ) {
            start++
        }
        bytes = bytes.copyOfRange(start, bytes.size)
        if (bytes.isEmpty() || bytes[0].toInt() and 0x80 != 0) {
            bytes = ByteArray(bytes.size + 1).also {
                System.arraycopy(bytes, 0, it, 1, bytes.size)
            }
        }
        return tlv(TAG_INTEGER, bytes)
    }

    fun integer(value: Long): ByteArray = integer(BigInteger.valueOf(value))

    fun integer(int: Int): ByteArray = integer(BigInteger.valueOf(int.toLong()))

    fun octetString(content: ByteArray): ByteArray = tlv(TAG_OCTET_STRING, content)

    fun nullValue(): ByteArray = tlv(TAG_NULL, ByteArray(0))

    fun boolean(value: Boolean): ByteArray = tlv(TAG_BOOLEAN, byteArrayOf(if (value) 0xFF.toByte() else 0))

    fun oid(dotted: String): ByteArray {
        val arcs = dotted.split('.').map { it.toInt() }
        require(arcs.size >= 2) { "bad oid $dotted" }
        val out = mutableListOf<Int>()
        // The first arc packs 40*x+y into one base-128 number and can exceed 127 itself.
        encodeArc(out, arcs[0] * 40 + arcs[1])
        arcs.drop(2).forEach { encodeArc(out, it) }
        return tlv(TAG_OID, out.map { it.toByte() }.toByteArray())
    }

    private fun encodeArc(out: MutableList<Int>, arc: Int) {
        require(arc >= 0) { "negative OID arc" }
        val stack = ArrayDeque<Int>()
        var value = arc
        stack.addFirst(value and 0x7F)
        value = value ushr 7
        while (value > 0) {
            stack.addFirst(0x80 or (value and 0x7F))
            value = value ushr 7
        }
        out += stack
    }

    fun utf8(text: String): ByteArray = tlv(TAG_UTF8_STRING, text.toByteArray(StandardCharsets.UTF_8))

    fun ia5(text: String): ByteArray = tlv(TAG_IA5_STRING, text.toByteArray(StandardCharsets.US_ASCII))

    fun bitString(content: ByteArray): ByteArray =
        tlv(TAG_BIT_STRING, ByteArray(content.size + 1).also {
            System.arraycopy(content, 0, it, 1, content.size)
        })

    /** [n] EXPLICIT: a constructed context tag wrapping a complete inner TLV. */
    fun explicit(context: Int, inner: ByteArray): ByteArray = tlv(TAG_CONTEXT_CONSTRUCTED or context, inner)

    /** [n] primitive context tag with raw content. */
    fun contextPrimitive(context: Int, content: ByteArray): ByteArray =
        tlv(TAG_CONTEXT_PRIMITIVE or context, content)

    /** UTCTime for dates before 2050, GeneralizedTime at and after — what X.509 requires. */
    fun time(date: Date): ByteArray {
        val calendar = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC"))
        calendar.time = date
        val year = calendar.get(java.util.Calendar.YEAR)
        val month = calendar.get(java.util.Calendar.MONTH) + 1
        val day = calendar.get(java.util.Calendar.DAY_OF_MONTH)
        val hour = calendar.get(java.util.Calendar.HOUR_OF_DAY)
        val minute = calendar.get(java.util.Calendar.MINUTE)
        val second = calendar.get(java.util.Calendar.SECOND)
        return if (year < 2050) {
            val text = "%02d%02d%02d%02d%02d%02dZ".format(year % 100, month, day, hour, minute, second)
            tlv(TAG_UTC_TIME, text.toByteArray(StandardCharsets.US_ASCII))
        } else {
            val text = "%04d%02d%02d%02d%02d%02dZ".format(year, month, day, hour, minute, second)
            tlv(TAG_GENERALIZED_TIME, text.toByteArray(StandardCharsets.US_ASCII))
        }
    }

    private fun concat(parts: Array<out ByteArray>): ByteArray {
        var size = 0
        parts.forEach { size += it.size }
        return ByteArray(size).also { out ->
            var pos = 0
            parts.forEach { part ->
                System.arraycopy(part, 0, out, pos, part.size)
                pos += part.size
            }
        }
    }

    private fun encodeLength(size: Int): ByteArray = when {
        size < 0x80 -> byteArrayOf(size.toByte())
        size < 0x100 -> byteArrayOf(0x81.toByte(), size.toByte())
        size < 0x10000 -> byteArrayOf(0x82.toByte(), (size ushr 8).toByte(), size.toByte())
        else -> byteArrayOf(
            0x83.toByte(),
            (size ushr 16).toByte(),
            (size ushr 8).toByte(),
            size.toByte(),
        )
    }

    // --- reading -----------------------------------------------------------

    /** One DER TLV: where it starts, its tag, where content starts and ends, next TLV's offset. */
    internal class Tlv(
        val offset: Int,
        val tag: Int,
        val contentOffset: Int,
        val contentEnd: Int,
        val nextOffset: Int,
    )

    /** Reads the TLV starting at [offset]; throws [IllegalArgumentException] on bad DER. */
    fun readTlv(bytes: ByteArray, offset: Int = 0): Tlv {
        require(offset + 2 <= bytes.size) { "truncated DER" }
        val tag = bytes[offset].toInt() and 0xFF
        var cursor = offset + 1
        var length = bytes[cursor].toInt() and 0xFF
        cursor++
        if (length and 0x80 != 0) {
            val count = length and 0x7F
            require(count in 1..4 && cursor + count <= bytes.size) { "bad DER length" }
            length = 0
            repeat(count) {
                length = (length shl 8) or (bytes[cursor].toInt() and 0xFF)
                cursor++
            }
        }
        require(length >= 0 && cursor + length <= bytes.size) { "truncated DER content" }
        return Tlv(offset, tag, cursor, cursor + length, cursor + length)
    }

    /** The dotted OID inside an OBJECT IDENTIFIER TLV's content bytes. */
    fun oidString(content: ByteArray): String {
        require(content.isNotEmpty()) { "empty OID" }
        val arcs = mutableListOf<Long>()
        var value = 0L
        var openArc = false
        for (byte in content) {
            val b = byte.toInt() and 0xFF
            value = (value shl 7) or (b and 0x7F).toLong()
            if (b and 0x80 != 0) {
                openArc = true
            } else {
                arcs += value
                value = 0
                openArc = false
            }
        }
        require(!openArc) { "truncated OID arc" }
        if (arcs.isEmpty()) return ""
        val first = arcs[0]
        val head = if (first < 40) "0.$first" else if (first < 80) "1.${first - 40}" else "2.${first - 80}"
        return (listOf(head) + arcs.drop(1).map { it.toString() }).joinToString(".")
    }

    /** Content bytes of the TLV at [offset]. */
    fun content(bytes: ByteArray, offset: Int = 0): ByteArray {
        val tlv = readTlv(bytes, offset)
        return bytes.copyOfRange(tlv.contentOffset, tlv.contentEnd)
    }

    /** Every direct child TLV of the SEQUENCE/SET at [offset]. */
    fun children(bytes: ByteArray, offset: Int = 0): List<Tlv> {
        val outer = readTlv(bytes, offset)
        require(outer.tag == TAG_SEQUENCE || outer.tag == TAG_SET) { "not a constructed TLV" }
        val out = mutableListOf<Tlv>()
        var cursor = outer.contentOffset
        while (cursor < outer.contentEnd) {
            val child = readTlv(bytes, cursor)
            out += child
            cursor = child.nextOffset
        }
        return out
    }

    const val TAG_BOOLEAN = 0x01
    const val TAG_INTEGER = 0x02
    const val TAG_BIT_STRING = 0x03
    const val TAG_OCTET_STRING = 0x04
    const val TAG_NULL = 0x05
    const val TAG_OID = 0x06
    const val TAG_UTF8_STRING = 0x0C
    const val TAG_PRINTABLE_STRING = 0x13
    const val TAG_IA5_STRING = 0x16
    const val TAG_UTC_TIME = 0x17
    const val TAG_GENERALIZED_TIME = 0x18
    const val TAG_SEQUENCE = 0x30
    const val TAG_SET = 0x31
    const val TAG_CONTEXT_PRIMITIVE = 0x80
    const val TAG_CONTEXT_CONSTRUCTED = 0xA0
}
