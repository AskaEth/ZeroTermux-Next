package dev.zerotermux.app

import dev.zerotermux.plugins.PluginDownloadFailure
import dev.zerotermux.plugins.PluginDownloadState
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The confirm page belongs to the package it shows; a second Ready download must wait. */
class PluginImportHandoffTest {

    private fun ready(id: String) =
        id to PluginDownloadState.Ready(File("downloads/$id.ztplugin"), installScope = null)

    private fun downloading(id: String) =
        id to PluginDownloadState.Downloading(downloadedBytes = 1, totalBytes = 10)

    private fun failed(id: String) =
        id to PluginDownloadState.Failed(PluginDownloadFailure.Failed)

    @Test
    fun noHandoffWhileTheConfirmPageIsAlreadyOpen() {
        // Two downloads finished; the page is open on the first one's confirm. The
        // second must not take it over — before the gate it replaced pendingPluginImport
        // and left the first package's file orphaned.
        val states = linkedMapOf(ready("a"), ready("b"))
        assertNull(pluginImportHandoff(states, importPageOpen = true))
    }

    @Test
    fun firstFinishedDownloadHandsOffWhenThePageIsFree() {
        val states = linkedMapOf(ready("a"), ready("b"))
        assertEquals("a", pluginImportHandoff(states, importPageOpen = false)?.first)
    }

    @Test
    fun onlyFinishedDownloadsAreCandidates() {
        val states = linkedMapOf(downloading("a"), failed("b"))
        assertNull(pluginImportHandoff(states, importPageOpen = false))
    }
}
