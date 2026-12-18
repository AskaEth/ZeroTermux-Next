package dev.zerotermux.files.ui

import android.text.format.DateUtils
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.zerotermux.R
import dev.zerotermux.common.BatchActionBar
import dev.zerotermux.common.BatchBarAction
import dev.zerotermux.common.SHORT_UI_TRANSITION_MS
import dev.zerotermux.common.actionCheckbox
import dev.zerotermux.common.actionRow
import dev.zerotermux.common.facts
import dev.zerotermux.common.keepTogether
import dev.zerotermux.common.stringResource
import dev.zerotermux.files.FileEntry
import dev.zerotermux.files.FileKind
import dev.zerotermux.files.FileLocation
import dev.zerotermux.files.FilePane
import dev.zerotermux.files.FileSelection
import dev.zerotermux.files.PaneContent
import dev.zerotermux.files.PaneSide

/** What the Files page asks of the app; every write goes through here. */
internal class FilesPageActions(
    val onOpen: (PaneSide, FileEntry) -> Unit,
    val onToggle: (PaneSide, FileEntry) -> Unit,
    /** Jumps the pane to one of the directories on its path. */
    val onGoTo: (PaneSide, String) -> Unit,
    /** Climbs above /sdcard, asking for root first. */
    val onAskRoot: (PaneSide) -> Unit,
    val onActivate: (PaneSide) -> Unit,
    val onRetry: (PaneSide) -> Unit,
    val onGrantStorage: () -> Unit,
    val onConnect: () -> Unit,
    val onNewFolder: () -> Unit,
    val onCopy: () -> Unit,
    val onMove: () -> Unit,
    val onRename: () -> Unit,
    val onDelete: () -> Unit,
)

/**
 * The two-pane file manager: the phone on the left, the environment or host on the right, both
 * always in view, on a phone as on a tablet, so a copy's source and destination are both seen.
 * Each pane is a card with its place on top: a tap on any part of the path goes back to it.
 * The bar below is the home page's selection bar: copy and move go from the pane holding the
 * selection to the other pane's folder, and a new folder goes into the pane last touched.
 */
@Composable
internal fun FilesPage(
    left: FilePane,
    right: FilePane,
    active: PaneSide,
    selection: FileSelection?,
    actions: FilesPageActions,
    modifier: Modifier = Modifier,
) {
    Column(modifier.fillMaxSize()) {
        Row(
            Modifier.weight(1f).fillMaxWidth().padding(start = 8.dp, end = 8.dp, top = 4.dp, bottom = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            for ((side, pane) in listOf(PaneSide.Left to left, PaneSide.Right to right)) {
                FilePaneCard(
                    pane = pane,
                    side = side,
                    active = side == active,
                    selection = selection,
                    actions = actions,
                    modifier = Modifier.weight(1f),
                )
            }
        }
        val count = selection?.paths?.size ?: 0
        val target = when (selection?.side) {
            PaneSide.Left -> right
            PaneSide.Right -> left
            null -> null
        }
        // The destination must be a listed directory of a tree that takes writes.
        val targetReady = target != null && target.content is PaneContent.Listed && target.directory != null && target.canCreate
        val activePane = if (active == PaneSide.Left) left else right
        BatchActionBar(
            listOf(
                BatchBarAction(R.drawable.ic_copy, stringResource(R.string.files_copy), count > 0 && targetReady, actions.onCopy),
                // The arrow points at the pane the items go to: from the selection, or from the pane
                // last touched while nothing is picked yet.
                BatchBarAction(
                    R.drawable.ic_drive_file_move,
                    stringResource(R.string.files_move),
                    count > 0 && targetReady,
                    actions.onMove,
                    mirrored = (selection?.side ?: active) == PaneSide.Right,
                ),
                BatchBarAction(R.drawable.ic_edit, stringResource(R.string.files_rename), count == 1, actions.onRename),
                BatchBarAction(
                    R.drawable.ic_create_new_folder,
                    stringResource(R.string.files_new_folder),
                    selection == null && activePane.content is PaneContent.Listed && activePane.canCreate,
                    actions.onNewFolder,
                ),
                BatchBarAction(R.drawable.ic_delete, stringResource(R.string.action_delete), count > 0, actions.onDelete, destructive = true),
            ),
        )
    }
}

@Composable
internal fun paneName(pane: FilePane): String =
    pane.name ?: stringResource(R.string.files_phone)

private fun paneIcon(location: FileLocation): Int = when (location) {
    FileLocation.Phone -> R.drawable.ic_smartphone
    is FileLocation.Environment -> R.drawable.ic_terminal
    is FileLocation.SshHost -> R.drawable.ic_server
}

/**
 * One pane as a card. The pane last touched carries the theme color's outline: it is where a
 * new folder goes. A press anywhere in the card makes it the active one without taking the tap.
 */
@Composable
internal fun FilePaneCard(
    pane: FilePane,
    side: PaneSide,
    active: Boolean,
    selection: FileSelection?,
    actions: FilesPageActions,
    modifier: Modifier = Modifier,
    browseOnly: Boolean = false,
) {
    val colors = MaterialTheme.colorScheme
    val outline by animateColorAsState(
        if (active && !browseOnly) colors.primary else Color.Transparent,
        tween(SHORT_UI_TRANSITION_MS),
        label = "pane outline",
    )
    Surface(
        modifier = modifier.fillMaxHeight().pointerInput(side) {
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false)
                actions.onActivate(side)
            }
        },
        shape = RoundedCornerShape(20.dp),
        color = colors.surfaceContainerLow,
        border = BorderStroke(2.dp, outline),
    ) {
        Column(Modifier.fillMaxSize()) {
            PaneHeader(pane, onGoTo = { actions.onGoTo(side, it) }, onAskRoot = { actions.onAskRoot(side) })
            AnimatedContent(
                targetState = pane.content,
                contentKey = { it::class },
                transitionSpec = { fadeIn(tween(SHORT_UI_TRANSITION_MS)) togetherWith fadeOut(tween(SHORT_UI_TRANSITION_MS)) },
                modifier = Modifier.weight(1f).fillMaxWidth(),
                label = "pane content",
            ) { content ->
                when (content) {
                    PaneContent.Loading, PaneContent.Connecting -> PaneMessage { CircularProgressIndicator() }
                    is PaneContent.Listed -> EntryList(
                        content.entries,
                        fixed = content.fixed,
                        selected = selection?.takeIf { it.side == side }?.paths,
                        // While the other pane holds a selection this one is the destination:
                        // its folders still open, nothing in it is picked.
                        otherSelecting = selection != null && selection.side != side,
                        browseOnly = browseOnly,
                        onOpen = { actions.onOpen(side, it) },
                        onToggle = { actions.onToggle(side, it) },
                    )
                    is PaneContent.Failed -> PaneMessage(
                        title = stringResource(R.string.files_list_failed),
                        body = stringResource(failureText(content.failure)),
                        action = stringResource(R.string.retry),
                        onAction = { actions.onRetry(side) },
                    )
                    PaneContent.NeedsStoragePermission -> PaneMessage(
                        title = stringResource(R.string.permission_storage),
                        body = stringResource(R.string.files_storage_body),
                        action = stringResource(R.string.go_to_settings),
                        onAction = actions.onGrantStorage,
                    )
                    is PaneContent.Disconnected -> PaneMessage(
                        title = stringResource(R.string.files_not_connected),
                        body = content.failure?.let { stringResource(failureText(it)) },
                        action = stringResource(R.string.connect),
                        onAction = actions.onConnect,
                    )
                }
            }
        }
    }
}

/**
 * The pane's place: its icon and name, then its path as segments from the tree's top down to the
 * folder shown. Every segment but the last goes back to that folder; on a rooted phone a leading
 * "/" climbs above /sdcard after asking for root. The row scrolls to its end, where the current
 * folder is, when the path is longer than the card.
 */
@Composable
private fun PaneHeader(pane: FilePane, onGoTo: (String) -> Unit, onAskRoot: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 12.dp, bottom = 4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(
                painterResource(paneIcon(pane.location)),
                contentDescription = null,
                tint = colors.primary,
                modifier = Modifier.size(18.dp),
            )
            Text(
                paneName(pane),
                style = MaterialTheme.typography.titleSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false).semantics { heading() },
            )
        }
        val directory = pane.directory
        if (directory != null) {
            val segments = pathSegments(pane.top ?: directory, directory)
            val scroll = rememberScrollState()
            LaunchedEffect(directory) { scroll.scrollTo(scroll.maxValue) }
            Row(
                Modifier.fillMaxWidth().horizontalScroll(scroll).heightIn(min = 40.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (pane.askingRoot) {
                    CircularProgressIndicator(Modifier.padding(end = 8.dp).size(14.dp), strokeWidth = 2.dp)
                } else if (pane.canAskRoot) {
                    PathSegment("/", current = false, onClick = onAskRoot,
                        description = stringResource(R.string.files_open_root))
                    PathSeparator()
                }
                segments.forEachIndexed { index, (label, path) ->
                    if (index > 0) PathSeparator()
                    val last = index == segments.lastIndex
                    PathSegment(label, current = last, onClick = { onGoTo(path) })
                }
            }
        }
    }
}

/**
 * The tree's top as one segment, named by its last folder ("sdcard", "files") or "/" for a root,
 * then one per folder below it, so both panes spell their paths the same way.
 */
private fun pathSegments(top: String, directory: String): List<Pair<String, String>> {
    val result = mutableListOf((top.substringAfterLast('/').ifEmpty { "/" }) to top)
    if (directory == top || !directory.startsWith(top)) return result
    val rest = directory.removePrefix(top).trim('/')
    var path = top
    for (name in rest.split('/').filter { it.isNotEmpty() }) {
        path = if (path == "/") "/$name" else "$path/$name"
        result += name to path
    }
    return result
}

@Composable
private fun PathSegment(label: String, current: Boolean, onClick: () -> Unit, description: String? = null) {
    val colors = MaterialTheme.colorScheme
    Box(
        Modifier.heightIn(min = 40.dp)
            .then(if (current) Modifier else Modifier.actionRow(onClick = onClick))
            .then(if (description != null) Modifier.semantics { contentDescription = description } else Modifier)
            .padding(horizontal = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = if (current) FontWeight.SemiBold else FontWeight.Normal,
            color = if (current) colors.onSurface else colors.primary,
            maxLines = 1,
        )
    }
}

@Composable
private fun PathSeparator() {
    Icon(
        painterResource(R.drawable.ic_chevron),
        contentDescription = null,
        tint = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.size(14.dp),
    )
}

/** A pane state in place of its list, sized for half a phone's width. */
@Composable
private fun PaneMessage(
    title: String? = null,
    body: String? = null,
    action: String? = null,
    onAction: (() -> Unit)? = null,
    content: (@Composable () -> Unit)? = null,
) {
    Column(
        Modifier.fillMaxSize().padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically),
    ) {
        content?.invoke()
        if (title != null) {
            Text(title, style = MaterialTheme.typography.titleSmall, textAlign = TextAlign.Center)
        }
        if (!body.isNullOrEmpty()) {
            Text(
                body,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
        if (action != null && onAction != null) {
            Spacer(Modifier.size(4.dp))
            Button(onClick = onAction) { Text(action, maxLines = 2, textAlign = TextAlign.Center) }
        }
    }
}

@Composable
private fun PaneMessage(content: @Composable () -> Unit) = PaneMessage(title = null, content = content)

@Composable
private fun EntryList(
    entries: List<FileEntry>,
    fixed: Set<String>,
    selected: Set<String>?,
    otherSelecting: Boolean,
    browseOnly: Boolean,
    onOpen: (FileEntry) -> Unit,
    onToggle: (FileEntry) -> Unit,
) {
    if (entries.isEmpty()) {
        PaneMessage(body = stringResource(R.string.files_empty))
        return
    }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = androidx.compose.foundation.layout.PaddingValues(bottom = 8.dp)) {
        items(entries, key = { it.path }) { entry ->
            EntryRow(
                entry,
                selected = selected?.contains(entry.path) == true,
                selectable = !browseOnly && !otherSelecting && !entry.mountPoint && entry.path !in fixed,
                onOpen = { onOpen(entry) },
                onToggle = { onToggle(entry) },
                modifier = Modifier.animateItem(),
            )
        }
    }
}

/**
 * One entry: a tinted icon tile, the name on one line (cut in the middle so the extension stays),
 * and its size or time below. A tap on a folder opens it; a tap on a file, or on any tile, picks
 * the entry, and the tile turns into a check. A long press does nothing of its own.
 */
@Composable
private fun EntryRow(
    entry: FileEntry,
    selected: Boolean,
    selectable: Boolean,
    onOpen: () -> Unit,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val opensAsFolder = entry.kind == FileKind.Directory || entry.linkToDirectory
    val rowClick: (() -> Unit)? = when {
        opensAsFolder -> onOpen
        selectable -> onToggle
        else -> null
    }
    val background by animateColorAsState(
        if (selected) colors.secondaryContainer else Color.Transparent,
        tween(SHORT_UI_TRANSITION_MS),
        label = "entry background",
    )
    val selectLabel = stringResource(R.string.select_item_for, entry.name)
    Row(
        modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp)
            .then(Modifier.padding(vertical = 1.dp))
            .let { base -> if (rowClick != null) base.actionRow(onClick = rowClick) else base }
            .heightIn(min = 48.dp)
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        EntryTile(
            entry,
            selected = selected,
            onClick = if (selectable) onToggle else null,
            description = if (selectable) selectLabel else null,
        )
        Column(Modifier.weight(1f)) {
            Text(
                entry.name,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = if (opensAsFolder) TextOverflow.Ellipsis else TextOverflow.MiddleEllipsis,
            )
            entryFacts(entry)?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/** The icon tile: its color says what the entry is; picked, it shows a check instead. */
@Composable
private fun EntryTile(entry: FileEntry, selected: Boolean, onClick: (() -> Unit)?, description: String?) {
    val colors = MaterialTheme.colorScheme
    val (container, content) = when {
        selected -> colors.primary to colors.onPrimary
        entry.kind == FileKind.Link -> colors.tertiaryContainer to colors.onTertiaryContainer
        entry.kind == FileKind.Directory -> colors.primaryContainer to colors.onPrimaryContainer
        else -> colors.surfaceContainerHighest to colors.onSurfaceVariant
    }
    val tile by animateColorAsState(container, tween(SHORT_UI_TRANSITION_MS), label = "tile")
    Box(
        Modifier.size(36.dp)
            .let { base ->
                if (onClick != null) {
                    base.actionCheckbox(checked = selected, onToggle = onClick)
                        .semantics { contentDescription = description.orEmpty() }
                } else {
                    base
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Surface(shape = RoundedCornerShape(10.dp), color = tile, modifier = Modifier.size(32.dp)) {
            Box(contentAlignment = Alignment.Center) {
                AnimatedContent(targetState = selected, transitionSpec = { fadeIn(tween(SHORT_UI_TRANSITION_MS)) togetherWith fadeOut(tween(SHORT_UI_TRANSITION_MS)) }, label = "tile icon") { checked ->
                    Icon(
                        painterResource(if (checked) R.drawable.ic_check else entryIcon(entry)),
                        contentDescription = null,
                        tint = content,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }
    }
}

private fun entryIcon(entry: FileEntry): Int = when {
    entry.kind == FileKind.Link -> R.drawable.ic_link
    entry.kind == FileKind.Directory -> R.drawable.ic_folder
    else -> R.drawable.ic_file
}

@Composable
private fun entryFacts(entry: FileEntry): String? {
    val context = LocalContext.current
    val time = entry.modifiedAt?.let {
        DateUtils.formatDateTime(
            context, it,
            DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_NUMERIC_DATE or DateUtils.FORMAT_SHOW_TIME,
        )
    }
    return when {
        entry.mountPoint -> stringResource(R.string.files_mount_point)
        entry.kind == FileKind.Link -> stringResource(R.string.files_link_to, keepTogether(entry.linkTarget.orEmpty()))
        entry.kind == FileKind.File -> facts(entry.sizeBytes?.let(::fileSize), time)
        else -> time
    }.takeIf { !it.isNullOrEmpty() }
}
