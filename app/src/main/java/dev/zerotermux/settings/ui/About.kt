package dev.zerotermux.settings.ui

import dev.zerotermux.common.rememberCopyConfirmation
import dev.zerotermux.common.SHORT_UI_TRANSITION_MS
import dev.zerotermux.common.StateSwap
import androidx.compose.animation.togetherWith
import androidx.compose.animation.fadeOut
import androidx.compose.animation.fadeIn
import androidx.compose.animation.core.tween
import androidx.compose.animation.AnimatedContent
import androidx.core.net.toUri
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import dev.zerotermux.BuildConfig
import dev.zerotermux.R
import dev.zerotermux.common.AppActionRow
import dev.zerotermux.common.CenteredList
import dev.zerotermux.common.AppIcon
import dev.zerotermux.common.TRAILING_ICON_SIZE
import dev.zerotermux.common.RowGroup
import dev.zerotermux.common.SectionHeading
import dev.zerotermux.common.facts
import dev.zerotermux.common.stringResource
import dev.zerotermux.settings.LicenseComponent
import dev.zerotermux.settings.LicenseText

private fun Context.openLink(url: String) = startActivity(Intent(Intent.ACTION_VIEW, url.toUri()))

/** Manifest text resolves to Chinese only when the app runs in a Chinese locale. */
@Composable
private fun LicenseText.resolved(): String {
    val isZh = LocalConfiguration.current.locales[0]?.language?.startsWith("zh") == true
    return resolve(isZh)
}

private fun linkDetail(url: String): String = url.removePrefix("https://").removePrefix("http://")

@Composable
internal fun AboutPage(
    onLicenses: () -> Unit,
    onCommunity: () -> Unit,
    modifier: Modifier = Modifier,
    /** The update row, built where the update state lives; null in builds that never check. */
    update: (@Composable () -> Unit)? = null,
) {
    val context = LocalContext.current
    CenteredList(modifier) {
        item(key = "identity") {
            Row(
                Modifier.padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // The launcher icon's foreground, enlarged past the box so its artwork fills 56 dp.
                Box(Modifier.size(56.dp), contentAlignment = Alignment.Center) {
                    androidx.compose.foundation.Image(
                        androidx.compose.ui.res.painterResource(R.drawable.ic_launcher_foreground),
                        contentDescription = null,
                        modifier = Modifier.requiredSize(108.dp),
                    )
                }
                Column {
                    SectionHeading(stringResource(R.string.app_name), style = MaterialTheme.typography.headlineSmall)
                    Text(
                        stringResource(R.string.version_name, BuildConfig.VERSION_NAME),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        if (update != null) {
            item(key = "update") { RowGroup(title = null) { update() } }
        }
        item(key = "summary") {
            Text(
                stringResource(R.string.about_summary),
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        item(key = "links") {
            RowGroup(title = null) {
                LinkRow(
                    stringResource(R.string.source_code),
                    "github.com/ZeroTermuxDev/ZeroTermux-Next",
                    R.drawable.ic_open_in_new,
                ) { context.openLink("https://github.com/ZeroTermuxDev/ZeroTermux-Next") }
                LinkRow(stringResource(R.string.community_groups), null, R.drawable.ic_chevron, onClick = onCommunity)
                LinkRow(stringResource(R.string.open_source_licenses), null, R.drawable.ic_chevron, onClick = onLicenses)
            }
        }
    }
}

/** A QQ group: its name and number. QQ has no public link that joins a group, so the row copies the number. */
private class QqGroup(val name: Int, val number: String, val note: Int? = null)

private val QQ_GROUPS = listOf(
    QqGroup(R.string.community_qq_quiet, "248022558", R.string.community_qq_quiet_note),
    QqGroup(R.string.community_qq_first, "1062337587"),
    QqGroup(R.string.community_qq_second, "885832352"),
)

private const val TELEGRAM_HANDLE = "zerotermux"

/** Where people who use the app talk with each other and with the developers. */
@Composable
internal fun CommunityPage(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val clipboard = rememberCopyConfirmation(context)
    CenteredList(modifier) {
        item(key = "qq") {
            RowGroup(stringResource(R.string.community_qq)) {
                QQ_GROUPS.forEach { group ->
                    val name = stringResource(group.name)
                    val copied = clipboard.copied == group.number
                    LinkRow(
                        name,
                        facts(
                            group.number,
                            if (copied) stringResource(R.string.copied) else group.note?.let { stringResource(it) },
                        ),
                        if (copied) R.drawable.ic_check else R.drawable.ic_copy,
                        onClickLabel = stringResource(R.string.community_copy_number),
                    ) { clipboard.copy(name, group.number) }
                }
            }
        }
        item(key = "telegram") {
            RowGroup(stringResource(R.string.community_telegram)) {
                LinkRow("@$TELEGRAM_HANDLE", null, R.drawable.ic_open_in_new) {
                    context.openLink("https://t.me/$TELEGRAM_HANDLE")
                }
            }
        }
    }
}

/** A card row; the trailing icon says whether it leaves the app (open in new) or opens a page (chevron). */
@Composable
private fun LinkRow(title: String, detail: String?, trailing: Int, onClickLabel: String? = null, onClick: () -> Unit) {
    AppActionRow(
        label = title,
        onClick = onClick,
        supporting = detail,
        onClickLabel = onClickLabel,
        trailing = {
            StateSwap(
                targetState = trailing,
                label = "link row icon",
            ) { icon -> AppIcon(icon, modifier = Modifier.size(TRAILING_ICON_SIZE)) }
        },
    )
}

@Composable
internal fun LicensesPage(
    components: List<LicenseComponent>,
    onOpen: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    CenteredList(modifier) {
        item {
            RowGroup(title = null) {
                components.forEach { component ->
                    val purpose = component.purpose?.let { it.resolved() }
                    val summary = facts(component.version, component.license.resolved())
                    LinkRow(
                        component.name,
                        listOfNotNull(summary.takeIf { it.isNotEmpty() }, purpose).joinToString("\n"),
                        R.drawable.ic_chevron,
                        onClick = { onOpen(component.id) },
                    )
                }
            }
        }
    }
}

@Composable
internal fun LicenseDetailPage(
    component: LicenseComponent,
    releasePage: String?,
    licenseText: String?,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    CenteredList(modifier) {
        item(key = "summary") {
            RowGroup(title = null) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(component.name, style = MaterialTheme.typography.titleLarge)
                    Text(
                        facts(component.version, component.license.resolved()),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    component.purpose?.let {
                        Text(it.resolved(), style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        }
        component.source?.let { url ->
            item(key = "source") {
                RowGroup(title = null) {
                    LinkRow(
                        stringResource(R.string.source_code),
                        linkDetail(url),
                        R.drawable.ic_open_in_new,
                    ) { context.openLink(url) }
                }
            }
        }
        if (component.modified) {
            item(key = "modifications") {
                RowGroup(title = null) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        SectionHeading(stringResource(R.string.license_modifications), style = MaterialTheme.typography.titleMedium)
                        component.modifications?.let {
                            Text(it.resolved(), style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
            }
            releasePage?.let { url ->
                item(key = "corresponding-source") {
                    RowGroup(title = null) {
                        LinkRow(
                            stringResource(R.string.license_corresponding_source),
                            linkDetail(url),
                            R.drawable.ic_open_in_new,
                        ) { context.openLink(url) }
                    }
                }
            }
        }
        item(key = "text") {
            RowGroup(title = null) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SectionHeading(stringResource(R.string.license_full_text), style = MaterialTheme.typography.titleMedium)
                    SelectionContainer {
                        Text(licenseText.orEmpty(), style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        }
    }
}
