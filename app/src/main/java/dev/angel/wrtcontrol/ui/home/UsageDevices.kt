package dev.angel.wrtcontrol.ui.home

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.angel.wrtcontrol.R
import dev.angel.wrtcontrol.openwrt.DeviceRecorder
import dev.angel.wrtcontrol.openwrt.DeviceUsage
import dev.angel.wrtcontrol.openwrt.PeriodUsage
import dev.angel.wrtcontrol.openwrt.splitsByNetwork
import dev.angel.wrtcontrol.ui.design.CardGap
import dev.angel.wrtcontrol.ui.design.GroupCard
import dev.angel.wrtcontrol.ui.design.GroupFooter
import dev.angel.wrtcontrol.ui.design.GroupRow
import dev.angel.wrtcontrol.ui.design.LocalPalette
import dev.angel.wrtcontrol.ui.design.OfferGroup
import dev.angel.wrtcontrol.ui.design.PillTabs
import dev.angel.wrtcontrol.ui.design.SectionHeader
import dev.angel.wrtcontrol.ui.formatBytes
import dev.angel.wrtcontrol.ui.fraction
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.time.format.TextStyle
import java.util.Locale

/** Cuántos aparatos se ven antes de "Ver todos". */
private const val TOP_DEVICES = 5

/** Los periodos que se pueden elegir: el de ahora y los dos anteriores. */
private const val PERIODS_SHOWN = 3

/**
 * Lo que se gastó en un periodo anterior, el que empieza el día [start]. [usage] es
 * null mientras se pide; [error], si no se pudo leer.
 */
data class PastDevices(val start: LocalDate, val usage: PeriodUsage? = null, val error: String? = null)

/** Los periodos para elegir, del de ahora a los anteriores: como mucho [PERIODS_SHOWN]. */
internal fun choosablePeriods(recorder: DeviceRecorder.Ready): List<LocalDate> = recorder.periods.take(PERIODS_SHOWN)

/** El último día de [start], que acaba cuando empieza el siguiente de [periods] (más reciente primero). */
internal fun periodEnd(start: LocalDate, periods: List<LocalDate>): LocalDate? =
    periods.filter { it > start }.minOrNull()?.minusDays(1)

/**
 * Lo que ha gastado cada red, si hay varias, y quién ha gastado más este periodo (nlbwmon), de más a
 * menos. Al tocar una red, la lista enseña solo sus aparatos; las pestañas de los periodos valen para
 * las dos cosas. [names]: cómo se llama cada aparato (MAC en mayúsculas → nombre); si no, su MAC.
 */
@Composable
fun DevicesUsageCard(
    recorder: DeviceRecorder.Ready,
    names: Map<String, String>,
    past: PastDevices? = null,
    onPeriod: (LocalDate?) -> Unit = {},
) {
    var chosen by rememberSaveable { mutableStateOf<String?>(null) }
    val periods = choosablePeriods(recorder)
    val shownPast = past?.takeIf { it.start in periods.drop(1) }
    // Mientras llega uno anterior, ni sus redes ni sus aparatos: no se confunden con los de ahora.
    val usage = if (shownPast != null) shownPast.usage else PeriodUsage(recorder.devices, recorder.networks)
    // Si hay varias redes ahora, la sección no va y viene al cambiar de periodo.
    val split = splitsByNetwork(recorder.networks) || splitsByNetwork(usage?.networks.orEmpty())
    val network = usage?.networks?.firstOrNull { it.name == chosen }?.takeIf { split && it.devices.isNotEmpty() }
    val waiting = shownPast?.error ?: stringResource(R.string.usage_devices_loading)
    val tabs = @Composable { PeriodTabs(recorder, periods, shownPast?.start, onPeriod) }
    Column(Modifier.testTag("usage-devices")) {
        if (split) {
            SectionHeader(stringResource(R.string.usage_networks_title))
            tabs()
            NetworksGroup(usage?.networks, waiting, network, onChoose = { chosen = it })
        }
        val title = stringResource(R.string.usage_devices_title)
        SectionHeader(
            if (network == null) title else stringResource(R.string.usage_devices_title_network, networkName(network)),
            if (split) Modifier.padding(top = CardGap) else Modifier,
        )
        if (!split) tabs()
        DevicesGroup(if (network != null) network.devices else usage?.devices, waiting, names)
        GroupFooter(periodFooter(recorder, shownPast?.start, periods), Modifier.padding(top = 6.dp))
        if (recorder.hardwareOffload) HardwareOffloadFooter()
    }
}

/** Las pestañas para elegir el periodo de ahora o uno anterior, si los hay. */
@Composable
private fun PeriodTabs(recorder: DeviceRecorder.Ready, periods: List<LocalDate>, past: LocalDate?, onPeriod: (LocalDate?) -> Unit) {
    if (periods.size < 2) return
    val locale = LocalConfiguration.current.locales[0]
    PillTabs(
        periods.mapIndexed { i, start -> periodLabel(i, start, recorder.monthly, locale) },
        selected = past?.let { periods.indexOf(it) } ?: 0,
        onSelect = { i -> onPeriod(periods[i].takeIf { i > 0 }) },
        modifier = Modifier.padding(bottom = 8.dp).testTag("usage-devices-periods"),
    )
}

/** Los aparatos con una barra respecto al que más; [devices] null: aún no hay, y se dice por qué ([waiting]). */
@Composable
private fun DevicesGroup(devices: List<DeviceUsage>?, waiting: String, names: Map<String, String>) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val more = devices.orEmpty().size > TOP_DEVICES
    GroupCard {
        if (devices == null) {
            GroupRow(waiting, labelLines = 4, divider = false)
        } else if (devices.isEmpty()) {
            GroupRow(stringResource(R.string.usage_devices_empty), labelLines = 4, divider = false)
        } else {
            val top = devices.first().totalBytes
            val shown = devices.take(if (expanded) devices.size else TOP_DEVICES)
            shown.forEachIndexed { i, usage ->
                UsageBarRow(
                    names[usage.mac] ?: usage.mac,
                    usage.totalBytes,
                    fraction(usage.totalBytes, top),
                    stringResource(R.string.usage_devices_detail, formatBytes(usage.receivedBytes), formatBytes(usage.sentBytes)),
                    divider = i < shown.lastIndex || more,
                )
            }
        }
        if (more) {
            GroupRow(
                if (expanded) {
                    stringResource(R.string.usage_devices_less)
                } else {
                    stringResource(R.string.usage_devices_more, devices.orEmpty().size)
                },
                labelColor = LocalPalette.current.accent,
                divider = false,
                onClick = { expanded = !expanded },
                modifier = Modifier.testTag("usage-devices-more"),
            )
        }
    }
}

/** "Este mes" (o "Ahora"), y los anteriores por su mes ("Noviembre") o por cuándo empezaron. */
@Composable
private fun periodLabel(index: Int, start: LocalDate, monthly: Boolean, locale: Locale): String = when {
    index == 0 -> stringResource(if (monthly) R.string.usage_devices_this_month else R.string.usage_devices_now)
    monthly -> start.month.getDisplayName(TextStyle.FULL_STANDALONE, locale).replaceFirstChar { it.titlecase(locale) }
    else -> {
        val date = DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(locale).format(start)
        stringResource(R.string.usage_devices_since, date)
    }
}

/** De cuándo son las cifras: el periodo de ahora, o de qué día a qué día uno anterior. */
@Composable
private fun periodFooter(recorder: DeviceRecorder.Ready, past: LocalDate?, periods: List<LocalDate>): String {
    val end = past?.let { periodEnd(it, recorder.periods.ifEmpty { periods }) }
    if (past == null || end == null) {
        return stringResource(if (recorder.monthly) R.string.usage_devices_period else R.string.usage_devices_period_other)
    }
    val format = DateTimeFormatter.ofLocalizedDate(FormatStyle.LONG).withLocale(LocalConfiguration.current.locales[0])
    return stringResource(R.string.usage_devices_period_past, format.format(past), format.format(end))
}

/** Lo que le falta a un nlbwmon que ya cuenta: reiniciarlo si se quedó parado, o ajustarlo para el IPv6. */
@Composable
private fun ReadyOffers(recorder: DeviceRecorder.Ready, actions: RecorderActions, enabled: Boolean) {
    if (recorder.stalled) {
        OfferGroup(
            stringResource(R.string.usage_devices_stalled_title),
            stringResource(R.string.usage_devices_stalled_body),
            action = stringResource(R.string.usage_devices_stalled_action),
            onAction = actions.onRestartDevices,
            enabled = enabled,
            actionTag = "usage-devices-restart",
            modifier = Modifier.testTag("usage-devices-stalled-offer"),
        )
    } else if (recorder.missesIpv6) {
        OfferGroup(
            stringResource(R.string.usage_devices_ipv6_title),
            stringResource(R.string.usage_devices_ipv6_body),
            action = stringResource(R.string.usage_devices_ipv6_action),
            onAction = actions.onSetUpDevices,
            enabled = enabled,
            actionTag = "usage-devices-ipv6",
            modifier = Modifier.testTag("usage-devices-ipv6-offer"),
        )
    }
}

/**
 * Ofrece instalar nlbwmon o terminar de configurarlo, para ver lo que gasta cada aparato; o, si ya
 * cuenta, reiniciarlo si se quedó parado o ajustarlo si no cuenta lo de IPv6 (va en relay).
 */
@Composable
fun DeviceRecorderCard(recorder: DeviceRecorder, actions: RecorderActions) {
    val enabled = actions.enabled && actions.progress == null
    when (recorder) {
        is DeviceRecorder.Missing -> OfferGroup(
            stringResource(R.string.usage_devices_offer_title),
            stringResource(R.string.usage_devices_missing_body),
            action = stringResource(R.string.usage_recorder_install).takeIf { recorder.fits },
            onAction = actions.onInstallDevices,
            enabled = enabled,
            problem = noSpace(R.string.usage_devices_no_space, recorder.fits, recorder.freeKiB),
            actionTag = "usage-devices-install",
            modifier = Modifier.testTag("usage-devices-offer"),
        )
        DeviceRecorder.NeedsSetup -> OfferGroup(
            stringResource(R.string.usage_devices_offer_title),
            stringResource(R.string.usage_devices_setup_body),
            action = stringResource(R.string.usage_recorder_setup),
            onAction = actions.onSetUpDevices,
            enabled = enabled,
            actionTag = "usage-devices-setup",
            modifier = Modifier.testTag("usage-devices-offer"),
        )
        is DeviceRecorder.Ready -> ReadyOffers(recorder, actions, enabled)
    }
}
