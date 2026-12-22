package dev.angel.wrtcontrol.ui.widget

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.os.Build
import androidx.glance.appwidget.updateAll
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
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
import java.util.concurrent.TimeUnit

/** Lee del router y vuelve a pintar el widget. */
class WidgetWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val app = applicationContext as WrtApp
        val repository = app.repository
        WidgetRefresh(
            connection = repository.state,
            monitor = repository.monitor,
            reachable = { signed -> repository.transport?.link?.value == Link.Tunnel || atHome(signed) },
            update = WidgetStore(app)::update,
        ).run(asked = inputData.getBoolean(ASKED, false))
        // También sin haber leído: lo que era de ahora puede haberse quedado viejo.
        HomeWidget().updateAll(app)
        return Result.success()
    }

    private fun atHome(signed: Connection.SignedIn): Boolean =
        onWifiBehind(applicationContext, RouterAddress.endpoint(signed.address).host)

    companion object {
        private const val ASKED = "asked"
        private const val EVERY = "widget-periodic"
        private const val ONCE = "widget-once"
        private const val EVERY_MINUTES = 30L

        /** Cada media hora mientras haya algún widget puesto. */
        fun schedule(context: Context) {
            val online = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
            val request = PeriodicWorkRequestBuilder<WidgetWorker>(EVERY_MINUTES, TimeUnit.MINUTES).setConstraints(online).build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(EVERY, ExistingPeriodicWorkPolicy.UPDATE, request)
        }

        fun cancel(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(EVERY)
        }

        /** Ahora. [asked]: lo pidió el usuario, así que se lee aunque haya que levantar el acceso remoto. */
        fun refresh(context: Context, asked: Boolean) {
            val request = OneTimeWorkRequestBuilder<WidgetWorker>().setInputData(workDataOf(ASKED to asked))
            // Antes de Android 12, lo urgente necesita una notificación: ahí va como un trabajo normal.
            if (asked && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                request.setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            }
            val policy = if (asked) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP
            WorkManager.getInstance(context).enqueueUniqueWork(ONCE, policy, request.build())
        }

        /** Al dejar la app: lo que se haya cambiado en ella (aprobar un aparato, salir) se ve ya en el widget. */
        fun refreshIfPlaced(context: Context) {
            val placed = AppWidgetManager.getInstance(context)
                ?.getAppWidgetIds(ComponentName(context, HomeWidgetReceiver::class.java))
            if (placed != null && placed.isNotEmpty()) refresh(context, asked = false)
        }
    }
}
