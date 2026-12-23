package dev.angel.wrtcontrol.openwrt

import dev.angel.wrtcontrol.UserFacingException
import dev.angel.wrtcontrol.addons.FakeAddons
import dev.angel.wrtcontrol.ubus.Credentials
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ThreatPermitsTest {

    /** Lo que escribe banIP en su lista: hay que conservarlo. */
    private val uplink = "192.0.2.1/24      # uplink added on 2026-12-22 04:00:00\n"

    private class Setup(val addons: FakeAddons, val threats: ThreatsApi, val permits: ThreatPermitsApi) {
        var allowlist: String
            get() = addons.fake.files[BANIP_ALLOWLIST].orEmpty()
            set(value) {
                addons.fake.files[BANIP_ALLOWLIST] = value
            }
    }

    private fun TestScope.setup(): Setup {
        val addons = FakeAddons()
        addons.fake.clock = { testScheduler.currentTime }
        addons.install(BANIP_PACKAGE)
        val ubus = addons.router.client(Credentials("root", ""), io = StandardTestDispatcher(testScheduler))
        return Setup(addons, ThreatsApi(ubus, pollMs = 100), ThreatPermitsApi(ubus, pollMs = 100)).also { it.allowlist = uplink }
    }

    private fun line(dst: String, port: Int, list: String = "hagezi", mac: String = "02:00:00:00:00:99", src: String = "192.168.1.99") =
        "kernel: [ 1582.56] banIP/outbound/reject/$list.v4: IN=br-lan OUT=eth1 MAC=52:54:00:00:00:01:$mac:08:00 " +
            "SRC=$src DST=$dst LEN=60 TOS=0x00 PROTO=TCP SPT=49204 DPT=$port WINDOW=64240 SYN URGP=0"

    @Test
    fun `junta los bloqueos de un aparato al mismo sitio, el ultimo primero`() {
        val log = listOf(
            line("203.0.113.7", 80) to 1_000L,
            line("198.51.100.1", 443, list = "drop", mac = "02:00:00:00:00:AA", src = "192.168.1.5") to 2_000L,
            "dnsmasq[1]: query banIP" to 2_500L,
            line("203.0.113.7", 8443) to 3_000L,
            "kernel: banIP/inbound/drop/cinsscore.v4: IN=eth1 OUT= SRC=203.0.113.9 DST=192.0.2.1 DPT=22" to 4_000L,
            "kernel: banIP/outbound/reject/feodo.v4: IN=wrtcvpn OUT=eth1 MAC= SRC=10.99.0.2 DST=203.0.113.8 PROTO=ICMP TYPE=8" to 500L,
            line("no-es-una-ip", 80) to 5_000L,
        ).map { (msg, time) -> LogJson.Line(msg, time) }
        assertEquals(
            listOf(
                ThreatBlock("02:00:00:00:00:99", "192.168.1.99", "203.0.113.7", ThreatList.Hagezi, setOf(80, 8443), times = 2, last = 3_000),
                ThreatBlock("02:00:00:00:00:aa", "192.168.1.5", "198.51.100.1", ThreatList.Spamhaus, setOf(443), times = 1, last = 2_000),
                ThreatBlock(null, "10.99.0.2", "203.0.113.8", ThreatList.Feodo, emptySet(), times = 1, last = 500),
            ),
            parseThreatBlocks(log),
        )
    }

    @Test
    fun `permite, cambia hasta cuando y vuelve a bloquear sin tocar lo demas`() = runTest {
        val s = setup()
        assertNull("sin encender, nada que enseñar", s.permits.read())
        s.threats.set(true)
        s.addons.log += line("203.0.113.7", 443) to 1_000L
        val seen = s.permits.read()!!
        assertTrue(seen.recorded)
        assertEquals("203.0.113.7", seen.blocks.single().destination)

        s.permits.allow(ThreatPermit("203.0.113.7", untilNight = true))
        assertEquals(uplink + "203.0.113.7 $PERMIT_NIGHT_MARK\n", s.allowlist)
        assertEquals("banIP la cargó", s.allowlist, s.addons.banipAllowed)
        s.addons.banipDeaf = 2
        s.permits.allow(ThreatPermit("203.0.113.7", untilNight = false))
        assertEquals("insiste hasta que la carga", s.allowlist, s.addons.banipAllowed)
        assertEquals(listOf(ThreatPermit("203.0.113.7", untilNight = false)), s.permits.read()!!.permits)

        s.addons.lostReplies += "reload" // empieza a cargar, pero la respuesta no llega
        s.permits.revoke("203.0.113.7")
        assertEquals(uplink, s.allowlist)
        assertEquals(uplink, s.addons.banipAllowed)
    }

    @Test
    fun `si banIP no empieza a cargarlo, la lista queda como estaba`() = runTest {
        val s = setup()
        s.threats.set(true)
        s.addons.banipStuck = true
        try {
            s.permits.allow(ThreatPermit("203.0.113.7", untilNight = false))
            fail("tenía que fallar")
        } catch (_: UserFacingException) {
        }
        assertEquals(uplink, s.allowlist)
    }

    @Test
    fun `si empezo a cargarlo y acabo mal, el permiso se queda porque ya vale`() = runTest {
        val s = setup()
        s.threats.set(true)
        s.addons.banipEndsAs = "error"
        try {
            s.permits.allow(ThreatPermit("203.0.113.7", untilNight = false))
            fail("tenía que avisar")
        } catch (_: UserFacingException) {
        }
        assertEquals(s.addons.banipAllowed, s.allowlist)
        assertTrue("203.0.113.7" in s.allowlist)
    }

    @Test
    fun `apagada no permite nada, y al apagarla se van los permisos de un dia`() = runTest {
        val s = setup()
        try {
            s.permits.allow(ThreatPermit("203.0.113.7", untilNight = false))
            fail("tenía que fallar")
        } catch (_: UserFacingException) {
        }
        assertEquals(uplink, s.allowlist)
        s.threats.set(true)
        s.permits.allow(ThreatPermit("203.0.113.7", untilNight = true))
        s.permits.allow(ThreatPermit("203.0.113.8", untilNight = false))
        s.threats.set(false)
        assertEquals(listOf(ThreatPermit("203.0.113.8", untilNight = false)), parsePermits(s.allowlist))
    }

    @Test
    fun `solo se escriben direcciones sueltas`() {
        for (good in listOf("203.0.113.7", "2001:db8::1")) assertTrue(good, isIpAddress(good))
        for (bad in listOf("", "203.0.113.0/24", "300.1.1.1", "ejemplo.com", "203.0.113.7 # x", "203.0.113.7\n0.0.0.0/0", "12:30")) {
            assertFalse(bad, isIpAddress(bad))
        }
    }
}
