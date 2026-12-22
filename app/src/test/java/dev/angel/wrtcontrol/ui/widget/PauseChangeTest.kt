package dev.angel.wrtcontrol.ui.widget

import android.app.Application
import dev.angel.wrtcontrol.data.Connection
import dev.angel.wrtcontrol.data.RouterAccess
import dev.angel.wrtcontrol.data.RouterMonitor
import dev.angel.wrtcontrol.openwrt.OpenWrtApi
import dev.angel.wrtcontrol.parental.FakeOpenWrt
import dev.angel.wrtcontrol.parental.Pause
import dev.angel.wrtcontrol.parental.Profile
import dev.angel.wrtcontrol.raw
import dev.angel.wrtcontrol.ubus.Credentials
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Pausar desde el widget contra un router que aplica y deshace como el de verdad. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class PauseChangeTest {

    private val fake = FakeOpenWrt().apply {
        section("cfg01", "defaults", "input" to "REJECT")
        section("cfg03", "system", "hostname" to "OpenWrt", "timezone" to "CST6", "zonename" to "America/Mexico_City")
        section("cfg04", "zone", "name" to "lan")
        section("cfg05", "zone", "name" to "wan", "masq" to "1")
        section("cfg06", "dnsmasq", "domain" to "lan")
        section("lan", "dhcp", "interface" to "lan")
    }
    private val connection = MutableStateFlow<Connection>(Connection.SignedIn("192.168.1.1", "root"))
    private val asked = WidgetChange(pausing = true, at = NOW)
    private var state = WidgetState(changes = mapOf("j1" to asked))

    private fun TestScope.api(): OpenWrtApi {
        fake.clock = { testScheduler.currentTime }
        return OpenWrtApi(fake.router.client(Credentials("root", ""), io = StandardTestDispatcher(testScheduler)))
    }

    private suspend fun OpenWrtApi.withJuan(pause: Pause? = null) =
        parental.updateProfiles { _, _ -> listOf(Profile("j1", "Juan", listOf("AA:BB:CC:DD:EE:01"), pause)) }

    private fun TestScope.change(api: OpenWrtApi, now: () -> Long = { NOW + 1_000 }): PauseChange {
        val access = object : RouterAccess {
            override suspend fun <T> use(block: suspend (OpenWrtApi) -> T): T = block(api)
        }
        val monitor = RouterMonitor(backgroundScope, access, { raw(it.message.orEmpty()) }, { testScheduler.currentTime })
        return PauseChange(connection, access, monitor, { change -> state = change(state) }, now = now)
    }

    private fun applies() = fake.calls.count { it == "uci.confirm" }

    @Test
    fun `pausa con la hora del router y lo enseña con la del telefono`() = runTest {
        val api = api()
        api.withJuan()

        assertNotNull(change(api).run(PauseRequest("j1", 60, NOW), repeated = false))

        assertTrue(api.parental.load().profiles.single().pause is Pause.Until)
        val juan = state.people!!.getValue("j1")
        assertEquals(PersonAccess.Paused, juan.access)
        assertEquals((NOW + 1_000 + HOUR_MS).toDouble(), juan.changesAt!!.toDouble(), 1_000.0)
        assertTrue(juan.paused(NOW + 2_000))
        assertFalse("se acaba sola", juan.paused(NOW + HOUR_MS + 5_000))
        assertTrue(state.changes.isEmpty())
        assertTrue(state.changeFailed.isEmpty())
    }

    @Test
    fun `reanudar quita la pausa`() = runTest {
        val api = api()
        api.withJuan(Pause.Indefinite)
        state = state.copy(changeFailed = setOf("j1"))

        change(api).run(PauseRequest("j1", null, NOW), repeated = false)

        assertNull(api.parental.load().profiles.single().pause)
        assertEquals(PersonAccess.Allowed, state.people!!.getValue("j1").access)
        assertTrue(state.changeFailed.isEmpty())
    }

    @Test
    fun `si el router lo deshace se dice y se enseña como quedo`() = runTest {
        val api = api()
        api.withJuan()
        fake.fw4Accepts = false

        assertNull(change(api).run(PauseRequest("j1", 60, NOW), repeated = false))

        assertEquals(setOf("j1"), state.changeFailed)
        assertTrue(state.changes.isEmpty())
        assertEquals(PersonAccess.Allowed, state.people!!.getValue("j1").access)
    }

    @Test
    fun `a quien ya no esta en Familia no se le pausa ni se escribe nada`() = runTest {
        val api = api()
        api.withJuan()
        val before = applies()

        assertNull(change(api).run(PauseRequest("otra", 60, NOW), repeated = false))

        assertEquals(before, applies())
        assertFalse("otra" in state.people!!)
    }

    @Test
    fun `lo que Android repite o atiende tarde no se hace`() = runTest {
        val api = api()
        api.withJuan()
        val before = fake.calls.size

        assertNull(change(api).run(PauseRequest("j1", 60, NOW), repeated = true))
        assertEquals(setOf("j1"), state.changeFailed)

        assertNull(change(api).run(PauseRequest("j1", 60, NOW - HOUR_MS), repeated = false))
        assertEquals("ni una petición: puede ser otra red", before, fake.calls.size)
    }

    @Test
    fun `si para cuando se llega al router ya es tarde no se escribe nada`() = runTest {
        val api = api()
        api.withJuan()
        val before = applies()
        val times = ArrayDeque(listOf(NOW + 1_000))
        assertNull(change(api, now = { times.removeFirstOrNull() ?: (NOW + HOUR_MS) }).run(PauseRequest("j1", 60, NOW), repeated = false))
        assertEquals(before, applies())
        assertEquals(setOf("j1"), state.changeFailed)
    }

    @Test
    fun `lo que tarda en aplicarse no alarga la pausa`() = runTest {
        val api = api()
        api.withJuan()
        val start = testScheduler.currentTime
        change(api, now = { NOW + testScheduler.currentTime - start }).run(PauseRequest("j1", 60, NOW), repeated = false)
        val juan = state.people!!.getValue("j1")
        assertTrue("se apunta cuándo se confirmó", juan.at >= NOW + 1_000)
        assertEquals((NOW + HOUR_MS).toDouble(), juan.changesAt!!.toDouble(), 999.0)
    }

    @Test
    fun `no apunta a nadie como administrador`() = runTest {
        val api = api()
        api.withJuan()
        change(api).run(PauseRequest("j1", 60, NOW), repeated = false)
        assertTrue(api.parental.load().settings.admins.isEmpty())
    }

    @Test
    fun `si se corta antes de saber si hay router no se borra nada`() = runTest {
        connection.value = Connection.Loading
        val people = mapOf("j1" to PersonState("Juan", PersonAccess.Allowed, null, NOW))
        state = state.copy(people = people)
        val job = launch { change(api()).run(PauseRequest("j1", 60, NOW), repeated = false) }
        advanceTimeBy(1_000)
        job.cancelAndJoin()
        assertTrue(state.signedIn)
        assertEquals(people, state.people)
    }

    @Test
    fun `si Android lo corta a medias no se confirma y el widget no se queda en pausando`() = runTest {
        val api = api()
        api.withJuan()
        fake.fw4Accepts = false
        val before = applies()

        val job = launch { change(api).run(PauseRequest("j1", 60, NOW), repeated = false) }
        advanceTimeBy(5_000)
        job.cancelAndJoin()

        assertEquals(before, applies())
        assertTrue(state.changes.isEmpty())
        assertEquals(setOf("j1"), state.changeFailed)
    }

    @Test
    fun `sin sesion no queda ningun nombre a la vista`() = runTest {
        state = state.copy(people = mapOf("j1" to PersonState("Juan", PersonAccess.Allowed, null, NOW)))
        connection.value = Connection.SignedOut()
        assertNull(change(api()).run(PauseRequest("j1", 60, NOW), repeated = false))
        assertEquals(WidgetState(signedIn = false), state)
    }

    private companion object {
        const val NOW = 1_800_000_000_000L
        const val HOUR_MS = 3_600_000L
    }
}
