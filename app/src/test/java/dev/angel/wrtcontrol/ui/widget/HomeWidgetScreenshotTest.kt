package dev.angel.wrtcontrol.ui.widget

import android.app.Activity
import android.app.Application
import android.os.Looper
import android.widget.FrameLayout
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.glance.appwidget.ExperimentalGlanceRemoteViewsApi
import androidx.glance.appwidget.GlanceRemoteViews
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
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

/** El widget tal como lo pinta la pantalla de inicio (sus RemoteViews), pequeño y ancho. */
@OptIn(ExperimentalGlanceRemoteViewsApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "es-w360dp-h800dp-xhdpi", application = Application::class)
class HomeWidgetScreenshotTest {

    private val options = RoborazziOptions(compareOptions = RoborazziOptions.CompareOptions(changeThreshold = 0.01f))

    private val now = LocalDateTime.of(2026, 1, 10, 19, 5).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()

    private fun capture(name: String, state: WidgetState, size: DpSize) {
        for (dark in listOf(false, true)) {
            RuntimeEnvironment.setQualifiers(if (dark) "+night" else "+notnight")
            val context = ApplicationProvider.getApplicationContext<Application>()
            val views = runBlocking { GlanceRemoteViews().compose(context, size) { HomeWidgetContent(state, now) } }.remoteViews
            val density = context.resources.displayMetrics.density
            val width = (size.width.value * density).toInt()
            val height = (size.height.value * density).toInt()
            val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
            val parent = FrameLayout(activity)
            parent.addView(views.apply(activity, parent))
            activity.setContentView(parent, FrameLayout.LayoutParams(width, height))
            shadowOf(Looper.getMainLooper()).idle()
            parent.captureRoboImage("src/test/screenshots/$name-${if (dark) "oscuro" else "claro"}.png", roborazziOptions = options)
        }
    }

    private val summary = HomeSummary(online = true, onlineDevices = 12, newDevices = 1, at = now)

    @Test
    fun `pequeño con un aparato por aprobar`() = capture("widget-casa", WidgetState(summary = summary), PHONE)

    @Test
    fun ancho() = capture("widget-casa-ancho", WidgetState(summary = summary), HomeWidget.WIDE)

    @Test
    fun `sin internet`() =
        capture("widget-casa-sin-internet", WidgetState(summary = summary.copy(online = false, newDevices = 0)), PHONE)

    @Test
    fun `no se llega al router`() =
        capture("widget-casa-viejo", WidgetState(summary = summary.copy(at = now - DAY_MS), failed = true), PHONE)

    @Test
    fun `sin router`() = capture("widget-casa-sin-router", WidgetState(signedIn = false), PHONE)

    private companion object {
        /** Dos casillas en un teléfono estrecho. */
        val PHONE = DpSize(140.dp, 110.dp)
        const val DAY_MS = 24 * 3_600_000L
    }
}
