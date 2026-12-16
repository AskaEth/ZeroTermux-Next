package dev.zerotermux.environment.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBarDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.zerotermux.R
import dev.zerotermux.common.ActionTextButton
import dev.zerotermux.common.AppIcon
import dev.zerotermux.common.INLINE_ICON_SIZE
import dev.zerotermux.common.BOTTOM_BAR_HEIGHT
import dev.zerotermux.common.stringResource

private class BatchAction(val icon: Int, val label: String, val enabled: Boolean, val onClick: () -> Unit, val color: Color)

/**
 * The selection bar that takes the tab bar's place. It keeps the tab bar's height whatever the
 * language and font size, so a list scrolled to its end does not move when the two swap: the five
 * actions share the width equally, and when a label no longer fits beside its icon every action
 * puts its icon above its label, as the tab bar does.
 */
@Composable
internal fun EnvironmentBatchBar(
    canStart: Boolean,
    canStop: Boolean,
    canExport: Boolean,
    canClone: Boolean,
    canDelete: Boolean,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onExport: () -> Unit,
    onClone: () -> Unit,
    onDelete: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val actions = listOf(
        BatchAction(R.drawable.ic_play, stringResource(R.string.start), canStart, onStart, colors.primary),
        BatchAction(R.drawable.ic_stop, stringResource(R.string.stop), canStop, onStop, colors.primary),
        BatchAction(R.drawable.ic_export, stringResource(R.string.action_export), canExport, onExport, colors.primary),
        BatchAction(R.drawable.ic_copy, stringResource(R.string.action_clone), canClone, onClone, colors.primary),
        BatchAction(R.drawable.ic_delete, stringResource(R.string.action_delete), canDelete, onDelete, colors.error),
    )
    val style = MaterialTheme.typography.labelLarge
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    Surface(color = colors.surfaceContainer) {
        BoxWithConstraints(
            Modifier.fillMaxWidth().windowInsetsPadding(NavigationBarDefaults.windowInsets)
                .height(BOTTOM_BAR_HEIGHT).padding(horizontal = 8.dp, vertical = 4.dp),
        ) {
            val slot = maxWidth / actions.size
            // Beside its icon a label has the slot less the icon, the gap and the button's padding.
            val inlineSpace = with(density) { (slot - 24.dp - 6.dp - 16.dp).roundToPx() }
            val inline = actions.all {
                measurer.measure(it.label, style.copy(fontWeight = FontWeight.Medium), softWrap = false).size.width <= inlineSpace
            }
            Row(Modifier.fillMaxWidth().fillMaxHeight()) {
                actions.forEach { action ->
                    ActionTextButton(
                        onClick = action.onClick,
                        enabled = action.enabled,
                        contentColor = action.color,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        modifier = Modifier.weight(1f).fillMaxHeight(),
                    ) {
                        if (inline) {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                AppIcon(action.icon, modifier = Modifier.size(INLINE_ICON_SIZE))
                                Text(action.label, style = style, maxLines = 1)
                            }
                        } else {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                AppIcon(action.icon, modifier = Modifier.size(INLINE_ICON_SIZE))
                                Text(
                                    action.label,
                                    style = MaterialTheme.typography.labelMedium,
                                    maxLines = 1,
                                    textAlign = TextAlign.Center,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
