package dev.angel.wrtcontrol.ui.widget

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Con el almacén de verdad: el estado se guarda como JSON y tiene que poder volver a leerse. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class) // la de verdad, sin sesión, borraría lo guardado
class WidgetStoreTest {

    @Test
    fun `lo que se guarda se vuelve a leer igual`() = runTest {
        val store = WidgetStore(ApplicationProvider.getApplicationContext())
        val saved = WidgetState(summary = HomeSummary(online = true, onlineDevices = 3, newDevices = 1, at = 5), failed = true)
        store.update { saved }
        assertEquals(saved, store.state.first())
        store.update { it.copy(failed = false) }
        assertEquals(saved.copy(failed = false), store.state.first())
    }

    @Test
    fun `las personas y lo que se esta cambiando tambien`() = runTest {
        val store = WidgetStore(ApplicationProvider.getApplicationContext())
        val saved = WidgetState(
            people = mapOf("j1" to PersonState("Juan", PersonAccess.Paused, changesAt = 9, at = 5)),
            changes = mapOf("j1" to WidgetChange(pausing = true, at = 6)),
            changeFailed = setOf("j2"),
        )
        store.update { saved }
        assertEquals(saved, store.state.first())
    }

    @Test
    fun `cada widget recuerda de quien es hasta que se quita`() = runTest {
        val store = WidgetStore(ApplicationProvider.getApplicationContext())
        store.choose(7, "j1")
        store.choose(8, "a1")
        store.choose(7, "a1")
        assertEquals(mapOf(7 to "a1", 8 to "a1"), store.chosen.first())
        store.forget(setOf(7, 8))
        assertEquals(emptyMap<Int, String>(), store.chosen.first())
    }
}
