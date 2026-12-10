package dev.angel.wrtcontrol.ui.addons

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.angel.wrtcontrol.R
import dev.angel.wrtcontrol.openwrt.DnsChoice
import dev.angel.wrtcontrol.openwrt.DnsProvider
import dev.angel.wrtcontrol.openwrt.Interception
import dev.angel.wrtcontrol.openwrt.InternetDns
import dev.angel.wrtcontrol.text
import dev.angel.wrtcontrol.ui.ApplyingBanner
import dev.angel.wrtcontrol.ui.ChangeProgress
import dev.angel.wrtcontrol.ui.LocalAppLocked
import dev.angel.wrtcontrol.ui.LocalRepository
import dev.angel.wrtcontrol.ui.design.CheckRow
import dev.angel.wrtcontrol.ui.design.GroupCard
import dev.angel.wrtcontrol.ui.design.GroupRow
import dev.angel.wrtcontrol.ui.design.LocalPalette
import dev.angel.wrtcontrol.ui.design.RowIcon
import dev.angel.wrtcontrol.ui.parental.DismissibleError
import dev.angel.wrtcontrol.ui.watchAsState
import kotlin.time.Duration.Companion.minutes

private val DNS_REFRESH = 5.minutes

/** La tarjeta del DNS de internet, en Funciones del router → Red de casa. Sin dnsmasq no sale. */
@Composable
fun DnsCard(address: String) {
    val repo = LocalRepository.current
    val vm: DnsViewModel = viewModel(key = "dns:$address") { DnsViewModel(repo, repo.monitor) }
    val reading by repo.monitor.internetDns.watchAsState(DNS_REFRESH)
    val dns = reading.data?.value ?: return
    val locked = LocalAppLocked.current
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        vm.progress?.let { ApplyingBanner(it) }
        vm.error?.let { DismissibleError(it.text()) { vm.error = null } }
        DnsCardContent(dns, vm.progress, vm.check, enabled = !locked, onChange = vm::set, onCheck = vm::runCheck)
    }
}

/** Lo de dentro de la tarjeta, sin el router (para las capturas). */
@Composable
fun DnsCardContent(
    dns: InternetDns,
    progress: ChangeProgress?,
    check: InterceptionCheck?,
    enabled: Boolean,
    onChange: (DnsProvider?) -> Unit,
    onCheck: () -> Unit,
) {
    val palette = LocalPalette.current
    val free = enabled && progress == null
    val choice = dns.choice
    GroupCard(Modifier.testTag("internet-dns")) {
        GroupRow(
            stringResource(R.string.dns_title),
            leading = { RowIcon(R.drawable.ic_shield, palette.accent) },
            divider = false,
        )
        Text(
            stringResource(R.string.dns_summary),
            style = MaterialTheme.typography.bodyMedium,
            color = palette.secondary,
            modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 8.dp),
        )
        CheckRow(
            stringResource(R.string.dns_isp),
            selected = choice == DnsChoice.Isp,
            onClick = { if (choice != DnsChoice.Isp) onChange(null) },
            enabled = free,
        )
        DnsProvider.entries.forEach { provider ->
            val selected = choice == DnsChoice.Provider(provider)
            CheckRow(
                stringResource(R.string.dns_provider_row, provider.title.text(), provider.summary.text()),
                selected = selected,
                onClick = { if (!selected) onChange(provider) },
                enabled = free,
                modifier = Modifier.testTag("dns-${provider.id}"),
            )
        }
        if (choice is DnsChoice.Other) {
            GroupRow(
                stringResource(R.string.dns_other),
                supporting = choice.servers.joinToString(", "),
                divider = false,
            )
        }
        InterceptionSection(check, enabled, onCheck)
    }
}

/** "¿Mi proveedor intercepta el DNS?" y su resultado. */
@Composable
private fun InterceptionSection(check: InterceptionCheck?, enabled: Boolean, onCheck: () -> Unit) {
    val palette = LocalPalette.current
    Column(
        Modifier.fillMaxWidth().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(stringResource(R.string.dns_check_help), style = MaterialTheme.typography.bodySmall, color = palette.secondary)
        when (check) {
            InterceptionCheck.Running -> Text(stringResource(R.string.dns_checking), style = MaterialTheme.typography.bodyMedium)
            is InterceptionCheck.Done -> Text(
                stringResource(
                    when (check.result) {
                        Interception.Intercepted -> R.string.dns_check_intercepted
                        Interception.NotIntercepted -> R.string.dns_check_not_intercepted
                        Interception.Unknown -> R.string.dns_check_unknown
                    },
                ),
                style = MaterialTheme.typography.bodyMedium,
                color = when (check.result) {
                    Interception.Intercepted -> palette.warning
                    Interception.NotIntercepted -> palette.good
                    Interception.Unknown -> palette.label
                },
            )
            is InterceptionCheck.Failed -> Text(check.text.text(), style = MaterialTheme.typography.bodyMedium, color = palette.bad)
            null -> Unit
        }
        OutlinedButton(
            onClick = onCheck,
            enabled = enabled && check != InterceptionCheck.Running,
            modifier = Modifier.testTag("dns-check"),
        ) {
            Text(stringResource(R.string.dns_check))
        }
    }
}
