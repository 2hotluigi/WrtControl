package dev.angel.wrtcontrol.ui.widget

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.os.Looper
import android.widget.FrameLayout
import androidx.compose.material3.Surface
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.glance.appwidget.ExperimentalGlanceRemoteViewsApi
import androidx.glance.appwidget.GlanceRemoteViews
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import dev.angel.wrtcontrol.data.Connection
import dev.angel.wrtcontrol.data.Loadable
import dev.angel.wrtcontrol.parental.ParentalSnapshot
import dev.angel.wrtcontrol.parental.Profile
import dev.angel.wrtcontrol.ui.WrtTheme
import dev.angel.wrtcontrol.ui.design.LocalPalette
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.LocalDateTime
import java.time.ZoneId

/** "Pausar internet" tal como lo pinta la pantalla de inicio (sus RemoteViews). */
@OptIn(ExperimentalGlanceRemoteViewsApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "es-w360dp-h800dp-xhdpi", application = Application::class)
class PauseWidgetScreenshotTest {

    private val options = RoborazziOptions(compareOptions = RoborazziOptions.CompareOptions(changeThreshold = 0.01f))

    private val now = LocalDateTime.of(2026, 1, 10, 19, 5).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()

    private fun capture(name: String, state: WidgetState, size: DpSize = PHONE, person: String? = "j1") {
        for (dark in listOf(false, true)) {
            RuntimeEnvironment.setQualifiers(if (dark) "+night" else "+notnight")
            val context = ApplicationProvider.getApplicationContext<Application>()
            val setup = Intent(context, PauseWidgetSetup::class.java)
            val views = runBlocking {
                GlanceRemoteViews().compose(context, size) { PauseWidgetContent(state, person, locked = false, setup, now) }
            }.remoteViews
            val density = context.resources.displayMetrics.density
            val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
            val parent = FrameLayout(activity)
            parent.addView(views.apply(activity, parent))
            val width = (size.width.value * density).toInt()
            val height = (size.height.value * density).toInt()
            activity.setContentView(parent, FrameLayout.LayoutParams(width, height))
            shadowOf(Looper.getMainLooper()).idle()
            parent.captureRoboImage("src/test/screenshots/$name-${if (dark) "oscuro" else "claro"}.png", roborazziOptions = options)
        }
    }

    private fun lucia(access: PersonAccess, changesAt: Long? = null) =
        WidgetState(people = mapOf("j1" to PersonState("Lucía", access, changesAt, now)))

    @Test
    fun `con internet`() = capture("widget-pausar", lucia(PersonAccess.Allowed))

    @Test
    fun ancho() = capture("widget-pausar-ancho", lucia(PersonAccess.Allowed), HomeWidget.WIDE)

    @Test
    fun `en pausa`() = capture("widget-pausar-en-pausa", lucia(PersonAccess.Paused, now + HOUR_MS))

    @Test
    fun `lo mas pequeño con dos lineas`() = capture("widget-pausar-minimo", lucia(PersonAccess.Paused, now + HOUR_MS), HomeWidget.SMALL)

    @Test
    fun `ancho con dos lineas`() = capture("widget-pausar-ancho-extra", lucia(PersonAccess.ExtraTime, now + HOUR_MS), HomeWidget.WIDE)

    @Test
    fun pausando() =
        capture("widget-pausar-pausando", lucia(PersonAccess.Allowed).copy(changes = mapOf("j1" to WidgetChange(pausing = true, at = now))))

    @Test
    fun `no se pudo`() = capture("widget-pausar-fallo", lucia(PersonAccess.Allowed).copy(changeFailed = setOf("j1")))

    @Test
    fun `fuera de horario`() = capture("widget-pausar-horario", lucia(PersonAccess.Blocked, now + 12 * HOUR_MS))

    @Test
    fun `ya no esta`() = capture("widget-pausar-ya-no-esta", lucia(PersonAccess.Allowed), person = "otra")

    private companion object {
        /** Dos casillas en un teléfono estrecho. */
        val PHONE = DpSize(140.dp, 110.dp)
        const val HOUR_MS = 3_600_000L
    }
}

/** La pantalla en la que se elige de quién es el widget. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "es-w360dp-h640dp-xhdpi", application = Application::class)
class PauseWidgetSetupScreenshotTest {

    private val signedIn = Connection.SignedIn("192.168.1.1", "root")

    private fun capture(name: String, people: List<Profile>) {
        val snapshot = ParentalSnapshot(people, LocalDateTime.of(2026, 1, 10, 19, 5), 0, "UTC", flowOffloading = false, markConflicts = emptyList())
        for (dark in listOf(false, true)) {
            captureRoboImage("src/test/screenshots/$name-${if (dark) "oscuro" else "claro"}.png", roborazziOptions = options) {
                WrtTheme(dark = dark) {
                    Surface(color = LocalPalette.current.background, contentColor = LocalPalette.current.label) {
                        PickPerson(signedIn, Loadable(snapshot), onOpenApp = {}, onPick = { _, _ -> })
                    }
                }
            }
        }
    }

    private val options = RoborazziOptions(compareOptions = RoborazziOptions.CompareOptions(changeThreshold = 0.01f))

    @Test
    fun `elegir persona`() = capture("widget-pausar-elegir", listOf(Profile("j1", "Lucía", emptyList()), Profile("j2", "Mateo", emptyList())))

    @Test
    fun `sin nadie`() = capture("widget-pausar-sin-nadie", emptyList())
}
