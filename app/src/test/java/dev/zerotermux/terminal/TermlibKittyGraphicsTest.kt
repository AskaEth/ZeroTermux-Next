package dev.zerotermux.terminal

import org.connectbot.terminal.ImagePlacement
import org.connectbot.terminal.InlineImageLimits
import org.connectbot.terminal.InlineImageProtocol
import org.connectbot.terminal.InlineImageStore
import org.connectbot.terminal.KittyFeatureQuery
import org.connectbot.terminal.TermRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Covers the two Kitty Graphics Protocol gaps fixed by
 * upstream/patches/termlib/04-kitty-graphics-gaps.patch: the a=q feature query
 * (e= key) that used to die on `EINVAL:missing image payload`, and image history
 * trimming that ignored the configured scrollback limit. The protocol classes
 * are internal to this module and free of Android calls on these paths, so they
 * run on the plain JVM like TermlibScrollbackTest.
 */
class TermlibKittyGraphicsTest {

    // region KittyFeatureQuery: pure echo rules

    @Test
    fun featureQueryEchoesTheSpecExample() {
        // \e_Ga=q,i=31,e=T,U=1,C=1\e\\ must report e=T plus the supported keys.
        assertEquals(
            listOf("e=T", "C=1", "U=1"),
            KittyFeatureQuery.keys("T", mapOf("U" to "1", "C" to "1"), 16384),
        )
    }

    @Test
    fun featureQueryNeverReportsRefusedTransportsOrChunking() {
        // t=f/t=t/t=s are deliberately refused and m/q are never reported.
        val refused = mapOf("t" to "f", "m" to "1", "q" to "2", "S" to "100", "O" to "0", "N" to "1")
        for (action in listOf("t", "T", "q", "f")) {
            assertEquals(listOf("e=$action"), KittyFeatureQuery.keys(action, refused, 16384))
        }
    }

    @Test
    fun featureQueryReportsOnlySupportedTransmitValues() {
        assertEquals(
            listOf("e=t", "t=d", "o=z", "f=32", "s=10", "v=20"),
            KittyFeatureQuery.keys("t", mapOf("t" to "d", "o" to "z", "f" to "32", "s" to "10", "v" to "20"), 16384),
        )
        assertEquals(listOf("e=f", "f=24"), KittyFeatureQuery.keys("f", mapOf("f" to "24"), 16384))
        assertEquals(listOf("e=f", "f=100"), KittyFeatureQuery.keys("f", mapOf("f" to "100"), 16384))
        // f=8/f=16 indexed formats are not implemented and must not be claimed.
        assertEquals(listOf("e=f"), KittyFeatureQuery.keys("f", mapOf("f" to "8"), 16384))
        assertEquals(listOf("e=f"), KittyFeatureQuery.keys("f", mapOf("f" to "16"), 16384))
        // s/v beyond the store's dimension limit are not reported.
        assertEquals(listOf("e=t"), KittyFeatureQuery.keys("t", mapOf("s" to "20000"), 16384))
    }

    @Test
    fun featureQueryCoversPlacementFrameDeleteAnimationAndComposeKeys() {
        val placement = mapOf(
            "p" to "5", "x" to "1", "w" to "2", "X" to "3", "c" to "4",
            "C" to "1", "U" to "1", "z" to "-1", "P" to "7", "Q" to "8", "H" to "9", "V" to "-2",
        )
        val placementKeys = listOf("x=1", "w=2", "X=3", "c=4", "C=1", "U=1", "z=-1", "P=7", "Q=8", "H=9", "V=-2")
        // p is skipped: the reply already carries it among the placement identifiers.
        assertEquals(listOf("e=T") + placementKeys, KittyFeatureQuery.keys("T", placement, 16384))
        assertEquals(listOf("e=p") + placementKeys, KittyFeatureQuery.keys("p", placement, 16384))
        assertEquals(
            listOf("e=f", "x=1", "c=2", "r=3", "z=-1", "X=1", "Y=255"),
            KittyFeatureQuery.keys("f", mapOf("x" to "1", "c" to "2", "r" to "3", "z" to "-1", "X" to "1", "Y" to "255"), 16384),
        )
        assertEquals(
            listOf("e=d", "d=i", "x=3", "y=4", "z=-1"),
            KittyFeatureQuery.keys("d", mapOf("d" to "i", "x" to "3", "y" to "4", "z" to "-1"), 16384),
        )
        // d=r reads x/y as an image id range; d=f reads r as the frame number.
        assertEquals(
            listOf("e=d", "d=r", "x=10", "y=20"),
            KittyFeatureQuery.keys("d", mapOf("d" to "r", "x" to "10", "y" to "20"), 16384),
        )
        assertEquals(
            listOf("e=d", "d=f", "r=2"),
            KittyFeatureQuery.keys("d", mapOf("d" to "f", "r" to "2"), 16384),
        )
        assertEquals(listOf("e=d", "d=I"), KittyFeatureQuery.keys("d", mapOf("d" to "I"), 16384))
        assertEquals(
            listOf("e=a", "s=2", "v=3", "r=1", "c=4", "z=-1"),
            KittyFeatureQuery.keys("a", mapOf("s" to "2", "v" to "3", "r" to "1", "c" to "4", "z" to "-1"), 16384),
        )
        assertEquals(listOf("e=a"), KittyFeatureQuery.keys("a", mapOf("s" to "9"), 16384))
        assertEquals(
            listOf("e=c", "r=1", "c=2", "x=3", "y=4", "w=5", "h=6", "X=7", "Y=8", "C=1"),
            KittyFeatureQuery.keys(
                "c",
                mapOf("r" to "1", "c" to "2", "x" to "3", "y" to "4", "w" to "5", "h" to "6", "X" to "7", "Y" to "8", "C" to "1"),
                16384,
            ),
        )
    }

    @Test
    fun featureQueryRejectsUnsupportedOrMalformedActions() {
        assertTrue(KittyFeatureQuery.keys("z", emptyMap(), 16384).isEmpty())
        assertTrue(KittyFeatureQuery.keys("TU", emptyMap(), 16384).isEmpty())
        assertTrue(KittyFeatureQuery.keys("", emptyMap(), 16384).isEmpty())
        assertTrue(KittyFeatureQuery.keys(null, emptyMap(), 16384).isEmpty())
    }

    // endregion

    // region InlineImageProtocol: feature queries over the wire

    private fun wire(): Pair<InlineImageProtocol, MutableList<String>> {
        val replies = mutableListOf<String>()
        val protocol = InlineImageProtocol(
            InlineImageStore(InlineImageLimits()),
            { replies.add(String(it, Charsets.US_ASCII)) },
            { _, _, _ -> },
        )
        return protocol to replies
    }

    private fun send(protocol: InlineImageProtocol, command: String) {
        protocol.accept(true, command.toByteArray(Charsets.US_ASCII), true, true, 0, 0)
    }

    @Test
    fun featureQueryWithoutPayloadIsAnsweredNotRejected() {
        val (protocol, replies) = wire()
        send(protocol, "Ga=q,i=31,e=T,U=1,C=1")
        assertEquals(listOf("\u001b_Gi=31,e=T,C=1,U=1;OK\u001b\\"), replies)
    }

    @Test
    fun featureQueryOmitsUnsupportedValues() {
        val (protocol, replies) = wire()
        // The deliberately refused transports and unsupported pixel formats.
        send(protocol, "Ga=q,i=40,e=t,t=f")
        send(protocol, "Ga=q,i=41,e=t,t=t")
        send(protocol, "Ga=q,i=42,e=t,t=s")
        send(protocol, "Ga=q,i=43,e=f,f=8")
        send(protocol, "Ga=q,i=44,e=f,f=16")
        // Supported values are echoed; m and q never are.
        send(protocol, "Ga=q,i=45,e=T,f=32,t=d,o=z,s=10,v=20,m=0,q=0")
        assertEquals(
            listOf(
                "\u001b_Gi=40,e=t;OK\u001b\\",
                "\u001b_Gi=41,e=t;OK\u001b\\",
                "\u001b_Gi=42,e=t;OK\u001b\\",
                "\u001b_Gi=43,e=f;OK\u001b\\",
                "\u001b_Gi=44,e=f;OK\u001b\\",
                "\u001b_Gi=45,e=T,t=d,o=z,f=32,s=10,v=20;OK\u001b\\",
            ),
            replies,
        )
    }

    @Test
    fun featureQueryIgnoresAnyPayload() {
        val (protocol, replies) = wire()
        send(protocol, "Ga=q,i=46,e=f;QUJD")
        assertEquals(listOf("\u001b_Gi=46,e=f;OK\u001b\\"), replies)
    }

    @Test
    fun featureQueryWithChunkingFlagStillAnswers() {
        val (protocol, replies) = wire()
        // m is meaningless without a payload; the query must still be answered.
        send(protocol, "Ga=q,i=47,m=1,e=T,U=1")
        assertEquals(listOf("\u001b_Gi=47,e=T,U=1;OK\u001b\\"), replies)
    }

    @Test
    fun classicImageQueryWithPayloadStillAnswersOk() {
        val (protocol, replies) = wire()
        send(protocol, "Gi=31,s=1,v=1,a=q,t=d,f=24;AAAA")
        assertEquals(listOf("\u001b_Gi=31;OK\u001b\\"), replies)
    }

    @Test
    fun featureQueryDoesNotDisturbAChunkedUpload() {
        val (protocol, replies) = wire()
        // Open a chunked a=q upload; m=1 keeps it open past this fragment.
        send(protocol, "Ga=q,i=50,m=1,f=24,s=1,v=1;QUJD")
        // A feature query arriving mid-transfer must neither consume the
        // partial upload nor abort it.
        send(protocol, "Ga=q,i=51,e=T,U=1")
        // The closing chunk completes the original query upload.
        send(protocol, "Gm=0;")
        assertEquals(
            listOf("\u001b_Gi=51,e=T,U=1;OK\u001b\\", "\u001b_Gi=50;OK\u001b\\"),
            replies,
        )
    }

    // endregion

    // region InlineImageStore: history trimming follows the scrollback limit

    @Suppress("DEPRECATION")
    private val unsafe = sun.misc.Unsafe::class.java.getDeclaredField("theUnsafe").run {
        isAccessible = true
        get(null) as sun.misc.Unsafe
    }

    /**
     * ImagePlacement's constructor needs an ImageAsset and an android.graphics.Rect,
     * neither of which exists on the JVM; the fields scroll()/trimHistory() read
     * are plain ints, so allocate the instance without running the constructor.
     */
    private fun placement(top: Int, height: Int = 2): ImagePlacement {
        val placement = unsafe.allocateInstance(ImagePlacement::class.java) as ImagePlacement
        placement.top = top
        placement.left = 0
        placement.width = 1
        placement.height = height
        placement.coverage = mutableListOf()
        return placement
    }

    @Test
    fun scrollKeepsPlacementsWithinACustomHistoryLimit() {
        val store = InlineImageStore(InlineImageLimits())
        val withinCustom = placement(top = -1500) // beyond the old 1000 cap, inside 5000
        val beyondCustom = placement(top = -6000) // beyond 5000
        store.placements.addAll(listOf(withinCustom, beyondCustom))
        store.scroll(TermRect(0, store.rows, 0, store.cols), down = 1, right = 0, historyLines = 5000)
        assertTrue(store.placements.contains(withinCustom))
        assertFalse(store.placements.contains(beyondCustom))
    }

    @Test
    fun scrollStillTrimsAtTheDefaultLimit() {
        val store = InlineImageStore(InlineImageLimits())
        val beyondDefault = placement(top = -1500)
        store.placements.add(beyondDefault)
        store.scroll(TermRect(0, store.rows, 0, store.cols), down = 1, right = 0, historyLines = 1000)
        assertFalse(store.placements.contains(beyondDefault))
    }

    // endregion
}
