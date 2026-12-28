package dev.angel.wrtcontrol.ui.addons

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.angel.wrtcontrol.R
import dev.angel.wrtcontrol.openwrt.ThreatCounters
import dev.angel.wrtcontrol.openwrt.ThreatGuard
import dev.angel.wrtcontrol.text
import dev.angel.wrtcontrol.ui.ApplyingBanner
import dev.angel.wrtcontrol.ui.ChangeProgress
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
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

private val THREATS_REFRESH = 20.seconds
private val ACTIVITY_REFRESH = 1.minutes
private val PACKAGES_REFRESH = 5.minutes

/** La tarjeta de la protección contra amenazas, en Funciones del router → Red de casa. */
@Composable
fun ThreatsCard(address: String) {
    val repo = LocalRepository.current
    val vm: ThreatsViewModel = viewModel(key = "threats:$address") { ThreatsViewModel(repo, repo.monitor) }
    val reading by repo.monitor.threats.watchAsState(THREATS_REFRESH)
    val packages by repo.monitor.packages.watchAsState(PACKAGES_REFRESH)
    val guard = reading.data ?: return
    val canInstall = packages.data?.installed?.tool != null
    val locked = LocalAppLocked.current
    val activity by repo.monitor.threatActivity.watchAsState(ACTIVITY_REFRESH)
    val devices by repo.monitor.devices.watchAsState(ACTIVITY_REFRESH)
    val names = devices.data.orEmpty().associate { it.mac.lowercase() to (it.name ?: it.mac) }
    var installing by remember { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        vm.progress?.let { ApplyingBanner(it) }
        vm.error?.let { DismissibleError(it.text()) { vm.error = null } }
        ThreatsCardContent(
            guard, vm.progress,
            enabled = !locked,
            canInstall = canInstall,
            onChange = vm::set,
            onInstall = { installing = true },
        )
        val shown = activity.data?.value
        if (shown != null && (guard as? ThreatGuard.Ready)?.on == true && !guard.loading) {
            ThreatActivityCard(shown, names, enabled = !locked && vm.progress == null, onAllow = vm::allow, onRevoke = vm::revoke)
        }
    }
    if (installing && !locked) {
        AlertDialog(
            onDismissRequest = { installing = false },
            title = { Text(stringResource(R.string.threats_install_title)) },
            text = { Text(stringResource(R.string.threats_install_text)) },
            confirmButton = {
                Button(onClick = { installing = false; vm.install() }) { Text(stringResource(R.string.addons_install)) }
            },
            dismissButton = { TextButton(onClick = { installing = false }) { Text(stringResource(R.string.addons_cancel)) } },
        )
    }
}

/** Lo de dentro de la tarjeta, sin el router (para las capturas). */
@Composable
fun ThreatsCardContent(
    guard: ThreatGuard,
    progress: ChangeProgress?,
    enabled: Boolean,
    canInstall: Boolean,
    onChange: (Boolean) -> Unit,
    onInstall: () -> Unit,
) {
    val palette = LocalPalette.current
    val free = enabled && progress == null
    GroupCard(Modifier.testTag("threats")) {
        GroupRow(
            stringResource(R.string.threats_title),
            leading = { RowIcon(R.drawable.ic_shield, palette.accent) },
            divider = false,
        )
        Paragraph(stringResource(R.string.threats_summary), palette.secondary)
        when (guard) {
            ThreatGuard.LowMemory -> Paragraph(stringResource(R.string.threats_low_memory), palette.label)
            is ThreatGuard.Missing -> Install(guard, free, canInstall, onInstall)
            is ThreatGuard.Foreign -> {
                Paragraph(stringResource(if (guard.on) R.string.threats_foreign_on else R.string.threats_foreign_off), palette.label)
                guard.counters?.let { Counters(it) }
            }
            is ThreatGuard.Ready -> Installed(guard, free, onChange)
        }
    }
}

/** Instalada: el interruptor, si falta alguna lista y lo que lleva cortado. */
@Composable
private fun Installed(guard: ThreatGuard.Ready, free: Boolean, onChange: (Boolean) -> Unit) {
    SwitchRow(
        stringResource(R.string.threats_switch),
        checked = guard.on,
        onChange = onChange,
        modifier = Modifier.testTag("threats-switch"),
        divider = guard.on && !guard.loading && guard.missing.isEmpty(),
        supporting = stringResource(
            when {
                !guard.on -> R.string.threats_off
                guard.loading -> R.string.threats_loading
                else -> R.string.threats_on
            },
        ),
        enabled = free,
    )
    if (guard.on && guard.missing.isNotEmpty()) Paragraph(stringResource(R.string.threats_incomplete), LocalPalette.current.label)
    guard.counters?.takeIf { guard.on && !guard.loading }?.let { Counters(it) }
}

@Composable
private fun Install(guard: ThreatGuard.Missing, free: Boolean, canInstall: Boolean, onInstall: () -> Unit) {
    val problem = when {
        !guard.fits -> R.string.threats_no_space
        !canInstall -> R.string.threats_error_cannot_install
        else -> null
    }
    problem?.let { Paragraph(stringResource(it), LocalPalette.current.label) }
    Button(
        onClick = onInstall,
        enabled = free && problem == null,
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp).testTag("threats-install"),
    ) {
        Text(stringResource(R.string.addons_install))
    }
}

/** Lo que lleva cortado en cada sentido. */
@Composable
private fun Counters(counters: ThreatCounters) {
    val number = NumberFormat.getIntegerInstance()
    GroupRow(stringResource(R.string.threats_outgoing), value = number.format(counters.outgoing))
    GroupRow(stringResource(R.string.threats_incoming), value = number.format(counters.incoming), divider = false)
    Paragraph(stringResource(R.string.threats_counters_help), LocalPalette.current.secondary, small = true)
}

@Composable
internal fun Paragraph(text: String, color: Color, small: Boolean = false) {
    Text(
        text,
        style = if (small) MaterialTheme.typography.bodySmall else MaterialTheme.typography.bodyMedium,
        color = color,
        modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
    )
}
