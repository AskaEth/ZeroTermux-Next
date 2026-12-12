package dev.zerotermux.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The batch export turns the picked tree URI into the tree-document URI
 * DocumentsContract.createDocument accepts. The bare tree form is rejected provider-side
 * ("Invalid URI") and the plain /document/ form is outside the tree grant — both made
 * every batch export report "Exported 0 of N".
 */
class ExportFolderDocumentUriTest {

    @Test
    fun treeUriBecomesTheFolderDocumentUriThroughTheTree() {
        assertEquals(
            "content://com.android.externalstorage.documents/tree/" +
                "primary%3ADownload%2Fztbatch/document/primary%3ADownload%2Fztbatch",
            exportFolderDocumentUri(
                "content://com.android.externalstorage.documents/tree/" +
                    "primary%3ADownload%2Fztbatch",
            ),
        )
    }

    @Test
    fun nestedAndEncodedDocIdsMoveOverUnchanged() {
        // The docId is already percent-encoded inside the tree URI; it must reach the
        // document URI byte-for-byte or the provider resolves a different folder.
        assertEquals(
            "content://com.android.externalstorage.documents/tree/" +
                "primary%3AAndroid%2Fdata%2Fcom.example%2Ffiles%2FMy%20Docs" +
                "/document/primary%3AAndroid%2Fdata%2Fcom.example%2Ffiles%2FMy%20Docs",
            exportFolderDocumentUri(
                "content://com.android.externalstorage.documents/tree/" +
                    "primary%3AAndroid%2Fdata%2Fcom.example%2Ffiles%2FMy%20Docs",
            ),
        )
    }

    @Test
    fun anythingButASingleSegmentTreeUriHasNoFolderDocument() {
        // The single-export pick is a document URI already; foreign schemes and
        // malformed tree paths cannot name a folder to create documents in.
        assertNull(
            exportFolderDocumentUri(
                "content://com.android.externalstorage.documents/document/primary%3ADownload",
            ),
        )
        assertNull(exportFolderDocumentUri("file:///sdcard/Download"))
        assertNull(exportFolderDocumentUri("content://com.android.externalstorage.documents/tree/"))
        assertNull(
            exportFolderDocumentUri(
                "content://com.android.externalstorage.documents/tree/primary%3ADownload/extra",
            ),
        )
    }
}
