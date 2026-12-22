package dev.angel.wrtcontrol.ui.widget

import dev.angel.wrtcontrol.data.Connection
import dev.angel.wrtcontrol.data.Feed
import dev.angel.wrtcontrol.data.RouterMonitor
import dev.angel.wrtcontrol.parental.ParentalSnapshot
import dev.angel.wrtcontrol.ui.home.Overview
import dev.angel.wrtcontrol.ui.home.overview
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.seconds

/** Lo más que se espera al router: fuera de casa hay que levantar antes el acceso remoto. */
internal val READ_TIMEOUT = 45.seconds

/** Si la app se acaba de leer lo mismo, vale. */
private val REUSE = 10.seconds

/** Por qué se pone al día el widget. */
enum class RefreshCause {
    /** Lo pidió el usuario: se lee, aunque haya que levantar el acceso remoto. */
    Asked,

    /** Se acaba de dejar la app, que ya estaba hablando con el router. */
    LeftApp,

    /** Cada media hora, sin nadie delante. */
    Periodic,
}

/**
 * Pone al día lo que enseña el widget. [allowed]: ¿se puede leer ahora sin que lo pida nadie? Leer
 * puede mandar la contraseña guardada, así que tiene que ser nuestro router y no otro aparato con
 * su misma dirección. [network]: la red por la que se está llegando directo al router, o null.
 */
class WidgetRefresh(
    private val connection: StateFlow<Connection>,
    private val monitor: RouterMonitor,
    private val allowed: suspend (Connection.SignedIn, RefreshCause) -> Boolean,
    private val update: suspend ((WidgetState) -> WidgetState) -> Unit,
    private val network: () -> String? = { null },
    private val now: () -> Long = System::currentTimeMillis,
) {
    suspend fun run(cause: RefreshCause) {
        try {
            // Android arranca la app solo para esto: puede que aún esté leyendo el router guardado.
            val signed = connection.first { it != Connection.Loading } as? Connection.SignedIn
            when {
                signed == null -> forget()
                cause == RefreshCause.Asked || allowed(signed, cause) -> read(signed)
                // Que no contestara la última vez (quizá en la calle) no dice nada de ahora: queda lo leído, con su hora.
                else -> update { it.copy(signedIn = true, failed = it.failed && it.summary == null) }
            }
        } finally {
            // También si Android corta el trabajo a medias.
            withContext(NonCancellable) { update { it.copy(refreshing = false) } }
        }
    }

    private suspend fun read(signed: Connection.SignedIn) {
        val before = network()
        val started = now()
        val reading = try {
            withTimeoutOrNull(READ_TIMEOUT) { monitor.readHome(signed.emptyPassword) }
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") _: Exception) {
            null
        }
        when {
            // El router ya no acepta la contraseña guardada: la app se salió sola.
            connection.value !is Connection.SignedIn -> forget()
            reading == null -> update { it.copy(signedIn = true, failed = true) }
            // Si se cambió de red a medias, no se sabe en cuál contestó.
            else -> {
                val answered = network().takeIf { it == before }
                val at = now()
                val people = reading.family?.people(at)
                update {
                    // Lo que se esté cambiando desde un widget sigue en marcha: lo quita quien lo hace.
                    WidgetState(
                        summary = reading.overview.summary(at),
                        network = answered ?: it.network,
                        people = people?.keepingNewer(it.people.orEmpty(), started) ?: it.people,
                        changes = it.changes,
                    )
                }
            }
        }
    }

    /** Sin sesión no queda nada de la casa a la vista. */
    private suspend fun forget() = update { WidgetState(signedIn = false) }
}

/** Lo leído del router: lo de Inicio y, si se pudo, lo de Familia. */
internal class HomeReading(val overview: Overview, val family: ParentalSnapshot?)

/** Lo que se confirmó desde un widget mientras se leía ([started]) es más nuevo que lo leído. */
internal fun Map<String, PersonState>.keepingNewer(known: Map<String, PersonState>, started: Long) =
    mapValues { (id, read) -> known[id]?.takeIf { it.at > started } ?: read }

/** Cómo está cada persona, por su identificador. */
internal fun ParentalSnapshot.people(at: Long): Map<String, PersonState> = profiles.associate { it.id to it.personState(routerNow, at) }

/** Lo mismo que lee Inicio. Las redes hacen falta; sin lo demás, se enseña lo que haya. */
internal suspend fun RouterMonitor.readHome(emptyPassword: Boolean): HomeReading = coroutineScope {
    // Sin aprovechar nada: también dice que el router contesta en la red de ahora (ver WidgetRefresh).
    val networks = async { interfaces.fresh() }
    val equipment = async { devices.orNull() }
    val family = async { parental.orNull() }
    val cable = async { wanLink.orNull() }
    val people = family.await()
    HomeReading(overview(networks.await(), equipment.await(), people, emptyPassword, cable.await()?.link), people)
}

internal suspend fun <T : Any> Feed<T>.orNull(): T? = try {
    fresh(REUSE)
} catch (e: CancellationException) {
    throw e
} catch (@Suppress("TooGenericExceptionCaught") _: Exception) {
    null
}
