package dev.angel.wrtcontrol.ui.widget

import dev.angel.wrtcontrol.data.Connection
import dev.angel.wrtcontrol.data.Feed
import dev.angel.wrtcontrol.data.RouterMonitor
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
private val READ_TIMEOUT = 45.seconds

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
                else -> update { if (it.summary != null) it.copy(failed = false) else it }
            }
        } finally {
            // También si Android corta el trabajo a medias.
            withContext(NonCancellable) { update { it.copy(refreshing = false) } }
        }
    }

    private suspend fun read(signed: Connection.SignedIn) {
        val before = network()
        val summary = try {
            withTimeoutOrNull(READ_TIMEOUT) { monitor.readOverview(signed.emptyPassword) }?.summary(now())
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") _: Exception) {
            null
        }
        when {
            // El router ya no acepta la contraseña guardada: la app se salió sola.
            connection.value !is Connection.SignedIn -> forget()
            summary == null -> update { it.copy(signedIn = true, failed = true) }
            // Si se cambió de red a medias, no se sabe en cuál contestó.
            else -> {
                val answered = network().takeIf { it == before }
                update { WidgetState(summary = summary, network = answered ?: it.network) }
            }
        }
    }

    /** Sin sesión no queda nada de la casa a la vista. */
    private suspend fun forget() = update { WidgetState(signedIn = false) }
}

/** Lo mismo que lee Inicio. Las redes hacen falta; sin lo demás, se enseña lo que haya. */
internal suspend fun RouterMonitor.readOverview(emptyPassword: Boolean): Overview = coroutineScope {
    // Sin aprovechar nada: también dice que el router contesta en la red de ahora (ver WidgetRefresh).
    val networks = async { interfaces.fresh() }
    val equipment = async { devices.orNull() }
    val family = async { parental.orNull() }
    val cable = async { wanLink.orNull() }
    overview(networks.await(), equipment.await(), family.await(), emptyPassword, cable.await()?.link)
}

private suspend fun <T : Any> Feed<T>.orNull(): T? = try {
    fresh(REUSE)
} catch (e: CancellationException) {
    throw e
} catch (@Suppress("TooGenericExceptionCaught") _: Exception) {
    null
}
