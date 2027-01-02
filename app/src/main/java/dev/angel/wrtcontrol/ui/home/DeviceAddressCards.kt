package dev.angel.wrtcontrol.ui.home

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.angel.wrtcontrol.R
import dev.angel.wrtcontrol.openwrt.Device
import dev.angel.wrtcontrol.ui.design.GroupCard
import dev.angel.wrtcontrol.ui.design.GroupFooter
import dev.angel.wrtcontrol.ui.design.SwitchRow

/**
 * Las tarjetas de la dirección de un aparato: que sea siempre la misma ([onFixed] recibe la que se
 * fija, o null para soltarla) y, con [onApart], apartarlo de la red de casa. Apartado, su dirección
 * ya es fija (la de la red apartada): ese interruptor sobra. [free]: no hay otro cambio en marcha.
 */
@Composable
internal fun AddressCards(device: Device, address: String?, free: Boolean, onFixed: (String?) -> Unit, onApart: ((Boolean) -> Unit)?) {
    if (!device.apart) FixedAddress(device, address) { on -> if (free && address != null) onFixed(address.takeIf { on }) }
    onApart?.let { change -> ApartSwitch(device) { on -> if (free) change(on) } }
}

/** Que el router le dé siempre [address]; sin dirección de casa, no se puede. */
@Composable
private fun FixedAddress(device: Device, address: String?, onChange: (Boolean) -> Unit) {
    Column {
        GroupCard {
            SwitchRow(
                stringResource(R.string.devices_edit_fixed_title),
                checked = device.fixedIp != null,
                onChange = onChange,
                divider = false,
                supporting = address?.let { stringResource(R.string.device_fixed_supporting, it) },
            )
        }
        GroupFooter(
            stringResource(if (address != null) R.string.device_fixed_footer else R.string.devices_edit_fixed_unavailable),
            Modifier.padding(top = 6.dp),
        )
    }
}

/** Apartarlo de la red de casa: el router le da una dirección de otra red (ver Apart.kt). */
@Composable
private fun ApartSwitch(device: Device, onChange: (Boolean) -> Unit) {
    Column {
        GroupCard {
            SwitchRow(
                stringResource(R.string.apart_title),
                checked = device.apart,
                onChange = onChange,
                divider = false,
                supporting = device.fixedIp?.takeIf { device.apart }?.let { stringResource(R.string.apart_supporting, it) },
            )
        }
        GroupFooter(stringResource(if (device.apart) R.string.apart_footer_on else R.string.apart_footer_off), Modifier.padding(top = 6.dp))
    }
}
