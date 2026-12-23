package dev.angel.wrtcontrol.ui.addons

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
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
import dev.angel.wrtcontrol.R
import dev.angel.wrtcontrol.openwrt.ThreatActivity
import dev.angel.wrtcontrol.openwrt.ThreatBlock
import dev.angel.wrtcontrol.openwrt.ThreatList
import dev.angel.wrtcontrol.openwrt.ThreatPermit
import dev.angel.wrtcontrol.ui.LocalAppLocked
import dev.angel.wrtcontrol.ui.design.GroupCard
import dev.angel.wrtcontrol.ui.design.GroupRow
import dev.angel.wrtcontrol.ui.design.LocalPalette
import java.text.DateFormat
import java.util.Date

/** Bloqueos que se enseñan de entrada; el resto, con "Ver más". */
private const val FIRST_BLOCKS = 5

/** Qué aparatos quisieron ir a direcciones peligrosas y qué direcciones se dejan pasar. [names]: MAC → nombre. */
@Composable
fun ThreatActivityCard(
    activity: ThreatActivity,
    names: Map<String, String>,
    enabled: Boolean,
    onAllow: (ThreatPermit) -> Unit,
    onRevoke: (address: String) -> Unit,
) {
    var chosen by remember { mutableStateOf<ThreatBlock?>(null) }
    var revoking by remember { mutableStateOf<String?>(null) }
    val allowed = activity.permits.map { it.address }.toSet()
    GroupCard(Modifier.testTag("threats-activity")) {
        Blocks(activity.recorded, activity.blocks.filter { it.destination !in allowed }, names) { if (enabled) chosen = it }
        if (activity.permits.isNotEmpty()) {
            Heading(R.string.threats_allowed_title)
            activity.permits.forEachIndexed { i, permit ->
                GroupRow(
                    permit.address,
                    value = stringResource(if (permit.untilNight) R.string.threats_allowed_today else R.string.threats_allowed_always),
                    divider = i < activity.permits.lastIndex,
                    onClick = { if (enabled) revoking = permit.address },
                )
            }
        }
    }
    // Un diálogo es otra ventana: quedaría por encima de la pantalla de bloqueo.
    val locked = LocalAppLocked.current
    chosen?.takeIf { !locked }?.let { block ->
        BlockDialog(block, deviceName(block, names), onClose = { chosen = null }) { chosen = null; onAllow(it) }
    }
    revoking?.takeIf { !locked }?.let { address ->
        AlertDialog(
            onDismissRequest = { revoking = null },
            title = { Text(stringResource(R.string.threats_revoke_title, address)) },
            text = { Text(stringResource(R.string.threats_revoke_text)) },
            confirmButton = {
                TextButton(onClick = { revoking = null; onRevoke(address) }) { Text(stringResource(R.string.threats_revoke)) }
            },
            dismissButton = { TextButton(onClick = { revoking = null }) { Text(stringResource(R.string.addons_cancel)) } },
        )
    }
}

@Composable
private fun Blocks(recorded: Boolean, blocks: List<ThreatBlock>, names: Map<String, String>, onChoose: (ThreatBlock) -> Unit) {
    val palette = LocalPalette.current
    var all by rememberSaveable { mutableStateOf(false) }
    Heading(R.string.threats_blocked_title)
    when {
        !recorded -> Paragraph(stringResource(R.string.threats_blocked_unrecorded), palette.secondary)
        blocks.isEmpty() -> Paragraph(stringResource(R.string.threats_blocked_none), palette.secondary)
        else -> {
            val shown = if (all) blocks else blocks.take(FIRST_BLOCKS)
            val more = shown.size < blocks.size
            shown.forEachIndexed { i, block ->
                GroupRow(
                    deviceName(block, names),
                    supporting = "${block.destination} · ${stringResource(kind(block.list))}",
                    value = "×${block.times}",
                    divider = more || i < shown.lastIndex,
                    onClick = { onChoose(block) },
                )
            }
            if (more) {
                GroupRow(
                    stringResource(R.string.threats_blocked_more),
                    labelColor = palette.accent,
                    divider = false,
                    onClick = { all = true },
                )
            }
            Paragraph(stringResource(R.string.threats_blocked_help), palette.secondary, small = true)
        }
    }
}

@Composable
private fun Heading(text: Int) = GroupRow(stringResource(text), labelColor = LocalPalette.current.secondary, divider = false)

private fun deviceName(block: ThreatBlock, names: Map<String, String>): String =
    block.mac?.let { names[it] } ?: block.source

private fun kind(list: ThreatList?): Int = when (list) {
    ThreatList.Feodo -> R.string.threats_kind_infected
    ThreatList.Spamhaus -> R.string.threats_kind_criminal
    ThreatList.CinsScore, ThreatList.DShield -> R.string.threats_kind_attacker
    ThreatList.EmergingThreats, ThreatList.Hagezi, null -> R.string.threats_kind_malicious
}

@Composable
private fun BlockDialog(block: ThreatBlock, device: String, onClose: () -> Unit, onAllow: (ThreatPermit) -> Unit) {
    val ports = block.ports.joinToString(", ").ifEmpty { stringResource(R.string.threats_port_unknown) }
    val last = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(block.last))
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(device) },
        text = {
            Column {
                Text(
                    stringResource(
                        R.string.threats_detail_text,
                        device, block.destination, stringResource(kind(block.list)), ports, block.times, last,
                    ),
                )
                Text(
                    "\n" + stringResource(R.string.threats_detail_help),
                    style = MaterialTheme.typography.bodySmall,
                    color = LocalPalette.current.secondary,
                )
            }
        },
        confirmButton = {
            Column {
                for ((label, untilNight) in listOf(R.string.threats_allow_today to true, R.string.threats_allow_always to false)) {
                    TextButton(onClick = { onAllow(ThreatPermit(block.destination, untilNight)) }) { Text(stringResource(label)) }
                }
                TextButton(onClick = onClose) { Text(stringResource(R.string.threats_close)) }
            }
        },
    )
}
