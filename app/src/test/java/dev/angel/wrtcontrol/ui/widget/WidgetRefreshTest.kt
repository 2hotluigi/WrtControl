package dev.angel.wrtcontrol.ui.widget

import dev.angel.wrtcontrol.data.Connection
import dev.angel.wrtcontrol.data.RouterAccess
import dev.angel.wrtcontrol.data.RouterMonitor
import dev.angel.wrtcontrol.openwrt.OpenWrtApi
import dev.angel.wrtcontrol.raw
import dev.angel.wrtcontrol.ubus.Credentials
import dev.angel.wrtcontrol.ubus.FakeRouter
import dev.angel.wrtcontrol.ubus.Reply
import dev.angel.wrtcontrol.ubus.ok
import dev.angel.wrtcontrol.ubus.status
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WidgetRefreshTest {

    private var routerDown = false

    private val router = FakeRouter { call ->
        when {
            routerDown -> Reply.NetworkError
            call.name == "session.login" -> ok("""{"ubus_rpc_session":"s1","timeout":300,"expires":300}""")
            call.name == "network.interface.dump" -> ok(
                """{"interface":[{"interface":"wan","up":true,"device":"eth1","route":[{"target":"0.0.0.0","mask":0}]}]}""",
            )
            // Lo demás (equipos, perfiles, cable) no lo deja leer: el widget enseña lo que hay.
            else -> status(4)
        }
    }

    private val signedIn = Connection.SignedIn("192.168.1.1", "root")
    private val connection = MutableStateFlow<Connection>(signedIn)
    private var state = WidgetState(refreshing = true)
    private var atHome = true
    private var time = 1_000L
    private var network: String? = "1:100"

    private fun TestScope.refresh(current: () -> String? = { network }): WidgetRefresh {
        val api = OpenWrtApi(router.client(Credentials("root", "x"), io = StandardTestDispatcher(testScheduler)))
        val access = object : RouterAccess {
            override suspend fun <T> use(block: suspend (OpenWrtApi) -> T): T = block(api)
        }
        val monitor = RouterMonitor(backgroundScope, access, { raw(it.message.orEmpty()) }, { testScheduler.currentTime })
        return WidgetRefresh(connection, monitor, { _, _ -> atHome }, { change -> state = change(state) }, current, { time })
    }

    private fun asked() = synchronized(router.calls) { router.calls.size }

    @Test
    fun `en casa lee y apunta de cuando es`() = runTest {
        refresh().run(RefreshCause.Periodic)
        assertEquals(HomeSummary(online = true, onlineDevices = null, newDevices = 0, at = 1_000), state.summary)
        assertFalse(state.failed)
        assertFalse(state.refreshing)
    }

    @Test
    fun `fuera de casa no llama al router por su cuenta, pero si cuando se lo piden`() = runTest {
        atHome = false
        val before = HomeSummary(online = true, onlineDevices = 3, newDevices = 1, at = 5)
        state = WidgetState(summary = before)
        val refresh = refresh()

        refresh.run(RefreshCause.Periodic)
        assertEquals("ni una petición: levantaría el acceso remoto", 0, asked())
        assertEquals("se queda lo último, con su hora", before, state.summary)
        assertFalse("no se ha intentado: no es un fallo", state.failed)

        refresh.run(RefreshCause.Asked)
        assertEquals(1_000L, state.summary?.at)
    }

    @Test
    fun `si no se llega al router se conserva lo ultimo y se dice`() = runTest {
        val before = HomeSummary(online = true, onlineDevices = 3, newDevices = 0, at = 5)
        state = WidgetState(summary = before, refreshing = true)
        routerDown = true
        refresh().run(RefreshCause.Asked)
        assertEquals(before, state.summary)
        assertTrue(state.failed)
        assertFalse(state.refreshing)
        assertFalse("no se pinta de verde", state.current(6))
    }

    @Test
    fun `recuerda la red en la que contesto el router, y solo esa`() = runTest {
        refresh().run(RefreshCause.Asked)
        assertEquals("1:100", state.network)

        // Por el acceso remoto no hay red directa: se conserva la de casa.
        network = null
        refresh().run(RefreshCause.Asked)
        assertEquals("1:100", state.network)

        // En otra red donde no contesta no se apunta.
        network = "1:101"
        routerDown = true
        refresh().run(RefreshCause.Asked)
        assertEquals("1:100", state.network)

        connection.value = Connection.SignedOut()
        refresh().run(RefreshCause.Periodic)
        assertNull("al salir se olvida", state.network)
    }

    @Test
    fun `si se cambia de red mientras lee no se apunta ninguna`() = runTest {
        val networks = ArrayDeque(listOf("1:100", "1:101"))
        refresh { networks.removeFirst() }.run(RefreshCause.Asked)
        assertEquals(1_000L, state.summary?.at)
        assertNull(state.network)
    }

    @Test
    fun `leer no pierde a las personas ni lo que se esta cambiando`() = runTest {
        val people = mapOf("j1" to PersonState("Juan", PersonAccess.Allowed, null, at = 5))
        val changes = mapOf("j1" to WidgetChange(pausing = true, at = 900))
        state = WidgetState(people = people, changes = changes, changeFailed = setOf("j2"))
        refresh().run(RefreshCause.Asked) // el router de esta prueba no deja leer Familia
        assertEquals(people, state.people)
        assertEquals(changes, state.changes)
        assertTrue("el aviso de que no se pudo dura hasta volver a mirar", state.changeFailed.isEmpty())
    }

    @Test
    fun `al entrar en otro router deja de decir que no hay ninguno aunque no se pueda leer`() = runTest {
        state = WidgetState(signedIn = false)
        atHome = false
        refresh().run(RefreshCause.Periodic)
        assertTrue(state.signedIn)
    }

    @Test
    fun `lo que se confirmo mientras se leia gana a lo leido`() {
        val old = PersonState("Juan", PersonAccess.Allowed, null, at = 50)
        val paused = PersonState("Juan", PersonAccess.Paused, null, at = 40)
        assertEquals(mapOf("j1" to paused), mapOf("j1" to old).keepingNewer(mapOf("j1" to paused), started = 30))
        assertEquals("de antes de leer: vale lo leído", mapOf("j1" to old), mapOf("j1" to old).keepingNewer(mapOf("j1" to paused), started = 45))
        assertTrue("quien ya no está no vuelve", emptyMap<String, PersonState>().keepingNewer(mapOf("j1" to paused), started = 30).isEmpty())
    }

    @Test
    fun `lo que no contesto fuera no se arrastra al volver`() = runTest {
        val before = HomeSummary(online = true, onlineDevices = 3, newDevices = 0, at = 5)
        state = WidgetState(summary = before, failed = true)
        atHome = false
        refresh().run(RefreshCause.Periodic)
        assertFalse(state.failed)
        assertEquals("con su hora de antes", before, state.summary)

        // Sin nada leído, que no se llegó es lo único que hay que decir.
        state = WidgetState(failed = true)
        refresh().run(RefreshCause.Periodic)
        assertTrue(state.failed)
    }

    @Test
    fun `lo leido hace un momento en otra red no hace conocida a esta`() = runTest {
        val refresh = refresh()
        refresh.run(RefreshCause.Asked)
        network = "1:101"
        routerDown = true
        refresh.run(RefreshCause.Asked)
        assertEquals("1:100", state.network)
        assertTrue(state.failed)
    }

    @Test
    fun `sin sesion no queda nada de la casa a la vista`() = runTest {
        state = WidgetState(summary = HomeSummary(true, 3, 0, 5))
        connection.value = Connection.SignedOut()
        refresh().run(RefreshCause.Asked)
        assertNull(state.summary)
        assertFalse(state.signedIn)
        assertEquals(0, asked())
    }

    @Test
    fun `espera a que la app sepa si hay router guardado`() = runTest {
        connection.value = Connection.Loading
        val refresh = refresh()
        val job = launch { refresh.run(RefreshCause.Periodic) }
        runCurrent()
        assertTrue(job.isActive)
        connection.value = signedIn
        job.join()
        assertEquals(1_000L, state.summary?.at)
    }

    @Test
    fun `lo de hace mas de una hora ya no es de ahora`() {
        val hour = 3_600_000L
        val read = WidgetState(summary = HomeSummary(true, 3, 0, at = hour))
        assertTrue(read.current(hour * 2))
        assertFalse(read.current(hour * 2 + 1))
        assertFalse("el reloj del teléfono se atrasó", read.current(hour - 1))
        assertFalse(WidgetState().current(hour))
    }
}
