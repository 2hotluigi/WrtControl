package dev.angel.wrtcontrol.ui.widget

import android.content.Context
import android.text.format.DateUtils
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.ColorFilter
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.Image
import androidx.glance.ImageProvider
import androidx.glance.LocalContext
import androidx.glance.LocalSize
import androidx.glance.action.ActionParameters
import androidx.glance.action.actionStartActivity
import androidx.glance.action.clickable
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import androidx.glance.appwidget.SizeMode
import androidx.glance.appwidget.action.ActionCallback
import androidx.glance.appwidget.action.actionRunCallback
import androidx.glance.appwidget.appWidgetBackground
import androidx.glance.appwidget.cornerRadius
import androidx.glance.appwidget.provideContent
import androidx.glance.appwidget.updateAll
import androidx.glance.background
import androidx.glance.color.ColorProvider
import androidx.glance.layout.Alignment
import androidx.glance.layout.Box
import androidx.glance.layout.Column
import androidx.glance.layout.ColumnScope
import androidx.glance.layout.Row
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.padding
import androidx.glance.layout.size
import androidx.glance.layout.width
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import dev.angel.wrtcontrol.MainActivity
import dev.angel.wrtcontrol.R
import dev.angel.wrtcontrol.ui.design.DarkPalette
import dev.angel.wrtcontrol.ui.design.LightPalette
import dev.angel.wrtcontrol.ui.design.Palette
import kotlinx.coroutines.flow.first

/** "Estado de casa": si hay internet, cuántos aparatos hay en línea y si alguno espera aprobación. */
class HomeWidget : GlanceAppWidget() {

    override val sizeMode = SizeMode.Responsive(setOf(SMALL, WIDE))

    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val states = WidgetStore(context).state
        val first = states.first()
        provideContent {
            val state by states.collectAsState(first)
            HomeWidgetContent(state, System.currentTimeMillis())
        }
    }

    companion object {
        val SMALL = DpSize(110.dp, 100.dp)
        val WIDE = DpSize(220.dp, 100.dp)
    }
}

class HomeWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = HomeWidget()

    /** Se puso el primero. */
    override fun onEnabled(context: Context) {
        super.onEnabled(context)
        WidgetWorker.schedule(context)
        WidgetWorker.refresh(context, RefreshCause.Asked)
    }

    /** Se quitó el último: no se vuelve a leer del router. */
    override fun onDisabled(context: Context) {
        super.onDisabled(context)
        WidgetWorker.cancel(context)
    }
}

/** El botón de actualizar. */
class RefreshAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        WidgetStore(context).update { it.copy(refreshing = true) }
        HomeWidget().updateAll(context)
        WidgetWorker.refresh(context, RefreshCause.Asked)
    }
}

/** El mismo papel de la paleta en claro y en oscuro: lo elige el sistema al pintar. */
private fun color(role: Palette.() -> Color) = ColorProvider(day = LightPalette.role(), night = DarkPalette.role())

@Composable
internal fun HomeWidgetContent(state: WidgetState, now: Long) {
    Column(
        GlanceModifier.fillMaxSize().appWidgetBackground().background(color { card }).cornerRadius(18.dp).padding(12.dp)
            .clickable(actionStartActivity<MainActivity>()),
    ) {
        val summary = state.summary
        if (!state.signedIn || summary == null) {
            Message(state)
        } else {
            Header(state, summary, state.current(now))
            Spacer(GlanceModifier.defaultWeight())
            Devices(summary)
            Spacer(GlanceModifier.defaultWeight())
            Footer(state, summary, now)
        }
    }
}

/** Sin nada que enseñar todavía: sin router, sin haber leído o sin haber llegado a él. */
@Composable
private fun ColumnScope.Message(state: WidgetState) {
    val context = LocalContext.current
    val text = when {
        !state.signedIn -> R.string.widget_signed_out
        state.failed && !state.refreshing -> R.string.widget_unreachable
        else -> R.string.widget_loading
    }
    Text(context.getString(R.string.widget_name), style = style(14, color { label }, FontWeight.Bold), maxLines = 1)
    Text(context.getString(text), style = style(12, color { secondary }), maxLines = 3)
    Spacer(GlanceModifier.defaultWeight())
    if (state.failed) {
        Row(GlanceModifier.fillMaxWidth(), horizontalAlignment = Alignment.End) { RefreshButton() }
    }
}

/** Si hay internet; si la última vez el router no contestó, eso es lo primero que hay que saber. */
@Composable
private fun Header(state: WidgetState, summary: HomeSummary, current: Boolean) {
    val dot = when {
        !current -> color { tertiary }
        summary.online -> color { good }
        else -> color { bad }
    }
    val title = when {
        state.failed -> R.string.widget_no_answer
        summary.online -> R.string.overview_connected
        else -> R.string.overview_disconnected
    }
    Row(GlanceModifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Box(GlanceModifier.size(9.dp).background(dot).cornerRadius(5.dp)) {}
        Spacer(GlanceModifier.width(6.dp))
        Text(LocalContext.current.getString(title), style = style(14, color { label }, FontWeight.Bold), maxLines = 1)
    }
}

@Composable
private fun RefreshButton() {
    Box(GlanceModifier.size(32.dp).clickable(actionRunCallback<RefreshAction>()), contentAlignment = Alignment.Center) {
        Image(
            ImageProvider(R.drawable.ic_restart),
            contentDescription = LocalContext.current.getString(R.string.widget_refresh),
            modifier = GlanceModifier.size(18.dp),
            colorFilter = ColorFilter.tint(color { accent }),
        )
    }
}

/** Cuántos en línea y, si los hay, cuántos esperan: al lado si cabe y debajo si no. */
@Composable
private fun Devices(summary: HomeSummary) {
    val resources = LocalContext.current.resources
    val online = summary.onlineDevices?.let { resources.getQuantityString(R.plurals.widget_online, it, it) }
    val waiting = summary.newDevices.takeIf { it > 0 }?.let { resources.getQuantityString(R.plurals.widget_waiting, it, it) }
    val wide = LocalSize.current.width >= HomeWidget.WIDE.width
    if (wide) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            online?.let { Text(it, style = style(16, color { label }, FontWeight.Medium), maxLines = 1) }
            if (online != null && waiting != null) Spacer(GlanceModifier.width(12.dp))
            waiting?.let { Text(it, style = style(13, color { warning }, FontWeight.Medium), maxLines = 1) }
        }
    } else {
        online?.let { Text(it, style = style(14, color { label }, FontWeight.Medium), maxLines = 1) }
        waiting?.let { Text(it, style = style(12, color { warning }, FontWeight.Medium), maxLines = 1) }
    }
}

/** De cuándo es lo que se ve, y el botón de actualizar. */
@Composable
private fun Footer(state: WidgetState, summary: HomeSummary, now: Long) {
    val context = LocalContext.current
    val at = readAt(context, summary.at, now)
    val text = when {
        state.refreshing -> context.getString(R.string.widget_refreshing)
        state.failed -> context.getString(R.string.widget_stale, at)
        else -> context.getString(R.string.widget_updated, at)
    }
    Row(GlanceModifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(text, GlanceModifier.defaultWeight(), style = style(11, color { secondary }), maxLines = 2)
        RefreshButton()
    }
}

/** La hora; con el día delante si no es de hoy. */
private fun readAt(context: Context, at: Long, now: Long): String {
    val sameDay = DateUtils.formatDateTime(context, at, DAY) == DateUtils.formatDateTime(context, now, DAY)
    return DateUtils.formatDateTime(context, at, if (sameDay) DateUtils.FORMAT_SHOW_TIME else DateUtils.FORMAT_SHOW_TIME or DAY)
}

private const val DAY = DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_NO_YEAR or DateUtils.FORMAT_ABBREV_ALL

private fun style(size: Int, color: androidx.glance.unit.ColorProvider, weight: FontWeight = FontWeight.Normal) =
    TextStyle(color = color, fontSize = size.sp, fontWeight = weight)
