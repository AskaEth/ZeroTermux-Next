package dev.zerotermux.terminal

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.zerotermux.R
import dev.zerotermux.common.actionRow

/**
 * Pill selection toolbar shown above or below a terminal selection. Keeps the two most frequent
 * actions (Copy and Paste) one tap away in a compact horizontal strip so handles and surrounding
 * output stay visible, adapts to light and dark themes through [MaterialTheme.colorScheme], and
 * folds secondary actions into an overflow menu.
 */
@Composable
internal fun TerminalSelectionBar(
    copyLabel: String,
    pasteLabel: String,
    moreLabel: String,
    selectAllLabel: String,
    selectAllVisibleLabel: String,
    shareLabel: String,
    selectionModeLabel: String,
    onCopy: () -> Unit,
    onPaste: (() -> Unit)?,
    onSelectAll: () -> Unit,
    onSelectAllVisible: () -> Unit,
    onShare: () -> Unit,
    onToggleSelectionMode: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var overflowExpanded by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme

    Surface(
        modifier = modifier,
        shape = CircleShape,
        color = colors.surfaceContainerHigh,
        contentColor = colors.onSurface,
        border = BorderStroke(1.dp, colors.outlineVariant),
        shadowElevation = 6.dp,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            SelectionBarAction(label = copyLabel, contentColor = colors.onSurface, onClick = onCopy)
            if (onPaste != null) {
                VerticalDivider(
                    modifier = Modifier.heightIn(min = 20.dp).padding(vertical = 12.dp),
                    color = colors.outlineVariant,
                )
                SelectionBarAction(label = pasteLabel, contentColor = colors.onSurface, onClick = onPaste)
            }
            VerticalDivider(
                modifier = Modifier.heightIn(min = 20.dp).padding(vertical = 12.dp),
                color = colors.outlineVariant,
            )
            Box {
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .actionRow(
                            onClickLabel = moreLabel,
                            shape = CircleShape,
                            inset = PaddingValues(2.dp),
                            onClick = { overflowExpanded = true },
                        )
                        .semantics {
                            role = Role.Button
                            contentDescription = moreLabel
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_more_vert),
                        contentDescription = null,
                        tint = colors.onSurface,
                        modifier = Modifier.size(20.dp),
                    )
                }

                DropdownMenu(
                    expanded = overflowExpanded,
                    onDismissRequest = { overflowExpanded = false },
                    containerColor = colors.surfaceContainerHigh,
                ) {
                    DropdownMenuItem(
                        text = { Text(selectAllLabel, color = colors.onSurface) },
                        onClick = {
                            overflowExpanded = false
                            onSelectAll()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(selectAllVisibleLabel, color = colors.onSurface) },
                        onClick = {
                            overflowExpanded = false
                            onSelectAllVisible()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(shareLabel, color = colors.onSurface) },
                        onClick = {
                            overflowExpanded = false
                            onShare()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(selectionModeLabel, color = colors.onSurface) },
                        onClick = {
                            // Keep open so cycling between character, word and line stays one tap.
                            onToggleSelectionMode()
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun SelectionBarAction(
    label: String,
    contentColor: androidx.compose.ui.graphics.Color,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .heightIn(min = 48.dp)
            .actionRow(
                onClickLabel = label,
                shape = CircleShape,
                inset = PaddingValues(2.dp),
                onClick = onClick,
            )
            .padding(horizontal = 16.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            color = contentColor,
            maxLines = 1,
        )
    }
}
