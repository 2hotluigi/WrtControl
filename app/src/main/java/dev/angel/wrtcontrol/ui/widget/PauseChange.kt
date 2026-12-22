package dev.angel.wrtcontrol.ui.widget

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import dev.angel.wrtcontrol.WrtApp
import dev.angel.wrtcontrol.data.Connection
import dev.angel.wrtcontrol.data.RouterAccess
import dev.angel.wrtcontrol.data.RouterMonitor
import dev.angel.wrtcontrol.parental.ParentalConfig
import dev.angel.wrtcontrol.parental.Pause
import dev.angel.wrtcontrol.parental.verifiedFeatures
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.time.LocalDateTime
import kotlin.time.Duration.Companion.minutes

/** Un toque que no se pudo atender en este rato ya no vale: nadie espera que alguien se quede sin internet más tarde. */
private val MAX_WAIT = 2.minutes

/** Lo que se tocó en un widget: pausar a [person] [minutes] minutos, o reanudar si es null. [at]: cuándo. */
data class PauseRequest(val person: String, val minutes: Long?, val at: Long)

/** La persona ya no está en Familia (o es otro router), o se tardó demasiado en llegar a él: no se escribe nada. */
private class NotPausedException(why: String) : Exception(why)

/**
 * Pausa o reanuda a una persona desde su widget, igual que desde Familia: con `applySafely`, así que
 * si algo falla o Android corta el trabajo a medias, el router lo deshace solo. No apunta este
 * teléfono entre los que administran: fuera de casa, su IP puede ser la de otro aparato de la casa.
 */
class PauseChange(
    private val connection: StateFlow<Connection>,
    private val router: RouterAccess,
    private val monitor: RouterMonitor,
    private val update: suspend ((WidgetState) -> WidgetState) -> Unit,
    private val now: () -> Long = System::currentTimeMillis,
) {
    /** Hace lo pedido y devuelve la configuración que quedó, o null si no se pudo. [repeated]: Android ya lo había empezado. */
    suspend fun run(request: PauseRequest, repeated: Boolean): ParentalConfig? {
        var done: ParentalConfig? = null
        try {
            val signed = connection.first { it != Connection.Loading } is Connection.SignedIn
            if (signed && !repeated && request.inTime()) {
                done = apply(request)
                // No se sabe cómo quedó: se mira. Solo ahora que se acaba de tocar, no si Android lo repite más tarde.
                if (done == null) reread()
            }
        } finally {
            withContext(NonCancellable) {
                val signedOut = connection.value is Connection.SignedOut
                update {
                    when {
                        signedOut -> WidgetState(signedIn = false)
                        done != null -> it.copy(changes = it.changes - request.person, changeFailed = it.changeFailed - request.person)
                        else -> it.copy(changes = it.changes - request.person, changeFailed = it.changeFailed + request.person)
                    }
                }
            }
        }
        return done
    }

    private fun PauseRequest.inTime() = now() - at in 0..MAX_WAIT.inWholeMilliseconds

    private suspend fun reread() {
        val family = withTimeoutOrNull(READ_TIMEOUT) { monitor.parental.orNull() } ?: return
        val people = family.people(now())
        update { it.copy(people = people) }
    }

    private suspend fun apply(request: PauseRequest): ParentalConfig? = try {
        // La hora del router y, a la vez, la del teléfono: aplicar el cambio tarda.
        var clock: Pair<LocalDateTime, Long>? = null
        val config = router.use { api ->
            api.parental.updateProfiles { profiles, routerNow ->
                if (profiles.none { it.id == request.person }) throw NotPausedException("La persona del widget no está en el router")
                // Otra vez: puede haber esperado a que acabara otro cambio.
                if (!request.inTime()) throw NotPausedException("Se tardó demasiado en llegar al router")
                clock = routerNow to now()
                val pause = request.minutes?.let { Pause.Until(routerNow.plusMinutes(it).withNano(0)) }
                profiles.map { if (it.id == request.person) it.copy(pause = pause) else it }
            }
        }
        // Lo que confirmó el router, sin esperar a volver a leerlo.
        val person = config.profiles.firstOrNull { it.id == request.person }
        val time = clock
        if (person != null && time != null) {
            val shown = person.personState(time.first, time.second).copy(at = now())
            update { it.copy(failed = false, people = it.people.orEmpty() + (person.id to shown)) }
        }
        config
    } catch (e: CancellationException) {
        throw e
    } catch (@Suppress("TooGenericExceptionCaught") _: Exception) {
        null
    } finally {
        monitor.parental.refresh()
    }
}

/** Aplica en el router lo que se tocó en un widget "Pausar internet". */
class PauseWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val app = applicationContext as WrtApp
        val repository = app.repository
        val store = WidgetStore(app)
        val person = inputData.getString(PERSON) ?: return Result.success()
        val request = PauseRequest(person, inputData.getLong(MINUTES, 0).takeIf { it > 0 }, inputData.getLong(ASKED_AT, 0))
        try {
            val change = PauseChange(repository.state, repository, repository.monitor, store::update)
            val repeated = runAttemptCount > 0
            val config = change.run(request, repeated)
            // Quizá llegó a cambiarse antes de que Android lo cortara: se mira, si se puede sin que lo pida nadie.
            if (repeated) WidgetWorker.refresh(app, RefreshCause.Periodic)
            config?.verifiedFeatures()?.forEach { repository.markVerified(it) }
        } finally {
            withContext(NonCancellable) { updateWidgets(app) }
        }
        WidgetWorker.refreshAtNextChange(app, store)
        return Result.success()
    }

    companion object {
        private const val NAME = "widget-pause"
        private const val PERSON = "person"
        private const val MINUTES = "minutes"
        private const val ASKED_AT = "at"

        /** Uno detrás de otro: nunca se corta un cambio que ya está en el router por tocar otro widget. */
        fun enqueue(context: Context, request: PauseRequest) {
            val data = workDataOf(PERSON to request.person, MINUTES to (request.minutes ?: 0L), ASKED_AT to request.at)
            val work = OneTimeWorkRequestBuilder<PauseWorker>().setInputData(data).urgent().build()
            WorkManager.getInstance(context).enqueueUniqueWork(NAME, ExistingWorkPolicy.APPEND_OR_REPLACE, work)
        }
    }
}
