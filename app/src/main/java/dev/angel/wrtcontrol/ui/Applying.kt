package dev.angel.wrtcontrol.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import dev.angel.wrtcontrol.R
import dev.angel.wrtcontrol.parental.ApplyPhase
import dev.angel.wrtcontrol.text

private const val STILL_PROGRESS = 0.4f
private val FloatingElevation = 6.dp

/** Los pasos de un cambio que sale bien, en orden. */
private val STEPS = listOf(
    ApplyPhase.Applying to R.string.apply_step_apply,
    ApplyPhase.Verifying to R.string.apply_step_verify,
    ApplyPhase.Confirming to R.string.apply_step_confirm,
)

/**
 * Un cambio en curso en el router, igual en todas las pantallas: qué se hace, por cuál de los tres
 * pasos va (aplicar, comprobar, confirmar) y qué pasa si falla. Mientras se deshace, lo dice. Los
 * cambios que no se aplican con reversión (instalar un paquete) solo enseñan qué se hace.
 */
@Composable
fun ApplyingBanner(progress: ChangeProgress, modifier: Modifier = Modifier, floating: Boolean = false) {
    val reverting = progress.phase == ApplyPhase.Reverting
    val colors = MaterialTheme.colorScheme
    Surface(
        color = if (reverting) colors.errorContainer else colors.secondaryContainer,
        contentColor = if (reverting) colors.onErrorContainer else colors.onSecondaryContainer,
        shape = MaterialTheme.shapes.medium,
        shadowElevation = if (floating) FloatingElevation else 0.dp,
        modifier = modifier.fillMaxWidth().testTag(if (floating) "applying-floating" else "applying"),
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(progress.label.text(), style = MaterialTheme.typography.bodyMedium)
            // En las vistas previas y las capturas, quieta: una animación sin fin no las deja terminar.
            if (LocalInspectionMode.current) {
                LinearProgressIndicator(progress = { STILL_PROGRESS }, modifier = Modifier.fillMaxWidth())
            } else {
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            val phase = progress.phase
            if (phase != null && !reverting) Steps(phase)
            if (phase != null) Text(stringResource(phase.explanation), style = MaterialTheme.typography.bodySmall)
        }
    }
}

/**
 * La misma tarjeta, flotando arriba de la pantalla cuando la lista ya no enseña su principio (donde
 * va la de siempre): quien pausa a alguien o cambia sus aparatos más abajo ve que el cambio está en
 * marcha sin tener que subir. Tapa lo de arriba solo mientras dura el cambio, y entonces los
 * controles están desactivados.
 */
@Composable
fun BoxScope.FloatingApplying(progress: ChangeProgress?, list: LazyListState) {
    val scrolled by remember(list) { derivedStateOf { list.firstVisibleItemIndex > 0 || list.firstVisibleItemScrollOffset > 0 } }
    FloatingApplying(progress, scrolled)
}

/** Lo mismo para una pantalla con `verticalScroll`. */
@Composable
fun BoxScope.FloatingApplying(progress: ChangeProgress?, scroll: ScrollState) {
    val scrolled by remember(scroll) { derivedStateOf { scroll.value > 0 } }
    FloatingApplying(progress, scrolled)
}

@Composable
internal fun BoxScope.FloatingApplying(progress: ChangeProgress?, scrolled: Boolean) {
    // Al acabar el cambio, la tarjeta se va con el último texto que tenía, no vacía.
    val last = remember { mutableStateOf(progress) }
    if (progress != null) last.value = progress
    AnimatedVisibility(
        visible = progress != null && scrolled,
        modifier = Modifier.align(Alignment.TopCenter).zIndex(1f).padding(horizontal = 16.dp, vertical = 4.dp),
        enter = slideInVertically { -it } + fadeIn(),
        exit = slideOutVertically { -it } + fadeOut(),
    ) {
        last.value?.let { ApplyingBanner(it, floating = true) }
    }
}

@Composable
private fun Steps(current: ApplyPhase) {
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        STEPS.forEachIndexed { index, (phase, label) ->
            val active = phase == current
            Text(
                stringResource(R.string.apply_step, index + 1, stringResource(label)),
                style = MaterialTheme.typography.labelMedium,
                fontWeight = if (active) FontWeight.Bold else FontWeight.Normal,
                color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private val ApplyPhase.explanation: Int
    get() = when (this) {
        ApplyPhase.Applying -> R.string.apply_phase_applying
        ApplyPhase.Verifying -> R.string.apply_phase_verifying
        ApplyPhase.Confirming -> R.string.apply_phase_confirming
        ApplyPhase.Reverting -> R.string.apply_phase_reverting
    }
