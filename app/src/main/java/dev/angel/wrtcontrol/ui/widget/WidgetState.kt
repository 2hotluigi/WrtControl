package dev.angel.wrtcontrol.ui.widget

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dev.angel.wrtcontrol.ui.home.Overview
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlin.time.Duration.Companion.hours

private val Context.widgetDataStore by preferencesDataStore(name = "widget")

/** Hasta cuándo vale lo leído: el refresco es cada media hora y Android lo puede retrasar. */
private val MAX_AGE = 1.hours

/** Lo que el widget recuerda de casa: solo cifras, sin nombres ni direcciones (la pantalla de inicio la ve cualquiera). */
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

/**
 * Lo que enseña el widget. [summary] es lo último que se leyó, aunque la última vez ([failed]) no
 * se llegara al router: el widget dice siempre de cuándo es. [network]: la red en la que se llegó
 * directo al router (ver `wifiNetwork`), la única en la que se vuelve a leer sin que lo pida nadie.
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
) {
    /** ¿Se puede dar por bueno lo que enseña? Si es viejo o no se llegó al router, no se pinta de verde. */
    fun current(now: Long): Boolean {
        val age = now - (summary?.at ?: return false)
        return !failed && age in 0..MAX_AGE.inWholeMilliseconds
    }
}

fun Overview.summary(at: Long) = HomeSummary(online, onlineDevices, newDevices, at)

/** Guarda lo del widget: Android puede volver a pintarlo sin que la app esté en marcha. */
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

    private companion object {
        val STATE = stringPreferencesKey("state")
        val json = Json { ignoreUnknownKeys = true }
    }
}
