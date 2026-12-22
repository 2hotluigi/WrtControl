package dev.angel.wrtcontrol.ui.widget

import android.app.KeyguardManager
import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.LocalContext
import androidx.glance.LocalSize
import androidx.glance.action.Action
import androidx.glance.action.ActionParameters
import androidx.glance.action.actionParametersOf
import androidx.glance.action.actionStartActivity
import androidx.glance.action.clickable
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetManager
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import androidx.glance.appwidget.SizeMode
import androidx.glance.appwidget.action.ActionCallback
import androidx.glance.appwidget.action.actionRunCallback
import androidx.glance.appwidget.action.actionStartActivity
import androidx.glance.appwidget.appWidgetBackground
import androidx.glance.appwidget.cornerRadius
import androidx.glance.appwidget.provideContent
import androidx.glance.background
import androidx.glance.layout.Alignment
import androidx.glance.layout.Box
import androidx.glance.layout.Column
import androidx.glance.layout.ColumnScope
import androidx.glance.layout.Row
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.height
import androidx.glance.layout.padding
import androidx.glance.layout.size
import androidx.glance.layout.width
import androidx.glance.semantics.contentDescription
import androidx.glance.semantics.semantics
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import dev.angel.wrtcontrol.MainActivity
import dev.angel.wrtcontrol.R
import dev.angel.wrtcontrol.WrtApp
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** Lo que se ofrece: minutos, texto corto y texto entero (para los lectores de pantalla). */
private class PauseOption(val minutes: Long, val short: Int, val full: Int)

private val HOUR = PauseOption(60, R.string.pause_widget_pause_hour, R.string.pause_widget_pause_hour)
private val OPTIONS = listOf(
    PauseOption(30, R.string.device_pause_30, R.string.pause_widget_pause_30),
    PauseOption(60, R.string.device_pause_60, R.string.pause_widget_pause_hour),
    PauseOption(120, R.string.device_pause_120, R.string.pause_widget_pause_120),
)

/** "Pausar internet": una persona de Familia, cómo está y un botón para dejarla sin internet o devolvérselo. */
class PauseWidget : GlanceAppWidget() {

    override val sizeMode = SizeMode.Responsive(setOf(HomeWidget.SMALL, HomeWidget.WIDE))

    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val store = WidgetStore(context)
        val widget = GlanceAppWidgetManager(context).getAppWidgetId(id)
        val lock = (context.applicationContext as WrtApp).settings.appLock
        val firstState = store.state.first()
        val firstChosen = store.chosen.first()
        val firstLock = lock.first()
        provideContent {
            val state by store.state.collectAsState(firstState)
            val chosen by store.chosen.collectAsState(firstChosen)
            val locked by lock.collectAsState(firstLock)
            PauseWidgetContent(state, chosen[widget], locked, setupIntent(context, widget), System.currentTimeMillis())
        }
    }
}

private fun setupIntent(context: Context, widget: Int) =
    Intent(context, PauseWidgetSetup::class.java).putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widget)

class PauseWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = PauseWidget()

    override fun onDeleted(context: Context, appWidgetIds: IntArray) {
        super.onDeleted(context, appWidgetIds)
        val app = context.applicationContext as WrtApp
        app.appScope.launch { WidgetStore(app).forget(appWidgetIds.toSet()) }
    }

    override fun onDisabled(context: Context) {
        super.onDisabled(context)
        WidgetWorker.cancelIfNonePlaced(context)
    }
}

/** Pausar o reanudar, según [MINUTES], a la persona que se veía en el widget al tocarlo. */
class PauseAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        val person = parameters[PERSON] ?: return
        val minutes = parameters[MINUTES]?.takeIf { it > 0 }
        val app = context.applicationContext as WrtApp
        // El widget puede estar en la pantalla de bloqueo, o haberse pintado antes de activar el bloqueo de la app.
        val phoneLocked = context.getSystemService(KeyguardManager::class.java)?.isDeviceLocked == true
        val store = WidgetStore(context)
        val now = System.currentTimeMillis()
        var accepted = false
        if (!phoneLocked && !app.settings.appLock.first()) {
            store.update {
                // Dos toques seguidos son uno.
                accepted = it.changing(person, now) == null
                if (accepted) {
                    it.copy(changes = it.changes + (person to WidgetChange(minutes != null, now)), changeFailed = it.changeFailed - person)
                } else {
                    it
                }
            }
        }
        if (accepted) PauseWorker.enqueue(context, PauseRequest(person, minutes, now))
        updateWidgets(context)
    }

    companion object {
        val PERSON = ActionParameters.Key<String>("person")

        /** 0: reanudar. */
        val MINUTES = ActionParameters.Key<Long>("minutes")
    }
}

/** [person]: de quién es, o null si aún no se ha elegido. [locked]: la app pide la huella, así que solo se cambia dentro de ella. */
@Composable
internal fun PauseWidgetContent(state: WidgetState, person: String?, locked: Boolean, setup: Intent, now: Long) {
    val shown = person?.let { state.people?.get(it) }
    val choose = state.signedIn && (person == null || (state.people != null && shown == null))
    Column(
        GlanceModifier.fillMaxSize().appWidgetBackground().background(color { card }).cornerRadius(18.dp)
            .padding(horizontal = 12.dp, vertical = 7.dp)
            .clickable(if (choose) actionStartActivity(setup) else actionStartActivity<MainActivity>()),
    ) {
        if (state.signedIn && person != null && shown != null) {
            Person(state, person, shown, locked, now)
        } else {
            Message(state, person)
        }
    }
}

/** Sin nadie que enseñar: sin router, sin haber elegido, sin haber leído o porque ya no está. */
@Composable
private fun Message(state: WidgetState, person: String?) {
    val context = LocalContext.current
    val text = when {
        !state.signedIn -> R.string.widget_signed_out
        person == null -> R.string.pause_widget_choose
        state.people != null -> R.string.pause_widget_gone
        state.failed && !state.refreshing -> R.string.widget_unreachable
        else -> R.string.widget_loading
    }
    Text(context.getString(R.string.pause_widget_name), style = style(14, color { label }, FontWeight.Bold), maxLines = 1)
    Text(context.getString(text), style = style(12, color { secondary }), maxLines = 4)
}

@Composable
private fun ColumnScope.Person(state: WidgetState, id: String, person: PersonState, locked: Boolean, now: Long) {
    val context = LocalContext.current
    val current = state.current(person, now)
    val change = state.changing(id, now)
    Row(GlanceModifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        val dot = when {
            !current -> color { tertiary }
            person.access == PersonAccess.Paused || person.access == PersonAccess.Blocked -> color { bad }
            else -> color { good }
        }
        Box(GlanceModifier.size(9.dp).background(dot).cornerRadius(5.dp)) {}
        Spacer(GlanceModifier.width(6.dp))
        Text(person.name, GlanceModifier.defaultWeight(), style = style(14, color { label }, FontWeight.Bold), maxLines = 1)
        if (change == null) RefreshButton(height = 24.dp)
    }
    val status = statusText(state, id, person, current, now)
    val wide = LocalSize.current.width >= HomeWidget.WIDE.width
    // A lo ancho, los botones solo dicen cuánto.
    val text = if (wide && change == null && person.pausable(now)) context.getString(R.string.pause_widget_pause_for, status) else status
    // Si falta sitio, se corta el texto y no los botones.
    Text(text, GlanceModifier.defaultWeight(), style = style(12, color { secondary }), maxLines = 2)
    if (change == null) Buttons(id, person, locked, now)
}

@Composable
private fun statusText(state: WidgetState, id: String, person: PersonState, current: Boolean, now: Long): String {
    val context = LocalContext.current
    val change = state.changing(id, now)
    return when {
        change != null -> context.getString(if (change.pausing) R.string.pause_widget_pausing else R.string.pause_widget_resuming)
        id in state.changeFailed -> context.getString(R.string.pause_widget_failed)
        state.refreshing -> context.getString(R.string.widget_refreshing)
        // Puede haber cambiado desde entonces: se dice de cuándo es, no cómo estaba.
        !current -> context.getString(R.string.widget_stale, readAt(context, person.at, now))
        else -> accessText(context, person, now)
    }
}

private fun accessText(context: Context, person: PersonState, now: Long): String {
    val until = person.changesAt?.let { readAt(context, it, now) }
    val timed = when (person.access) {
        PersonAccess.Paused -> R.string.pause_widget_paused_until
        PersonAccess.Blocked -> R.string.pause_widget_blocked_until
        PersonAccess.ExtraTime -> R.string.pause_widget_extra_until
        PersonAccess.Allowed, PersonAccess.NoDevices -> null
    }
    return when {
        timed != null && until != null -> context.getString(timed, until)
        person.access == PersonAccess.Paused -> context.getString(R.string.pause_widget_paused)
        person.access == PersonAccess.NoDevices -> context.getString(R.string.parental_access_no_devices)
        else -> context.getString(R.string.pause_widget_allowed)
    }
}

/** ¿Tiene sentido pausarla? Fuera de horario o sin aparatos no hay nada que pausar. */
private fun PersonState.pausable(now: Long): Boolean {
    val offHours = access == PersonAccess.Blocked && (changesAt == null || now < changesAt)
    return !paused(now) && !offHours && access != PersonAccess.NoDevices
}

/** En pausa, reanudar; si no, pausar. */
@Composable
private fun Buttons(id: String, person: PersonState, locked: Boolean, now: Long) {
    val context = LocalContext.current
    fun action(minutes: Long): Action =
        if (locked) {
            actionStartActivity<MainActivity>()
        } else {
            actionRunCallback<PauseAction>(actionParametersOf(PauseAction.PERSON to id, PauseAction.MINUTES to minutes))
        }
    when {
        person.paused(now) -> {
            val label = context.getString(R.string.parental_resume)
            Button(label, label, action(0), GlanceModifier.fillMaxWidth())
        }
        !person.pausable(now) -> {}
        LocalSize.current.width >= HomeWidget.WIDE.width -> Row(GlanceModifier.fillMaxWidth()) {
            OPTIONS.forEachIndexed { i, option ->
                if (i > 0) Spacer(GlanceModifier.width(6.dp))
                val description = context.getString(option.full)
                Button(context.getString(option.short), description, action(option.minutes), GlanceModifier.defaultWeight())
            }
        }
        else -> Button(context.getString(HOUR.short), context.getString(HOUR.full), action(HOUR.minutes), GlanceModifier.fillMaxWidth())
    }
}

@Composable
private fun Button(label: String, description: String, action: Action, modifier: GlanceModifier) {
    Box(
        modifier.height(32.dp).background(color { accent }).cornerRadius(16.dp).clickable(action)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        Text(label, style = style(13, color { Color.White }, FontWeight.Medium), maxLines = 1)
    }
}
