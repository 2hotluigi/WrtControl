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

/**
 * Pone al día lo que enseña el widget. [reachable]: ¿se llega al router sin levantar el acceso
 * remoto? Si no, solo se lee cuando lo pide el usuario ([run] con `asked`): cada media hora
 * gastaría batería y datos para algo que quizá no mire nadie.
 */
class WidgetRefresh(
    private val connection: StateFlow<Connection>,
    private val monitor: RouterMonitor,
    private val reachable: (Connection.SignedIn) -> Boolean,
    private val update: suspend ((WidgetState) -> WidgetState) -> Unit,
    private val now: () -> Long = System::currentTimeMillis,
) {
    suspend fun run(asked: Boolean) {
        try {
            // Android arranca la app solo para esto: puede que aún esté leyendo el router guardado.
            val signed = connection.first { it != Connection.Loading } as? Connection.SignedIn
            when {
                signed == null -> forget()
                asked || reachable(signed) -> read(signed)
            }
        } finally {
            // También si Android corta el trabajo a medias.
            withContext(NonCancellable) { update { it.copy(refreshing = false) } }
        }
    }

    private suspend fun read(signed: Connection.SignedIn) {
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
            else -> update { WidgetState(summary = summary) }
        }
    }

    /** Sin sesión no queda nada de la casa a la vista. */
    private suspend fun forget() = update { WidgetState(signedIn = false) }
}

/** Lo mismo que lee Inicio. Las redes hacen falta; sin lo demás, se enseña lo que haya. */
internal suspend fun RouterMonitor.readOverview(emptyPassword: Boolean): Overview = coroutineScope {
    val networks = async { interfaces.fresh(REUSE) }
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
