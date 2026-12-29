package dev.angel.wrtcontrol.ui.addons

import android.text.format.DateUtils
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.angel.wrtcontrol.R
import dev.angel.wrtcontrol.openwrt.Outage
import dev.angel.wrtcontrol.openwrt.RECOVER_FIRST_MINUTES
import dev.angel.wrtcontrol.openwrt.Recovery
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
import kotlin.time.Duration.Companion.minutes

private val RECOVERY_REFRESH = 1.minutes
private const val MILLIS = 1000L
private const val MINUTE = 60L
private const val HOUR_MINUTES = 60
private const val DATE_AND_TIME =
    DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_NO_YEAR or DateUtils.FORMAT_ABBREV_ALL

/** La tarjeta de recuperar internet solo, en Funciones del router → Red de casa. */
@Composable
fun RecoveryCard(address: String) {
    val repo = LocalRepository.current
    val vm: RecoveryViewModel = viewModel(key = "recovery:$address") { RecoveryViewModel(repo, repo.monitor) }
    val reading by repo.monitor.recovery.watchAsState(RECOVERY_REFRESH)
    val recovery = reading.data?.value ?: return
    // Un diálogo es otra ventana: quedaría por encima de la pantalla de bloqueo.
    val locked = LocalAppLocked.current
    var stopping by remember { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        vm.progress?.let { ApplyingBanner(it) }
        vm.error?.let { DismissibleError(it.text()) { vm.error = null } }
        RecoveryCardContent(
            recovery,
            enabled = !locked && vm.progress == null,
            // Apagarlo borra los cortes apuntados: si los hay, se pregunta.
            onChange = { on -> if (!on && recovery.outages.isNotEmpty()) stopping = true else vm.set(on) },
        )
    }
    if (stopping && !locked) {
        AlertDialog(
            onDismissRequest = { stopping = false },
            title = { Text(stringResource(R.string.recover_stop_title)) },
            text = { Text(stringResource(R.string.recover_stop_text)) },
            confirmButton = {
                TextButton(onClick = { stopping = false; vm.set(false) }) { Text(stringResource(R.string.recover_stop)) }
            },
            dismissButton = { TextButton(onClick = { stopping = false }) { Text(stringResource(R.string.addons_cancel)) } },
        )
    }
}

/** Lo de dentro de la tarjeta, sin el router (para las capturas). */
@Composable
fun RecoveryCardContent(recovery: Recovery, enabled: Boolean, onChange: (Boolean) -> Unit) {
    val palette = LocalPalette.current
    GroupCard(Modifier.testTag("recovery")) {
        GroupRow(
            stringResource(R.string.recover_title),
            leading = { RowIcon(R.drawable.ic_restart, palette.accent) },
            divider = false,
        )
        Paragraph(pluralStringResource(R.plurals.recover_summary, RECOVER_FIRST_MINUTES, RECOVER_FIRST_MINUTES), palette.secondary)
        SwitchRow(
            stringResource(R.string.recover_switch),
            checked = recovery.on,
            onChange = onChange,
            modifier = Modifier.testTag("recovery-switch"),
            divider = recovery.on && (recovery.outages.isNotEmpty() || recovery.downSince != null),
            supporting = stringResource(
                when {
                    !recovery.on -> R.string.recover_off
                    recovery.outages.isNotEmpty() -> R.string.recover_on
                    recovery.downSince != null -> R.string.recover_on_now
                    else -> R.string.recover_on_none
                },
            ),
            enabled = enabled,
        )
        if (recovery.on) {
            recovery.downSince?.let {
                GroupRow(
                    stringResource(R.string.recover_down, dateTime(it)),
                    supporting = stringResource(R.string.recover_down_help),
                    labelLines = 2,
                    labelColor = palette.warning,
                    divider = recovery.outages.isNotEmpty(),
                )
            }
            recovery.outages.forEachIndexed { i, outage -> OutageRow(outage, divider = i < recovery.outages.lastIndex) }
        }
        Paragraph(stringResource(R.string.recover_help), palette.secondary, small = true)
    }
}

@Composable
private fun OutageRow(outage: Outage, divider: Boolean) {
    GroupRow(
        dateTime(outage.start),
        value = duration(outage),
        supporting = stringResource(
            when {
                outage.afterRestart -> R.string.recover_back_restart
                outage.restarts > 0 -> R.string.recover_back_later
                else -> R.string.recover_back_alone
            },
        ),
        divider = divider,
    )
}

@Composable
private fun dateTime(seconds: Long): String = DateUtils.formatDateTime(LocalContext.current, seconds * MILLIS, DATE_AND_TIME)

@Composable
private fun duration(outage: Outage): String {
    val minutes = ((outage.end - outage.start) / MINUTE).toInt().coerceAtLeast(1)
    return if (minutes < HOUR_MINUTES) {
        pluralStringResource(R.plurals.recover_minutes, minutes, minutes)
    } else {
        stringResource(R.string.recover_hours, minutes / HOUR_MINUTES, minutes % HOUR_MINUTES)
    }
}
