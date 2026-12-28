package dev.angel.wrtcontrol.ui.home

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.angel.wrtcontrol.R
import dev.angel.wrtcontrol.openwrt.NetworkKind
import dev.angel.wrtcontrol.openwrt.NetworkUsage
import dev.angel.wrtcontrol.ui.LocalChartColors
import dev.angel.wrtcontrol.ui.design.GroupCard
import dev.angel.wrtcontrol.ui.design.GroupFooter
import dev.angel.wrtcontrol.ui.design.GroupRow
import dev.angel.wrtcontrol.ui.design.LocalPalette
import dev.angel.wrtcontrol.ui.design.MeterBar
import dev.angel.wrtcontrol.ui.formatBytes
import dev.angel.wrtcontrol.ui.fraction
import kotlin.math.roundToInt

private const val PERCENT = 100

/**
 * Lo que gasta cada red, con su parte del total. [networks] null: aún no hay, y se dice por qué
 * ([waiting]). [chosen]: la red de la que se ven los aparatos debajo; tocarla otra vez los enseña todos.
 */
@Composable
internal fun NetworksGroup(networks: List<NetworkUsage>?, waiting: String, chosen: NetworkUsage?, onChoose: (String?) -> Unit) {
    GroupCard(Modifier.testTag("usage-networks")) {
        if (networks.isNullOrEmpty()) {
            GroupRow(if (networks == null) waiting else stringResource(R.string.usage_devices_empty), labelLines = 4, divider = false)
        } else {
            val total = networks.sumOf { it.totalBytes }
            networks.forEachIndexed { i, usage ->
                val isChosen = usage.name == chosen?.name
                UsageBarRow(
                    networkName(usage),
                    usage.totalBytes,
                    fraction(usage.totalBytes, total),
                    networkDetail(usage, total),
                    divider = i < networks.lastIndex || chosen != null,
                    chosen = isChosen,
                    // Los del acceso remoto no tienen MAC: no hay lista que enseñar.
                    onClick = if (usage.devices.isEmpty()) null else ({ onChoose(usage.name.takeIf { !isChosen }) }),
                )
            }
        }
        if (chosen != null) {
            GroupRow(
                stringResource(R.string.usage_networks_all),
                labelColor = LocalPalette.current.accent,
                divider = false,
                onClick = { onChoose(null) },
                modifier = Modifier.testTag("usage-networks-all"),
            )
        }
    }
    GroupFooter(stringResource(R.string.usage_networks_footer), Modifier.padding(top = 6.dp))
    if (networks.orEmpty().any { it.kind == NetworkKind.Unknown }) {
        GroupFooter(stringResource(R.string.usage_networks_unknown_footer), Modifier.padding(top = 4.dp))
    }
}

/** Cómo se llama una red: las que conoce la app, con sus palabras; las demás, como en el router. */
@Composable
internal fun networkName(usage: NetworkUsage): String = when (usage.kind) {
    NetworkKind.Home -> stringResource(R.string.usage_networks_home)
    NetworkKind.Guest -> stringResource(R.string.usage_networks_guest)
    NetworkKind.Remote -> stringResource(R.string.usage_networks_remote)
    NetworkKind.Unknown -> stringResource(R.string.usage_networks_unknown)
    NetworkKind.Other -> usage.name
}

/** "88 % · 14 aparatos". */
@Composable
private fun networkDetail(usage: NetworkUsage, total: Long): String {
    val percent = fraction(usage.totalBytes, total) * PERCENT
    val share = if (percent < 1) {
        stringResource(R.string.usage_networks_share_low)
    } else {
        stringResource(R.string.usage_networks_share, percent.roundToInt())
    }
    val count = usage.devices.size
    return if (count == 0) share else "$share · ${pluralStringResource(R.plurals.usage_flows_devices, count, count)}"
}

/** Lo que gasta algo: su nombre y su total, la barra ([fraction]) y el detalle. */
@Composable
internal fun UsageBarRow(
    name: String,
    totalBytes: Long,
    fraction: Float,
    detail: String,
    divider: Boolean,
    chosen: Boolean = false,
    onClick: (() -> Unit)? = null,
) {
    val palette = LocalPalette.current
    val tap = if (onClick == null) Modifier else Modifier.clickable(role = Role.Button, onClick = onClick).semantics { selected = chosen }
    Column(tap) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    name,
                    style = MaterialTheme.typography.bodyLarge,
                    color = if (chosen) palette.accent else palette.label,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Text(formatBytes(totalBytes), style = MaterialTheme.typography.bodyLarge, color = palette.secondary)
            }
            MeterBar(fraction, color = LocalChartColors.current.received)
            Text(detail, style = MaterialTheme.typography.bodySmall, color = palette.secondary)
        }
        if (divider) HorizontalDivider(Modifier.padding(start = 16.dp), thickness = 0.5.dp, color = palette.separator)
    }
}
