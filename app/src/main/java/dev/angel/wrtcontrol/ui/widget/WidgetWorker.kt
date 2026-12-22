package dev.angel.wrtcontrol.ui.widget

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.os.Build
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import dev.angel.wrtcontrol.WrtApp
import dev.angel.wrtcontrol.data.Connection
import dev.angel.wrtcontrol.data.Link
import dev.angel.wrtcontrol.data.RouterAddress
import dev.angel.wrtcontrol.ui.parental.onWifiBehind
import dev.angel.wrtcontrol.ui.parental.wifiNetwork
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.minutes

/** Lee del router y vuelve a pintar los widgets. */
class WidgetWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val app = applicationContext as WrtApp
        val repository = app.repository
        val store = WidgetStore(app)
        WidgetRefresh(
            connection = repository.state,
            monitor = repository.monitor,
            allowed = { signed, cause -> allowed(signed, cause, store.state.first().network) },
            update = store::update,
            network = { if (repository.transport?.link?.value == Link.Direct) wifiNetwork(app) else null },
        ).run(RefreshCause.entries.firstOrNull { it.name == inputData.getString(CAUSE) } ?: RefreshCause.Periodic)
        // También sin haber leído: lo que era de ahora puede haberse quedado viejo.
        updateWidgets(app)
        refreshAtNextChange(app, store)
        return Result.success()
    }

    /**
     * Que la puerta de enlace tenga la IP del router no basta sin nadie delante: en otra casa puede
     * ser la misma. Hace falta seguir en la red en la que ya contestó o que salude por WireGuard.
     */
    private suspend fun allowed(signed: Connection.SignedIn, cause: RefreshCause, known: String?): Boolean {
        val repository = (applicationContext as WrtApp).repository
        val transport = repository.transport
        // Se pudo abrir sin pasar del bloqueo, o Android repetir el trabajo mucho después.
        val justUsed = cause == RefreshCause.LeftApp && repository.monitor.interfaces.answeredWithin(JUST_USED)
        val endpoint = RouterAddress.endpoint(signed.address)
        val atHome = onWifiBehind(applicationContext, endpoint.host)
        return when {
            known != null && known == wifiNetwork(applicationContext) -> true
            justUsed -> atHome || transport?.link?.value == Link.Tunnel
            else -> atHome && transport != null && withContext(Dispatchers.IO) { transport.greetsAtHome(endpoint.host, endpoint.port) }
        }
    }

    companion object {
        private const val CAUSE = "cause"
        private const val EVERY = "widget-periodic"
        private const val ONCE = "widget-once"
        private const val AT = "widget-at-"
        private const val EVERY_MINUTES = 30L
        private const val MINUTE_MS = 60_000L
        private val JUST_USED = 1.minutes

        /**
         * Cada media hora mientras haya algún widget puesto. Sin pedir red: para Android, un Wi-Fi sin
         * internet no lo es, y entonces hay que decir que se cayó o, si el teléfono se pasó a los datos
         * móviles y no se llega al router, dejar de pintarlo de verde cuando lo leído sea viejo.
         */
        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<WidgetWorker>(EVERY_MINUTES, TimeUnit.MINUTES).build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(EVERY, ExistingPeriodicWorkPolicy.UPDATE, request)
        }

        fun cancelIfNonePlaced(context: Context) {
            if (!anyPlaced(context)) WorkManager.getInstance(context).cancelUniqueWork(EVERY)
        }

        private fun anyPlaced(context: Context): Boolean {
            val manager = AppWidgetManager.getInstance(context) ?: return false
            return listOf(HomeWidgetReceiver::class.java, PauseWidgetReceiver::class.java)
                .any { manager.getAppWidgetIds(ComponentName(context, it)).isNotEmpty() }
        }

        /**
         * Cuando a alguien con widget se le acaba la pausa o le toca un horario, el router lo cambia
         * solo: se vuelve a mirar entonces. Un trabajo por minuto distinto: así ninguno anula al que lo pide.
         */
        suspend fun refreshAtNextChange(context: Context, store: WidgetStore) {
            val people = store.state.first().people.orEmpty()
            val now = System.currentTimeMillis()
            val next = store.chosen.first().values.mapNotNull { people[it]?.changesAt }.filter { it > now }.minOrNull() ?: return
            val minute = next / MINUTE_MS + 1
            val request = OneTimeWorkRequestBuilder<WidgetWorker>()
                .setInitialDelay(minute * MINUTE_MS - now, TimeUnit.MILLISECONDS)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork("$AT$minute", ExistingWorkPolicy.KEEP, request)
        }

        /** Ahora. */
        fun refresh(context: Context, cause: RefreshCause) {
            val asked = cause == RefreshCause.Asked
            val request = OneTimeWorkRequestBuilder<WidgetWorker>().setInputData(workDataOf(CAUSE to cause.name))
            if (asked) request.urgent()
            val policy = if (asked) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP
            WorkManager.getInstance(context).enqueueUniqueWork(ONCE, policy, request.build())
        }

        /** Al dejar la app: lo que se haya cambiado en ella (aprobar un aparato, salir) se ve ya en los widgets. */
        fun refreshIfPlaced(context: Context) {
            if (!anyPlaced(context)) return
            // Si se borraron los datos de la app con el widget puesto, se había perdido.
            schedule(context)
            refresh(context, RefreshCause.LeftApp)
        }
    }
}

/** Lo que se acaba de tocar. Antes de Android 12, lo urgente necesita una notificación: ahí va como un trabajo normal. */
internal fun OneTimeWorkRequest.Builder.urgent() = apply {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
}
