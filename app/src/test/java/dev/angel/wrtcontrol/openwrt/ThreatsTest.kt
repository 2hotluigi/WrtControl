package dev.angel.wrtcontrol.openwrt

import dev.angel.wrtcontrol.UserFacingException
import dev.angel.wrtcontrol.addons.FakeAddons
import dev.angel.wrtcontrol.parental.ChangeRevertedException
import dev.angel.wrtcontrol.ubus.Credentials
import dev.angel.wrtcontrol.ubus.Reply
import dev.angel.wrtcontrol.ubus.ok
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ThreatsTest {

    private fun TestScope.setup(installed: Boolean = true): Pair<FakeAddons, ThreatsApi> {
        val addons = FakeAddons()
        addons.fake.clock = { testScheduler.currentTime }
        if (installed) addons.install(BANIP_PACKAGE)
        val ubus = addons.router.client(Credentials("root", ""), io = StandardTestDispatcher(testScheduler))
        return addons to ThreatsApi(ubus, pollMs = 100, updateMinute = { 17 })
    }

    private fun FakeAddons.option(name: String) = fake.option("global", name)
    private fun FakeAddons.crontab() = fake.files[CRONTAB].orEmpty()

    @Test
    fun `instala, enciende, cuenta lo que corta y apaga`() = runTest {
        val (addons, api) = setup(installed = false)
        assertEquals(ThreatGuard.Missing(fits = true), api.read())

        api.install()
        assertEquals(ThreatGuard.Ready(on = false, counters = null), api.read())
        assertNull("instalar no enciende nada", addons.banipLists)

        api.set(true)
        assertTrue("banip enable" in addons.initActions && "banip start" in addons.initActions)
        assertEquals(listOf("feodo", "spamhaus", "threat", "hagezi", "cinsscore", "dshield"), addons.banipLists)
        assertEquals(threatsCronLine(17) + "\n", addons.crontab())
        addons.banipPackets = 2
        val on = api.read() as ThreatGuard.Ready
        assertTrue(on.on && !on.loading)
        // La lista de permitidas no cuenta: sus reglas dejan pasar.
        assertEquals(ThreatCounters(addons.banipLists!!.toSet(), outgoing = 12, incoming = 12), on.counters)

        api.set(false)
        assertNull(addons.banipLists)
        assertEquals("0", addons.option("ban_enabled"))
        assertEquals("", addons.crontab())
        assertEquals(ThreatGuard.Ready(on = false, counters = null), api.read())
    }

    @Test
    fun `tras instalar, espera a que el router este estable`() = runTest {
        val (addons, api) = setup(installed = false)
        // Contesta una vez, se cae con una petición a medias y tarda en volver.
        val down = Reply.Result("""{"error":{"code":-32000,"message":"Object not found"}}""")
        addons.settling += listOf(ok("""{"values":{}}"""), Reply.NetworkError, down, down)
        api.install()
        assertTrue(addons.settling.isEmpty())
        assertEquals(ThreatGuard.Ready(on = false, counters = null), api.read())
    }

    @Test
    fun `si se pierde la respuesta a una orden, se enciende igual`() = runTest {
        for (order in listOf("enable", "stop", "start")) {
            val (addons, api) = setup()
            addons.lostReplies += order
            api.set(true)
            assertTrue(order, addons.lostReplies.isEmpty() && (api.read() as ThreatGuard.Ready).on)
            // Ya encendida: un puerto nuevo de WireGuard la vuelve a arrancar.
            addons.lostReplies += order
            api.set(true)
            assertTrue(order, addons.lostReplies.isEmpty() && (api.read() as ThreatGuard.Ready).on)
        }
    }

    @Test
    fun `apaga lo que podria dejar fuera al dueno o cortar sus servicios`() = runTest {
        val (addons, api) = setup()
        api.set(true)
        // Fallar la contraseña de LuCI no bloquea a nadie, y sin límites de conexiones para toda la casa.
        for (option in listOf("ban_loglimit", "ban_autoblocklist", "ban_synlimit", "ban_udplimit", "ban_icmplimit", "ban_allowlistonly")) {
            assertEquals(option, "0", addons.option(option))
        }
        assertEquals(listOf("wan"), addons.fake.list("global", "ban_trigger"))
        assertEquals(listOf("hagezi"), addons.fake.list("global", "ban_feedout"))
        assertEquals(listOf("cinsscore", "dshield"), addons.fake.list("global", "ban_feedin"))
        assertEquals(listOf("feodo", "spamhaus", "threat"), addons.fake.list("global", "ban_feedinout"))
    }

    @Test
    fun `deja apuntada la tarjeta de red de internet, para que banIP no cargue cada lista dos veces`() = runTest {
        val (addons, api) = setup()
        api.set(true)
        val found = addons.fake.list("global", "ban_dev")
        assertEquals(1, found.size)
        api.set(false)
        // La que haya apuntado banIP se queda.
        addons.fake.section("global", "banip", "ban_enabled" to "0", "wrtc" to "1", "ban_dev" to listOf("pppoe-wan"), config = "banip")
        api.set(true)
        assertEquals(listOf("pppoe-wan"), addons.fake.list("global", "ban_dev"))
    }

    @Test
    fun `dice que listas faltan, menos feodo, que a veces viene vacia`() = runTest {
        val (addons, api) = setup()
        addons.banipFailing = setOf("hagezi", "feodo")
        api.set(true)
        assertEquals(setOf("hagezi"), (api.read() as ThreatGuard.Ready).missing)
        addons.banipFailing = emptySet()
        api.set(true)
        assertEquals(emptySet<String>(), (api.read() as ThreatGuard.Ready).missing)
    }

    @Test
    fun `usa los nombres de las listas de cada version de banIP`() {
        val json = listOf("feodo", "drop", "threat", "hagezi", "cinsscore", "dshield").joinToString(",", "{", "}") { "\"$it\":{\"rule_4\":\"x\"}" }
        val old = threatOptions(parseThreatFeeds(json), listOf("wan"), emptyList())
        assertEquals("en 24.10 apuntar deja pasar lo que va muy seguido", "0", old.values["ban_logoutbound"])
        assertEquals(listOf("hagezi"), old.lists["ban_feedreset"])
        assertEquals(listOf("feodo", "drop", "threat", "hagezi", "cinsscore", "dshield"), old.lists["ban_feed"])
        assertEquals(emptyList<String>(), threatOptions(ThreatFeeds(setOf("otra"), safeLog = true), listOf("wan"), emptyList()).lists["ban_feed"])
        assertEquals(emptySet<String>(), parseThreatFeeds("esto no es json").names)
    }

    @Test
    fun `el acceso remoto no se bloquea nunca, tampoco si se activa despues`() = runTest {
        val (addons, api) = setup()
        api.syncVpnPorts()
        assertNull("apagada, no hace nada", addons.option("wrtc"))
        api.set(true)
        assertEquals(emptyList<String>(), addons.fake.list("global", "ban_allowflag"))

        addons.fake.section("wrtcvpn", "interface", "proto" to "wireguard", "listen_port" to "51820")
        addons.fake.section("otra", "interface", "proto" to "wireguard", "listen_port" to "1194")
        addons.banipBusy = true // aún cargando las listas: no acepta `restart`
        api.syncVpnPorts()
        assertEquals(listOf("udp", "1194", "51820"), addons.fake.list("global", "ban_allowflag"))
        assertEquals("también en las reglas cargadas", listOf("udp", "1194", "51820"), addons.banipOpenPorts)
        val restarts = addons.initActions.count { it == "banip start" }
        api.syncVpnPorts()
        assertEquals("si ya está, no se reinicia", restarts, addons.initActions.count { it == "banip start" })

        addons.fake.committed.remove("wrtcvpn")
        addons.fake.committed.remove("otra")
        api.set(true)
        assertEquals(emptyList<String>(), addons.fake.list("global", "ban_allowflag"))
    }

    @Test
    fun `si no baja ninguna lista, se deshace y queda parado`() = runTest {
        val (addons, api) = setup()
        addons.fake.files[CRONTAB] = "0 3 * * * /sbin/reboot\n"
        addons.banipOffline = true
        try {
            api.set(true)
            fail("tenía que deshacerse")
        } catch (_: ChangeRevertedException) {
        }
        assertEquals("0", addons.option("ban_enabled"))
        assertNull(addons.option("wrtc"))
        assertTrue("banip stop" in addons.initActions && "banip disable" in addons.initActions)
        assertEquals("0 3 * * * /sbin/reboot\n", addons.crontab())
        assertEquals(ThreatGuard.Ready(on = false, counters = null), api.read())
    }

    @Test
    fun `no toca un banIP configurado fuera de la app`() = runTest {
        val (addons, api) = setup()
        addons.fake.section("global", "banip", "ban_enabled" to "1", "ban_feed" to listOf("tor"), config = "banip")
        addons.banipLists = listOf("tor")
        val before = addons.fake.committed["global"]!!.toMap()
        assertTrue((api.read() as ThreatGuard.Foreign).on)
        for (on in listOf(true, false)) {
            try {
                api.set(on)
                fail("no tenía que cambiarlo")
            } catch (_: UserFacingException) {
            }
        }
        api.syncVpnPorts()
        assertEquals(before, addons.fake.committed["global"]!!.toMap())
        assertEquals(listOf("tor"), addons.banipLists)
        assertEquals("", addons.crontab())
    }

    @Test
    fun `si sigue bloqueando aunque la configuracion diga apagado, se ve encendido y se puede apagar`() = runTest {
        val (addons, api) = setup()
        // La app se cerró a mitad: el router deshizo la configuración, pero banIP siguió en marcha.
        addons.fake.files[CRONTAB] = threatsCronLine(5) + "\n"
        addons.banipLists = listOf("feodo")
        assertTrue((api.read() as ThreatGuard.Ready).on)
        api.set(false)
        assertNull(addons.banipLists)
        assertEquals("", addons.crontab())
        assertFalse((api.read() as ThreatGuard.Ready).on)
    }

    @Test
    fun `la linea del crontab va una sola vez y respeta lo demas`() {
        val other = "# mis tareas\n0 3 * * * /sbin/reboot\n"
        val on = withThreatsLine(other, 5)
        assertEquals(other + threatsCronLine(5) + "\n", on)
        assertEquals("no cambia el minuto al volver a encender", on, withThreatsLine(on, 40))
        assertEquals(other, withThreatsLine(on, null))
        assertEquals("", withThreatsLine(threatsCronLine(5) + "\n", null))
        assertTrue(hasCronJobs(on))
        assertFalse(hasCronJobs("# nada\n\n"))
    }
}
