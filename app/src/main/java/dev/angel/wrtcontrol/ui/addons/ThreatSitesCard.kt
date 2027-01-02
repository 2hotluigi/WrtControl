package dev.angel.wrtcontrol.ui.addons

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.angel.wrtcontrol.R
import dev.angel.wrtcontrol.openwrt.ThreatSites
import dev.angel.wrtcontrol.openwrt.siteName
import dev.angel.wrtcontrol.text
import dev.angel.wrtcontrol.ui.ApplyingBanner
import dev.angel.wrtcontrol.ui.LocalAppLocked
import dev.angel.wrtcontrol.ui.LocalRepository
import dev.angel.wrtcontrol.ui.design.GroupCard
import dev.angel.wrtcontrol.ui.design.GroupRow
import dev.angel.wrtcontrol.ui.design.LocalPalette
import dev.angel.wrtcontrol.ui.design.RowIcon
import dev.angel.wrtcontrol.ui.design.SwitchRow
import dev.angel.wrtcontrol.ui.parental.DismissibleError
import dev.angel.wrtcontrol.ui.watchAsState
import java.text.NumberFormat
import kotlin.time.Duration.Companion.seconds

private val SITES_REFRESH = 20.seconds

/** La tarjeta del bloqueo de sitios peligrosos, en Funciones del router → Red de casa. */
@Composable
fun ThreatSitesCard(address: String) {
    val repo = LocalRepository.current
    val vm: ThreatSitesViewModel = viewModel(key = "threat-sites:$address") { ThreatSitesViewModel(repo, repo.monitor) }
    val reading by repo.monitor.threatSites.watchAsState(SITES_REFRESH)
    val sites = reading.data?.value ?: return
    // Un diálogo es otra ventana: quedaría por encima de la pantalla de bloqueo.
    val locked = LocalAppLocked.current
    var adding by rememberSaveable { mutableStateOf(false) }
    var confirming by rememberSaveable { mutableStateOf(false) }
    var revoking by remember { mutableStateOf<String?>(null) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        vm.progress?.let { ApplyingBanner(it) }
        vm.error?.let { DismissibleError(it.text()) { vm.error = null } }
        ThreatSitesCardContent(
            sites,
            enabled = !locked && vm.progress == null,
            // Encenderlo hace que el router salga a alguien nuevo: se dice a quién antes. Apagar no pregunta.
            onChange = { on -> if (on) confirming = true else vm.set(false) },
            onAdd = { adding = true },
            onRevoke = { revoking = it },
        )
    }
    if (confirming && !locked) {
        SitesNoticeDialog(onDismiss = { confirming = false }) { confirming = false; vm.set(true) }
    }
    if (adding && !locked) {
        AllowSiteDialog(onClose = { adding = false }) { adding = false; vm.permit(it, allow = true) }
    }
    revoking?.takeIf { !locked }?.let { site ->
        AlertDialog(
            onDismissRequest = { revoking = null },
            title = { Text(stringResource(R.string.threats_revoke_title, site)) },
            text = { Text(stringResource(R.string.sites_revoke_text)) },
            confirmButton = {
                TextButton(onClick = { revoking = null; vm.permit(site, allow = false) }) { Text(stringResource(R.string.threats_revoke)) }
            },
            dismissButton = { TextButton(onClick = { revoking = null }) { Text(stringResource(R.string.addons_cancel)) } },
        )
    }
}

/** Antes de encender: de dónde baja la lista el router y qué ve quien la sirve. */
@Composable
internal fun SitesNoticeDialog(onDismiss: () -> Unit, onConfirm: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.sites_notice_title)) },
        text = { Text(stringResource(R.string.sites_notice_text)) },
        confirmButton = {
            TextButton(onClick = onConfirm, modifier = Modifier.testTag("threat-sites-confirm")) {
                Text(stringResource(R.string.sites_notice_confirm))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.addons_cancel)) } },
    )
}

/** Lo de dentro de la tarjeta, sin el router (para las capturas). */
@Composable
fun ThreatSitesCardContent(
    sites: ThreatSites,
    enabled: Boolean,
    onChange: (Boolean) -> Unit,
    onAdd: () -> Unit,
    onRevoke: (site: String) -> Unit,
) {
    val palette = LocalPalette.current
    GroupCard(Modifier.testTag("threat-sites")) {
        GroupRow(
            stringResource(R.string.sites_title),
            leading = { RowIcon(R.drawable.ic_block, palette.accent) },
            divider = false,
        )
        Paragraph(stringResource(R.string.sites_summary), palette.secondary)
        when (sites) {
            is ThreatSites.Ready -> {
                SwitchRow(
                    stringResource(R.string.sites_switch),
                    checked = sites.on,
                    onChange = onChange,
                    modifier = Modifier.testTag("threat-sites-switch"),
                    divider = sites.on,
                    supporting = when {
                        !sites.on -> stringResource(R.string.threats_off)
                        sites.sites == null -> stringResource(R.string.threats_loading)
                        else -> stringResource(R.string.sites_on, NumberFormat.getIntegerInstance().format(sites.sites))
                    },
                    enabled = enabled,
                )
                if (sites.on) Allowed(sites.allowed, enabled, onAdd, onRevoke)
            }
        }
    }
}

@Composable
private fun Allowed(allowed: List<String>, enabled: Boolean, onAdd: () -> Unit, onRevoke: (site: String) -> Unit) {
    for (site in allowed) {
        GroupRow(site, value = stringResource(R.string.sites_allowed), onClick = { if (enabled) onRevoke(site) })
    }
    GroupRow(
        stringResource(R.string.sites_allow),
        labelColor = LocalPalette.current.accent,
        divider = false,
        onClick = { if (enabled) onAdd() },
    )
    Paragraph(stringResource(R.string.sites_help), LocalPalette.current.secondary, small = true)
}

@Composable
private fun AllowSiteDialog(onClose: () -> Unit, onAllow: (site: String) -> Unit) {
    var text by rememberSaveable { mutableStateOf("") }
    val name = siteName(text)
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(stringResource(R.string.sites_allow)) },
        text = {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                label = { Text(stringResource(R.string.sites_allow_label)) },
                supportingText = { Text(stringResource(R.string.sites_allow_help)) },
                isError = text.isNotBlank() && name == null,
                singleLine = true,
                modifier = Modifier.fillMaxWidth().testTag("threat-site-name"),
            )
        },
        confirmButton = {
            TextButton(onClick = { name?.let(onAllow) }, enabled = name != null) { Text(stringResource(R.string.threats_allow_always)) }
        },
        dismissButton = { TextButton(onClick = onClose) { Text(stringResource(R.string.addons_cancel)) } },
    )
}
