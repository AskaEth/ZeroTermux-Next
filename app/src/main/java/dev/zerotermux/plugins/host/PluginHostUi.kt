package dev.zerotermux.plugins.host

import java.io.File

/**
 * The parts of a host call that need the app's user interface. Plugin scripts run
 * without a window, so share, open and pick-file are delegated to an implementation
 * the interface layer supplies; the data layer never starts an activity itself.
 *
 * Every method may throw [HostCallException] with a sentence for the script; any other
 * failure is reported as an internal error. [foreground] tells whether the app can show
 * UI right now — calls that must surface a sheet or picker check it first and answer
 * "the app is not in the foreground" when it is false.
 */
internal interface PluginHostUi {
    /** True while an activity of the app is resumed and may show sheets, dialogs and pickers. */
    val foreground: Boolean

    /** Hands [text] to the system share sheet; returns after the sheet was shown. */
    suspend fun shareText(text: String, title: String?)

    /**
     * Hands the app-readable file at [file] to the system share sheet as a content URI
     * (the implementation's file provider decides which paths it may serve).
     */
    suspend fun shareFile(file: File, title: String?)

    /**
     * Opens [uri] — already filtered through `openablePluginUri` — with the system's
     * handler. Returns false when nothing could open it or the person declined; the
     * implementation may confirm first, so this can wait on the user.
     */
    suspend fun open(uri: String): Boolean

    /**
     * Shows the system file picker and copies the picked document into [destDir] (the
     * plugin's data directory on the host side). Returns what was stored, or null when
     * the person cancelled — a cancel is a normal answer, not an error. The returned
     * [PickedFile.storedName] is a single safe path segment inside [destDir].
     */
    suspend fun pickFile(destDir: File): PickedFile?

    /**
     * Shows the system "create document" picker and writes [file] (a readable file inside
     * the plugin's data directory) to the location the person picks. Returns true when the
     * file was written, or false when the person cancelled.
     */
    suspend fun saveFile(file: File, suggestedName: String?, mimeType: String?): Boolean
}

/** A file [PluginHostUi.pickFile] stored under the plugin's data directory. */
internal data class PickedFile(
    /** The name the file was stored under inside the destination directory. */
    val storedName: String,
    /** The document's display name, when the picker reported one. */
    val displayName: String?,
    val mimeType: String?,
    val sizeBytes: Long,
)
