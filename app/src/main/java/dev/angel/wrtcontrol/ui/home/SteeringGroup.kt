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
import dev.angel.wrtcontrol.openwrt.Steering
import dev.angel.wrtcontrol.ui.ApplyingBanner
import dev.angel.wrtcontrol.ui.ChangeProgress
import dev.angel.wrtcontrol.ui.ErrorBanner
import dev.angel.wrtcontrol.ui.design.CheckRow
import dev.angel.wrtcontrol.ui.design.GroupCard
import dev.angel.wrtcontrol.ui.design.GroupFooter
import dev.angel.wrtcontrol.ui.design.SectionHeader

/** Las opciones, de la más rápida a no repartir, con su texto. */
private val OPTIONS = listOf(
    Steering.AllCpus to R.string.steering_all,
    Steering.Default to R.string.steering_default,
    Steering.Off to R.string.steering_off,
)

/**
 * Cuánto reparte el router el tráfico entre los núcleos de su procesador, en Ajustes. Si el router
 * no deja leerlo, no sale.
 */
@Composable
fun SteeringGroup(
    value: Steering?,
    progress: ChangeProgress?,
    error: String?,
    enabled: Boolean = true,
    onChange: (Steering) -> Unit,
) {
    if (value == null) return
    val free = enabled && progress == null
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        progress?.let { ApplyingBanner(it) }
        error?.let { ErrorBanner(it) }
        Column {
            SectionHeader(stringResource(R.string.steering_title))
            GroupCard(Modifier.testTag("router-steering")) {
                OPTIONS.forEachIndexed { i, (option, label) ->
                    CheckRow(
                        stringResource(label),
                        selected = option == value,
                        onClick = { if (option != value) onChange(option) },
                        enabled = free,
                        divider = i < OPTIONS.lastIndex,
                    )
                }
            }
            GroupFooter(stringResource(R.string.steering_footer), Modifier.padding(top = 6.dp))
        }
    }
}
