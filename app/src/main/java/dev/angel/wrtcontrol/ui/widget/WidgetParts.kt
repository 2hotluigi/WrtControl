package dev.angel.wrtcontrol.ui.widget

import android.content.Context
import android.text.format.DateUtils
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.ColorFilter
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.Image
import androidx.glance.ImageProvider
import androidx.glance.LocalContext
import androidx.glance.action.ActionParameters
import androidx.glance.action.clickable
import androidx.glance.appwidget.action.ActionCallback
import androidx.glance.appwidget.action.actionRunCallback
import androidx.glance.appwidget.updateAll
import androidx.glance.color.ColorProvider
import androidx.glance.layout.Alignment
import androidx.glance.layout.Box
import androidx.glance.layout.size
import androidx.glance.text.FontWeight
import androidx.glance.text.TextStyle
import dev.angel.wrtcontrol.R
import dev.angel.wrtcontrol.ui.design.DarkPalette
import dev.angel.wrtcontrol.ui.design.LightPalette
import dev.angel.wrtcontrol.ui.design.Palette
import kotlinx.coroutines.flow.first

/** Vuelve a pintar todos los widgets puestos con lo que hay guardado. */
suspend fun updateWidgets(context: Context) {
    HomeWidget().updateAll(context)
    PauseWidget().updateAll(context)
}

/** Se cerró la sesión: no queda nada de la casa a la vista. */
suspend fun forgetWidgets(context: Context) {
    val store = WidgetStore(context)
    val empty = WidgetState(signedIn = false)
    if (store.state.first() == empty) return
    store.update { empty }
    updateWidgets(context)
}

/** El botón de actualizar. */
class RefreshAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        WidgetStore(context).update { it.copy(refreshing = true) }
        updateWidgets(context)
        WidgetWorker.refresh(context, RefreshCause.Asked)
    }
}

/** El mismo papel de la paleta en claro y en oscuro: lo elige el sistema al pintar. */
internal fun color(role: Palette.() -> Color) = ColorProvider(day = LightPalette.role(), night = DarkPalette.role())

@Composable
internal fun RefreshButton(height: Dp = 32.dp) {
    Box(GlanceModifier.size(32.dp, height).clickable(actionRunCallback<RefreshAction>()), contentAlignment = Alignment.Center) {
        Image(
            ImageProvider(R.drawable.ic_restart),
            contentDescription = LocalContext.current.getString(R.string.widget_refresh),
            modifier = GlanceModifier.size(18.dp),
            colorFilter = ColorFilter.tint(color { accent }),
        )
    }
}

/** La hora; con el día delante si no es de hoy. */
internal fun readAt(context: Context, at: Long, now: Long): String {
    val sameDay = DateUtils.formatDateTime(context, at, DAY) == DateUtils.formatDateTime(context, now, DAY)
    return DateUtils.formatDateTime(context, at, if (sameDay) DateUtils.FORMAT_SHOW_TIME else DateUtils.FORMAT_SHOW_TIME or DAY)
}

private const val DAY = DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_NO_YEAR or DateUtils.FORMAT_ABBREV_ALL

internal fun style(size: Int, color: androidx.glance.unit.ColorProvider, weight: FontWeight = FontWeight.Normal) =
    TextStyle(color = color, fontSize = size.sp, fontWeight = weight)
