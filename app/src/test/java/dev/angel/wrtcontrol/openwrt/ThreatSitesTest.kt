package dev.angel.wrtcontrol.openwrt

import dev.angel.wrtcontrol.R
import dev.angel.wrtcontrol.UserFacingException
import dev.angel.wrtcontrol.addons.FakeAddons
import dev.angel.wrtcontrol.parental.ChangeRevertedException
import dev.angel.wrtcontrol.txt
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

class ThreatSitesTest {

    private fun TestScope.setup(): Pair<FakeAddons, ThreatSitesApi> {
        val addons = FakeAddons()
        addons.fake.clock = { testScheduler.currentTime }
        addons.fake.section("cfg01411c", "dnsmasq", "domainneeded" to "1", config = "dhcp")
        val ubus = addons.router.client(Credentials("root", ""), io = StandardTestDispatcher(testScheduler))
        return addons to ThreatSitesApi(ubus)
    }

    private fun FakeAddons.crontab() = fake.files[CRONTAB].orEmpty()

    @Test
    fun `enciende, deja pasar un sitio y apaga sin dejar rastro`() = runTest {
        val (addons, api) = setup()
        addons.fake.files[CRONTAB] = "0 3 * * * /sbin/reboot\n"
        val before = addons.fake.committed.toMap()
        assertEquals(ThreatSites.Ready(on = false, sites = null, allowed = emptyList()), api.read())

        api.set(true)
        assertEquals(ThreatSites.Ready(on = true, sites = 125_188, allowed = emptyList()), api.read())
        assertEquals("0 3 * * * /sbin/reboot\n$SITES_CRON_LINE\n", addons.crontab())

        api.permit("https://www.Ejemplo.com/algo?x=1", allow = true)
        api.permit("ejemplo.com", allow = true)
        assertEquals(listOf("www.ejemplo.com", "ejemplo.com"), (api.read() as ThreatSites.Ready).allowed)
        api.permit("www.ejemplo.com", allow = false)
        api.permit("ejemplo.com", allow = false)

        api.set(false)
        assertEquals(before, addons.fake.committed.toMap())
        assertEquals("0 3 * * * /sbin/reboot\n", addons.crontab())
        assertFalse(SITES_SCRIPT in addons.fake.files)
    }

    @Test
    fun `no importa el tamaño del router, sino la memoria libre al encender`() = runTest {
        val (addons, api) = setup()
        val before = addons.fake.committed.toMap()
        addons.memory = 128L * MIB to 20L * MIB
        assertEquals("se ofrece igual", ThreatSites.Ready(on = false, sites = null, allowed = emptyList()), api.read())
        try {
            api.set(true)
            fail("no cabe")
        } catch (e: UserFacingException) {
            assertEquals(txt(R.string.sites_error_low_memory, SITES_FREE_MEMORY / MIB), e.text)
        }
        assertEquals("no se escribió nada", before, addons.fake.committed.toMap())
        assertFalse(SITES_SCRIPT in addons.fake.files || SITES_CRON_LINE in addons.crontab())

        addons.memory = 128L * MIB to 40L * MIB
        api.set(true)
        assertTrue((api.read() as ThreatSites.Ready).on)
    }

    @Test
    fun `si la lista no llega, se deshace`() = runTest {
        val (addons, api) = setup()
        addons.sitesOffline = true
        try {
            api.set(true)
            fail("tenía que deshacerse")
        } catch (_: ChangeRevertedException) {
        }
        assertFalse((api.read() as ThreatSites.Ready).on)
    }

    @Test
    fun `mientras dnsmasq no contesta no se da por apagado`() = runTest {
        val (addons, api) = setup()
        api.set(true)
        addons.sitesSilent = true // reiniciándose, quizá con la lista aún puesta
        try {
            api.set(false)
            fail("no se sabe si se quitó")
        } catch (_: ChangeRevertedException) {
        }
        assertTrue("el script sigue para quitarla", SITES_SCRIPT in addons.fake.files && SITES_CRON_LINE in addons.crontab())
    }

    @Test
    fun `apagado o con un nombre que no lo es, no permite nada`() = runTest {
        val (addons, api) = setup()
        val before = addons.fake.committed.toMap()
        for ((site, reason) in listOf("ejemplo.com" to R.string.sites_error_off, "no es un sitio" to R.string.sites_error_name)) {
            try {
                api.permit(site, allow = true)
                fail("tenía que fallar")
            } catch (e: UserFacingException) {
                assertEquals(txt(reason), e.text)
            }
        }
        assertEquals(before, addons.fake.committed.toMap())
    }

    @Test
    fun `saca el nombre del sitio de lo que se escribe`() {
        assertEquals("www.ejemplo.com", siteName(" https://usuario@www.Ejemplo.com:8443/a/b?c#d "))
        assertEquals("ejemplo.com", siteName("ejemplo.com."))
        assertEquals("xn--espaa-rta.com", siteName("españa.com"))
        for (bad in listOf("", "com", "a b.com", "ejemplo.com;reboot", "$(reboot).com", "../etc", "192.168.1.1", "*.com", "-a.com", "ejemplo.com\nx.com")) {
            assertNull(bad, siteName(bad))
        }
    }

    @Test
    fun `el script queda completo y solo acepta datos sin sorpresas`() {
        val script = threatSitesScript("cfg01411c")
        assertFalse("faltan huecos: $script", Regex("@[A-Z_]+@").containsMatchIn(script))
        assertTrue("dhcp.cfg01411c" in script)
        assertTrue("no baja la lista sin memoria libre", "-ge 16384 ] || fail" in script)
        assertFalse('\r' in script)
        try {
            threatSitesScript("x; reboot")
            fail("sección no válida")
        } catch (_: IllegalArgumentException) {
        }
    }

    @Test
    fun `cuantos sitios hay, segun la direccion de prueba`() {
        assertEquals(125_188, sitesCount("10.1.233.4"))
        for (bad in listOf("192.0.2.1", "10.1.2", "10.1.2.300", "::1", "")) assertNull(bad, sitesCount(bad))
    }
}
