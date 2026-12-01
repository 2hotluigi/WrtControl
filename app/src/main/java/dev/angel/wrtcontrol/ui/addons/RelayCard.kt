package dev.angel.wrtcontrol.ui.addons

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.angel.wrtcontrol.R
import dev.angel.wrtcontrol.data.Link
import dev.angel.wrtcontrol.data.RelayConfig
import dev.angel.wrtcontrol.data.RelayLink
import dev.angel.wrtcontrol.data.relayClient
import dev.angel.wrtcontrol.text
import dev.angel.wrtcontrol.ui.ApplyingBanner
import dev.angel.wrtcontrol.ui.LocalAppLocked
import dev.angel.wrtcontrol.ui.LocalRepository
import dev.angel.wrtcontrol.ui.design.GroupCard
import dev.angel.wrtcontrol.ui.design.GroupRow
import dev.angel.wrtcontrol.ui.design.LocalPalette
import dev.angel.wrtcontrol.ui.design.RowIcon
import dev.angel.wrtcontrol.ui.parental.DismissibleError

/** La tarjeta del acceso por el servidor intermedio, en Acceso remoto (junto a WireGuard). */
@Composable
fun RelayCard(address: String, phoneName: String) {
    val repo = LocalRepository.current
    val vm: RelayViewModel = viewModel(key = "relay:$address") {
        val go = relayClient()
        RelayViewModel(repo, go, go, phoneName)
    }
    val config by vm.config.collectAsStateWithLifecycle()
    val offer by vm.offer.collectAsStateWithLifecycle()
    val link = repo.transport?.link?.collectAsStateWithLifecycle()?.value ?: Link.Direct
    val locked = LocalAppLocked.current
    var removing by remember { mutableStateOf(false) }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        vm.progress?.let { ApplyingBanner(it) }
        vm.error?.let { DismissibleError(it.text()) { vm.error = null } }
        RelayCardContent(
            config = config,
            offer = offer,
            viaRelay = link == Link.Tunnel,
            available = vm.available,
            busy = vm.busy || locked,
            check = vm.check,
            onEnable = vm::enable,
            onDismiss = vm::dismissOffer,
            onCheck = vm::runCheck,
            onRemove = { removing = true },
        )
    }
    if (removing && !locked) {
        AlertDialog(
            onDismissRequest = { removing = false },
            title = { Text(stringResource(R.string.relay_remove_title)) },
            text = { Text(stringResource(R.string.relay_remove_text)) },
            confirmButton = { Button(onClick = { removing = false; vm.disable() }) { Text(stringResource(R.string.addons_remove)) } },
            dismissButton = { TextButton(onClick = { removing = false }) { Text(stringResource(R.string.addons_cancel)) } },
        )
    }
}

/** Lo que enseña la tarjeta, sin estado (las capturas la pintan con datos de ejemplo). */
@Composable
fun RelayCardContent(
    config: RelayConfig?,
    offer: RelayLink?,
    viaRelay: Boolean,
    available: Boolean,
    busy: Boolean,
    check: RelayCheck?,
    onEnable: (RelayLink) -> Unit,
    onDismiss: () -> Unit,
    onCheck: () -> Unit,
    onRemove: () -> Unit,
) {
    val palette = LocalPalette.current
    // Sin activar no lleva estado: lo explica la tarjeta (y así el título cabe entero).
    val status = config?.let { stringResource(R.string.relay_status_on) }
    GroupCard(Modifier.testTag("relay-card")) {
        GroupRow(
            stringResource(R.string.relay_title),
            value = status,
            valueColor = palette.good,
            leading = { RowIcon(R.drawable.ic_lock, palette.accent) },
            divider = false,
        )
        Column(
            Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(stringResource(R.string.relay_summary), style = MaterialTheme.typography.bodyMedium, color = palette.secondary)
            when {
                !available -> Hint(stringResource(R.string.relay_unavailable_device))
                config != null -> RelayOn(config, viaRelay, busy, check, onCheck, onRemove)
                offer != null -> RelayOffer(offer, busy, onEnable, onDismiss)
                else -> Hint(stringResource(R.string.relay_how_to))
            }
        }
    }
}

@Composable
private fun RelayOn(
    config: RelayConfig,
    viaRelay: Boolean,
    busy: Boolean,
    check: RelayCheck?,
    onCheck: () -> Unit,
    onRemove: () -> Unit,
) {
    Text(stringResource(R.string.relay_server, config.address), style = MaterialTheme.typography.bodyMedium)
    Hint(stringResource(if (viaRelay) R.string.relay_now_relay else R.string.relay_now_direct))
    when (check) {
        RelayCheck.Running -> Hint(stringResource(R.string.relay_checking))
        RelayCheck.Ok -> Result(stringResource(R.string.relay_check_ok), LocalPalette.current.good)
        is RelayCheck.Failed -> Result(check.text.text(), LocalPalette.current.warning)
        null -> Unit
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = onCheck, enabled = !busy && check != RelayCheck.Running) { Text(stringResource(R.string.relay_check)) }
        TextButton(onClick = onRemove, enabled = !busy) { Text(stringResource(R.string.addons_remove)) }
    }
}

/** Un enlace de alta abierto con la app: a qué servidor se conectaría el router, y confirmarlo. */
@Composable
private fun RelayOffer(offer: RelayLink, busy: Boolean, onEnable: (RelayLink) -> Unit, onDismiss: () -> Unit) {
    Text(stringResource(R.string.relay_offer_server), style = MaterialTheme.typography.bodyMedium)
    Text(offer.address, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
    Hint(stringResource(R.string.relay_offer_trust))
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = { onEnable(offer) }, enabled = !busy, modifier = Modifier.testTag("relay-enable")) {
            Text(stringResource(R.string.relay_enable))
        }
        TextButton(onClick = onDismiss, enabled = !busy) { Text(stringResource(R.string.relay_dismiss)) }
    }
}

@Composable
private fun Result(text: String, color: androidx.compose.ui.graphics.Color) {
    Text(text, style = MaterialTheme.typography.bodyMedium, color = color)
}

@Composable
private fun Hint(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = LocalPalette.current.secondary)
}
