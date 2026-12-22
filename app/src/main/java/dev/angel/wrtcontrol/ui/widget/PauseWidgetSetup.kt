package dev.angel.wrtcontrol.ui.widget

import android.app.Activity
import android.appwidget.AppWidgetManager
import android.content.Intent
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import dev.angel.wrtcontrol.MainActivity
import dev.angel.wrtcontrol.R
import dev.angel.wrtcontrol.WrtApp
import dev.angel.wrtcontrol.data.Connection
import dev.angel.wrtcontrol.data.Loadable
import dev.angel.wrtcontrol.parental.ParentalSnapshot
import dev.angel.wrtcontrol.parental.Profile
import dev.angel.wrtcontrol.text
import dev.angel.wrtcontrol.ui.AppLockGate
import dev.angel.wrtcontrol.ui.ErrorBanner
import dev.angel.wrtcontrol.ui.LocalNetworkGate
import dev.angel.wrtcontrol.ui.WrtTheme
import dev.angel.wrtcontrol.ui.design.GroupCard
import dev.angel.wrtcontrol.ui.design.GroupRow
import dev.angel.wrtcontrol.ui.design.LocalPalette
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.seconds

private val REFRESH = 15.seconds
private val RECENT = 30.seconds

/** Al poner un widget "Pausar internet" (o al cambiarlo): de quién es. */
class PauseWidgetSetup : FragmentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val widget = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
        // Si se sale sin elegir, Android no pone el widget.
        setResult(Activity.RESULT_CANCELED, result(widget))
        if (widget == AppWidgetManager.INVALID_APPWIDGET_ID) return finish()
        val app = application as WrtApp
        setContent {
            WrtTheme {
                val palette = LocalPalette.current
                Surface(Modifier.fillMaxSize(), color = palette.background, contentColor = palette.label) {
                    AppLockGate(app.settings) {
                        LocalNetworkGate {
                            val connection by app.repository.state.collectAsState()
                            val family by remember { app.repository.monitor.parental.watch(REFRESH) }.collectAsState(Loadable())
                            PickPerson(connection, family, ::openApp) { person, snapshot ->
                                choose(app, widget, person, snapshot)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun result(widget: Int) = Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widget)

    private fun openApp() {
        startActivity(Intent(this, MainActivity::class.java))
        finish()
    }

    private fun choose(app: WrtApp, widget: Int, person: Profile, snapshot: ParentalSnapshot) {
        lifecycleScope.launch {
            val store = WidgetStore(app)
            // Lo que se enseñó puede ser de hace rato, o de antes de un fallo: entonces se espera a leerlo.
            val recent = app.repository.monitor.parental.answeredWithin(RECENT)
            val people = snapshot.people(System.currentTimeMillis())
            store.update { it.copy(signedIn = true, people = if (recent) people else null) }
            store.choose(widget, person.id)
            updateWidgets(app)
            WidgetWorker.schedule(app)
            WidgetWorker.refresh(app, RefreshCause.Asked)
            setResult(Activity.RESULT_OK, result(widget))
            finish()
        }
    }
}

@Composable
internal fun PickPerson(
    connection: Connection,
    family: Loadable<ParentalSnapshot>,
    onOpenApp: () -> Unit,
    onPick: (Profile, ParentalSnapshot) -> Unit,
) {
    val snapshot = family.data
    Column(
        Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(stringResource(R.string.pause_widget_pick_title), style = MaterialTheme.typography.headlineSmall)
        when {
            connection is Connection.SignedOut -> OpenApp(stringResource(R.string.widget_signed_out), onOpenApp)
            snapshot != null && snapshot.profiles.isEmpty() -> OpenApp(stringResource(R.string.pause_widget_no_people), onOpenApp)
            snapshot != null -> {
                Text(
                    stringResource(R.string.pause_widget_pick_body),
                    style = MaterialTheme.typography.bodyMedium,
                    color = LocalPalette.current.secondary,
                )
                GroupCard {
                    snapshot.profiles.forEachIndexed { i, person ->
                        GroupRow(
                            person.name,
                            Modifier.testTag("pick-${person.id}"),
                            chevron = true,
                            divider = i < snapshot.profiles.lastIndex,
                            onClick = { onPick(person, snapshot) },
                        )
                    }
                }
            }
            family.error == null -> CircularProgressIndicator()
        }
        family.error?.let { ErrorBanner(it.text()) }
    }
}

@Composable
private fun OpenApp(text: String, onOpenApp: () -> Unit) {
    Text(text, style = MaterialTheme.typography.bodyMedium)
    Button(onClick = onOpenApp) { Text(stringResource(R.string.pause_widget_open_app)) }
}
