package dev.angel.wrtcontrol.ui.widget

import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Con el almacén de verdad: el estado se guarda como JSON y tiene que poder volver a leerse. */
@RunWith(RobolectricTestRunner::class)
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
}
