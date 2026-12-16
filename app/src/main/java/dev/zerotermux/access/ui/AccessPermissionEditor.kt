package dev.zerotermux.access.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import dev.zerotermux.R
import dev.zerotermux.access.AccessLevel
import dev.zerotermux.access.AccessPermission
import dev.zerotermux.access.AccessScope
import dev.zerotermux.access.AccessZone
import dev.zerotermux.ai.AiApproval
import dev.zerotermux.common.ActionTextButton
import dev.zerotermux.common.ChoiceRow
import dev.zerotermux.common.RowGroup
import dev.zerotermux.common.SegmentOption
import dev.zerotermux.common.SegmentedChoice
import dev.zerotermux.common.CheckRow
import dev.zerotermux.common.Reveal
import dev.zerotermux.common.SwitchRow
import dev.zerotermux.common.inactiveWhile
import dev.zerotermux.common.stringResource

/** An environment or SSH host a permission can be limited to: its id and the name people see. */
internal data class AccessObject<Id : Any>(val id: Id, val name: String)

/**
 * The permission editor shared by MCP services, remote access and permission templates: the
 * full-access row (with its warning icon and risk confirmation), one level control per zone,
 * the object scope under the environment and SSH zones, and the command confirmation mode.
 * Full access locks everything below at the top level and dims it. [enabled] false shows the
 * permission without letting it change, for built-in templates.
 */
internal fun LazyListScope.accessPermissionItems(
    permission: AccessPermission,
    environments: List<AccessObject<Long>>,
    sshHosts: List<AccessObject<String>>,
    enabled: Boolean,
    onChange: (AccessPermission) -> Unit,
) {
    item(key = "full-access") {
        FullAccessGroup(permission, enabled, onChange)
    }
    val locked = permission.fullAccess || !enabled
    AccessZone.entries.forEach { zone ->
        item(key = "zone-${zone.name}") {
            ZonePermissionGroup(zone, permission, environments, sshHosts, locked, onChange)
        }
    }
    item(key = "approval") {
        ApprovalPermissionGroup(permission, locked, onChange)
    }
}

/** All permission sections in one column, for blocks that reveal and collapse as a whole. */
@Composable
internal fun AccessPermissionSections(
    permission: AccessPermission,
    environments: List<AccessObject<Long>>,
    sshHosts: List<AccessObject<String>>,
    enabled: Boolean,
    onChange: (AccessPermission) -> Unit,
) {
    val locked = permission.fullAccess || !enabled
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        FullAccessGroup(permission, enabled, onChange)
        AccessZone.entries.forEach { zone ->
            ZonePermissionGroup(zone, permission, environments, sshHosts, locked, onChange)
        }
        ApprovalPermissionGroup(permission, locked, onChange)
    }
}

@Composable
private fun FullAccessGroup(
    permission: AccessPermission,
    enabled: Boolean,
    onChange: (AccessPermission) -> Unit,
) {
    RowGroup(title = null) {
        FullAccessRow(permission.fullAccess, enabled) { onChange(permission.copy(fullAccess = it)) }
    }
}

@Composable
private fun ZonePermissionGroup(
    zone: AccessZone,
    permission: AccessPermission,
    environments: List<AccessObject<Long>>,
    sshHosts: List<AccessObject<String>>,
    locked: Boolean,
    onChange: (AccessPermission) -> Unit,
) {
    RowGroup(stringResource(zone.label), modifier = Modifier.inactiveWhile(locked)) {
        val level = if (permission.fullAccess) AccessLevel.Manage else permission.level(zone)
        SegmentedChoice(
            options = AccessLevel.entries.map { SegmentOption(stringResource(it.label)) },
            selected = level.ordinal,
            onSelect = { index ->
                if (!locked) onChange(permission.copy(zones = permission.zones + (zone to AccessLevel.entries[index])))
            },
            modifier = Modifier.padding(16.dp),
            containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
        )
        Reveal(visible = level != AccessLevel.Unavailable) {
            when (zone) {
                // Full access reaches every object, whatever scope was set before it.
                AccessZone.Environments -> ScopeChoice(
                    scope = if (permission.fullAccess) AccessScope.All else permission.environments,
                    objects = environments,
                    allLabel = stringResource(R.string.access_scope_all_environments),
                    locked = locked,
                ) { onChange(permission.copy(environments = it)) }
                AccessZone.Ssh -> ScopeChoice(
                    scope = if (permission.fullAccess) AccessScope.All else permission.sshHosts,
                    objects = sshHosts,
                    allLabel = stringResource(R.string.access_scope_all_hosts),
                    locked = locked,
                ) { onChange(permission.copy(sshHosts = it)) }
                else -> Unit
            }
        }
    }
}

@Composable
private fun ApprovalPermissionGroup(
    permission: AccessPermission,
    locked: Boolean,
    onChange: (AccessPermission) -> Unit,
) {
    RowGroup(stringResource(R.string.access_approval), modifier = Modifier.inactiveWhile(locked)) {
        val approval = permission.effectiveApproval
        AiApproval.entries.forEach { mode ->
            ChoiceRow(
                label = stringResource(mode.label),
                selected = approval == mode,
                onClick = { if (!locked) onChange(permission.copy(approval = mode)) },
            )
        }
    }
}

@Composable
private fun FullAccessRow(checked: Boolean, enabled: Boolean, onChecked: (Boolean) -> Unit) {
    var confirming by rememberSaveable { mutableStateOf(false) }
    SwitchRow(
        label = stringResource(R.string.access_full_access),
        checked = checked,
        supporting = stringResource(R.string.access_full_access_summary),
        enabled = enabled,
        leading = {
            Icon(painterResource(R.drawable.ic_warning), contentDescription = null, tint = MaterialTheme.colorScheme.error)
        },
        // Turning it on asks first; turning it off narrows access and needs no warning.
        onChecked = { on -> if (on) confirming = true else onChecked(false) },
    )
    if (confirming) FullAccessRiskDialog(onConfirm = { confirming = false; onChecked(true) }, onDismiss = { confirming = false })
}

/** The warning shown before full access is granted: what it allows, accepted with "I understand". */
@Composable
internal fun FullAccessRiskDialog(onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(painterResource(R.drawable.ic_warning), contentDescription = null, tint = MaterialTheme.colorScheme.error) },
        title = { Text(stringResource(R.string.access_full_access_risk_title)) },
        text = { Text(stringResource(R.string.access_full_access_risk_body)) },
        confirmButton = { ActionTextButton(onClick = onConfirm) { Text(stringResource(R.string.access_full_access_accept)) } },
        dismissButton = { ActionTextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
private fun <Id : Any> ScopeChoice(
    scope: AccessScope<Id>,
    objects: List<AccessObject<Id>>,
    allLabel: String,
    locked: Boolean,
    onChange: (AccessScope<Id>) -> Unit,
) {
    Column(Modifier.padding(top = 4.dp), verticalArrangement = Arrangement.spacedBy(0.dp)) {
        ChoiceRow(
            label = allLabel,
            selected = scope is AccessScope.All,
            onClick = { if (!locked) onChange(AccessScope.All) },
        )
        // Choosing "only these" starts from nothing; the person ticks what the client may reach.
        ChoiceRow(
            label = stringResource(R.string.access_scope_selected),
            selected = scope is AccessScope.Selected,
            onClick = { if (!locked && scope !is AccessScope.Selected) onChange(AccessScope.Selected(emptySet())) },
        )
        val selectedIds = (scope as? AccessScope.Selected)?.ids.orEmpty()
        Reveal(visible = scope is AccessScope.Selected) {
            Column {
                objects.forEach { item ->
                    val checked = item.id in selectedIds
                    CheckRow(
                        label = item.name,
                        checked = checked,
                        enabled = !locked,
                        modifier = Modifier.padding(start = 40.dp),
                        onChecked = { on ->
                            onChange(AccessScope.Selected(if (on) selectedIds + item.id else selectedIds - item.id))
                        },
                    )
                }
            }
        }
    }
}

internal val AccessZone.label: Int
    get() = when (this) {
        AccessZone.Environments -> R.string.access_zone_environments
        AccessZone.Sessions -> R.string.access_zone_sessions
        AccessZone.Files -> R.string.access_zone_files
        AccessZone.Ssh -> R.string.access_zone_ssh
        AccessZone.Plugins -> R.string.access_zone_plugins
        AccessZone.Sync -> R.string.access_zone_sync
        AccessZone.RuntimeProfiles -> R.string.access_zone_profiles
        AccessZone.Settings -> R.string.access_zone_settings
    }

internal val AccessLevel.label: Int
    get() = when (this) {
        AccessLevel.Unavailable -> R.string.access_level_none
        AccessLevel.ReadOnly -> R.string.access_level_read
        AccessLevel.Operate -> R.string.access_level_operate
        AccessLevel.Manage -> R.string.access_level_manage
    }
