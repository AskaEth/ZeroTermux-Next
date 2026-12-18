package dev.zerotermux.files

/** The two panes of the Files page: the phone on the left, the environment or host on the right. */
internal enum class PaneSide { Left, Right }

/** What one pane's list area shows. */
internal sealed interface PaneContent {
    data object Loading : PaneContent

    /** [fixed] holds the entries the tree does not let change (Termux's home and usr). */
    data class Listed(val entries: List<FileEntry>, val fixed: Set<String> = emptySet()) : PaneContent

    /** The directory could not be listed; the pane offers a retry. */
    data class Failed(val failure: FileFailure) : PaneContent

    /** The phone pane without “All files access”: the pane offers to grant it. */
    data object NeedsStoragePermission : PaneContent

    /** An SSH host whose sign-in is under way in the authentication dialog. */
    data object Connecting : PaneContent

    /** An SSH host with no connection: never signed in, cancelled, or dropped. */
    data class Disconnected(val failure: FileFailure?) : PaneContent
}

/**
 * One pane as the page draws it. [name] is the environment's or host's display name, null for
 * the phone. [directory] is null until the tree has answered where it starts. [canAskRoot] marks
 * the phone pane on a device whose root has not been granted yet: its path starts with "/", which
 * asks for it. [askingRoot] holds while that request is open.
 */
internal data class FilePane(
    val location: FileLocation,
    val name: String?,
    val directory: String?,
    /** The highest directory the tree shows, where its path starts. */
    val top: String? = null,
    val canAskRoot: Boolean = false,
    /** Whether a folder can be made in [directory]. */
    val canCreate: Boolean = true,
    val askingRoot: Boolean = false,
    /** The tree is read through su, so writes may land as root. */
    val throughRoot: Boolean = false,
    /** Why the last climb above /sdcard did not happen; shown until dismissed. */
    val rootRefusal: RootAnswer? = null,
    val content: PaneContent,
)

/** How a request for root to climb above /sdcard ended. */
internal sealed interface RootAnswer {
    data object Granted : RootAnswer

    data object Refused : RootAnswer

    /** su only appears once the manager lists the app; asking through su would show nothing. */
    data class GrantInManager(val managerName: String) : RootAnswer
}

/** The selected entries of one pane; only one pane is in selection at a time. */
internal data class FileSelection(val side: PaneSide, val paths: Set<String>)

internal enum class FileJobKind { Copy, Move, Delete, MakeDirectory, Rename, Send }

/** A running or finished operation, shown in a dialog above the page. */
internal sealed interface FileJob {
    val kind: FileJobKind

    data class Running(override val kind: FileJobKind, val progress: TransferProgress) : FileJob

    /** The transfer waits for a choice about [name], which already exists at the destination. */
    data class Conflict(override val kind: FileJobKind, val name: String, val directory: Boolean) : FileJob

    /** Only failures and partial results stay on screen; a clean success just refreshes the panes. */
    data class Finished(override val kind: FileJobKind, val result: TransferResult) : FileJob
}
