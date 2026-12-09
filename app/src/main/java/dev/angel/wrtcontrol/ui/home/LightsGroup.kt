package dev.angel.wrtcontrol.ui.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.angel.wrtcontrol.R
import dev.angel.wrtcontrol.openwrt.RouterLights
import dev.angel.wrtcontrol.ui.ApplyingBanner
import dev.angel.wrtcontrol.ui.ChangeProgress
import dev.angel.wrtcontrol.ui.ErrorBanner
import dev.angel.wrtcontrol.ui.design.GroupCard
import dev.angel.wrtcontrol.ui.design.GroupFooter
import dev.angel.wrtcontrol.ui.design.LocalPalette
import dev.angel.wrtcontrol.ui.design.RowIcon
import dev.angel.wrtcontrol.ui.design.SwitchRow

/**
 * Las luces del router, en Ajustes: un interruptor para apagarlas de noche. Si el router no deja
 * verlas o no tiene, no sale nada.
 */
@Composable
fun LightsGroup(
    lights: RouterLights?,
    progress: ChangeProgress?,
    error: String?,
    enabled: Boolean = true,
    onChange: (on: Boolean) -> Unit,
) {
    if (lights == null || lights.leds.isEmpty()) return
    val palette = LocalPalette.current
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        progress?.let { ApplyingBanner(it) }
        error?.let { ErrorBanner(it) }
        Column {
            GroupCard {
                SwitchRow(
                    stringResource(R.string.lights_title),
                    checked = !lights.off,
                    onChange = onChange,
                    modifier = Modifier.testTag("router-lights"),
                    divider = false,
                    supporting = stringResource(if (lights.off) R.string.lights_off else R.string.lights_on),
                    enabled = enabled && progress == null,
                    leading = { RowIcon(R.drawable.ic_light, palette.accent) },
                )
            }
            GroupFooter(stringResource(R.string.lights_footer), Modifier.padding(top = 6.dp))
        }
    }
}
