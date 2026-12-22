package dev.angel.wrtcontrol.ui.widget

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dev.angel.wrtcontrol.parental.Access
import dev.angel.wrtcontrol.parental.Profile
import dev.angel.wrtcontrol.parental.access
import dev.angel.wrtcontrol.parental.nextBlock
import dev.angel.wrtcontrol.ui.home.Overview
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.time.Duration
import java.time.LocalDateTime
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

private val Context.widgetDataStore by preferencesDataStore(name = "widget")

/** Hasta cuándo vale lo leído: el refresco es cada media hora y Android lo puede retrasar. */
private val MAX_AGE = 1.hours

/** Lo más que puede durar un cambio, con lo que tarde el router en deshacerlo: después, su aviso se quedó colgado. */
private val MAX_CHANGE = 5.minutes

/** Lo que "Estado de casa" recuerda: solo cifras, sin nombres ni direcciones (la pantalla de inicio la ve cualquiera). */
@Serializable
data class HomeSummary(
    val online: Boolean,
    /** Los que están en línea; null si el router no deja saberlo. */
    val onlineDevices: Int?,
    /** Los que esperan aprobación. */
    val newDevices: Int,
    /** Cuándo se leyó, en milisegundos del reloj del teléfono. */
    val at: Long,
)

/** Cómo está el internet de una persona (ver `Access`). */
@Serializable
enum class PersonAccess { Allowed, NoDevices, Paused, Blocked, ExtraTime }

/** Una persona de Familia. Las horas, en milisegundos del reloj del teléfono. */
@Serializable
data class PersonState(
    val name: String,
    val access: PersonAccess,
    /** Cuándo cambia solo: el fin de la pausa, del horario o del tiempo extra, o el próximo horario. null: no cambia. */
    val changesAt: Long?,
    /** Cuándo se leyó. */
    val at: Long,
) {
    /** ¿Sigue en pausa? La que tenía fin se quita sola en el router. */
    fun paused(now: Long): Boolean = access == PersonAccess.Paused && (changesAt == null || now < changesAt)
}

/** Cómo está esta persona a la hora [routerNow] del router, que es [at] en el teléfono. */
fun Profile.personState(routerNow: LocalDateTime, at: Long): PersonState {
    val access = access(routerNow)
    val (kind, changes) = when (access) {
        Access.Allowed -> PersonAccess.Allowed to nextBlock(routerNow)
        Access.NoDevices -> PersonAccess.NoDevices to null
        is Access.Paused -> PersonAccess.Paused to access.until
        is Access.Blocked -> PersonAccess.Blocked to access.until
        is Access.ExtraTime -> PersonAccess.ExtraTime to access.until
    }
    return PersonState(name, kind, changes?.let { at + Duration.between(routerNow, it).toMillis() }, at)
}

/** Un cambio pedido desde un widget que aún no ha terminado. */
@Serializable
data class WidgetChange(val pausing: Boolean, val at: Long)

/**
 * Lo que enseñan los widgets. [summary] es lo último que se leyó, aunque la última vez ([failed]) no
 * se llegara al router: el widget dice siempre de cuándo es. [network]: la red en la que se llegó
 * directo al router (ver `wifiNetwork`), la única en la que se vuelve a leer sin que lo pida nadie.
 *
 * [people]: las personas de Familia, por su identificador; null si aún no se han podido leer.
 * [changes]: lo que se está cambiando ahora, y [changeFailed], de quién no se pudo, por el mismo
 * identificador.
 *
 * Sin `companion` privado: por él pasa quien guarda y lee este JSON, y fallaría al ejecutarse.
 */
@Serializable
data class WidgetState(
    val signedIn: Boolean = true,
    val summary: HomeSummary? = null,
    val failed: Boolean = false,
    val refreshing: Boolean = false,
    val network: String? = null,
    val people: Map<String, PersonState>? = null,
    val changes: Map<String, WidgetChange> = emptyMap(),
    val changeFailed: Set<String> = emptySet(),
) {
    /** ¿Se puede dar por bueno lo que enseña? Si es viejo o no se llegó al router, no se pinta de verde. */
    fun current(now: Long): Boolean {
        val age = now - (summary?.at ?: return false)
        return !failed && age in 0..MAX_AGE.inWholeMilliseconds
    }

    /** Lo mismo para una persona: tampoco si desde entonces le tocaba cambiar. */
    fun current(person: PersonState, now: Long): Boolean =
        !failed && now - person.at in 0..MAX_AGE.inWholeMilliseconds && (person.changesAt == null || now < person.changesAt)

    /** El cambio en marcha de [person], o null. */
    fun changing(person: String, now: Long): WidgetChange? =
        changes[person]?.takeIf { now - it.at in 0..MAX_CHANGE.inWholeMilliseconds }
}

fun Overview.summary(at: Long) = HomeSummary(online, onlineDevices, newDevices, at)

/** Guarda lo de los widgets: Android puede volver a pintarlos sin que la app esté en marcha. */
class WidgetStore(private val context: Context) {

    val state: Flow<WidgetState> = context.widgetDataStore.data.map { decode(it[STATE]) }

    suspend fun update(change: (WidgetState) -> WidgetState) {
        context.widgetDataStore.edit { it[STATE] = json.encodeToString(change(decode(it[STATE]))) }
    }

    private fun decode(text: String?): WidgetState = try {
        text?.let { json.decodeFromString<WidgetState>(it) } ?: WidgetState()
    } catch (_: SerializationException) {
        WidgetState() // de otra versión de la app: se vuelve a leer del router
    }

    /** De quién es cada widget "Pausar internet": el número que le da Android → el identificador de la persona. */
    val chosen: Flow<Map<Int, String>> = context.widgetDataStore.data.map { decodeChosen(it[CHOSEN]) }

    suspend fun choose(widget: Int, person: String) = updateChosen { it + (widget to person) }

    suspend fun forget(widgets: Set<Int>) = updateChosen { it - widgets }

    private suspend fun updateChosen(change: (Map<Int, String>) -> Map<Int, String>) {
        context.widgetDataStore.edit { it[CHOSEN] = json.encodeToString(change(decodeChosen(it[CHOSEN]))) }
    }

    private fun decodeChosen(text: String?): Map<Int, String> = try {
        text?.let { json.decodeFromString<Map<Int, String>>(it) }.orEmpty()
    } catch (_: SerializationException) {
        emptyMap()
    }

    private companion object {
        val STATE = stringPreferencesKey("state")
        val CHOSEN = stringPreferencesKey("chosen")
        val json = Json { ignoreUnknownKeys = true }
    }
}
