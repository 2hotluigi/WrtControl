package dev.angel.wrtcontrol.openwrt

import dev.angel.wrtcontrol.addons.FakeAddons
import dev.angel.wrtcontrol.parental.ChangeRevertedException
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

class EncryptedDnsTest {

    private val doh = DnsChoice.Provider(DnsProvider.Cloudflare, DnsProtocol.Https)

    private fun TestScope.setup(): Pair<FakeAddons, InternetDnsApi> {
        val addons = FakeAddons()
        addons.fake.clock = { testScheduler.currentTime }
        addons.fake.section("cfg01411c", "dnsmasq", "domain" to "lan", "server" to listOf("/casa.lan/192.168.1.5"))
        val ubus = addons.router.client(Credentials("root", ""), io = StandardTestDispatcher(testScheduler))
        return addons to InternetDnsApi(ubus, installWaitMs = 5_000, pollMs = 100)
    }

    private fun FakeAddons.servers() = fake.list("cfg01411c", "server")

    @Test
    fun `deja https-dns-proxy sin tocar dnsmasq ni el cortafuegos y con una instancia propia`() {
        val stock = listOf(
            uciSection("config", "main", "force_dns" to "1", "dnsmasq_config_update" to "*"),
            uciSection("cfg01", "https-dns-proxy", "resolver_url" to DnsProvider.Cloudflare.dohUrl, "listen_port" to "5053"),
            uciSection("cfg02", "https-dns-proxy", "resolver_url" to DnsProvider.Google.dohUrl, "listen_port" to "5054"),
            uciSection("mio", "https-dns-proxy", "resolver_url" to "https://doh.example.org/dns-query", "listen_port" to "5055"),
        )
        val changes = dohChanges(stock, DnsProvider.Quad9)
        assertEquals(
            listOf(
                DohChange.Set("config", mapOf("force_dns" to "0", "dnsmasq_config_update" to "-")),
                DohChange.Delete("cfg01"),
                DohChange.Delete("cfg02"),
                DohChange.Add(dohSection(DnsProvider.Quad9)),
            ),
            changes,
        )
        // Lo que puso alguien con otra dirección se queda; y si ya está como debe, no hay nada que hacer.
        val done = listOf(uciSection("config", "main", "force_dns" to "0", "dnsmasq_config_update" to "-"), stock[3], dohSection(DnsProvider.Quad9))
        assertEquals(emptyList<DohChange>(), dohChanges(done, DnsProvider.Quad9))
        assertEquals(listOf(DohChange.Delete(DOH_SECTION)), dohChanges(done, null))
        assertEquals("9.9.9.9,149.112.112.112", dohSection(DnsProvider.Quad9).text("bootstrap_dns"))
    }

    @Test
    fun `el vigilante va en su linea del crontab y respeta lo demas`() {
        val other = "0 3 * * * /sbin/reboot\n"
        val on = withDnsWatch(other, on = true)
        assertEquals(other + DNS_WATCH_LINE + "\n", on)
        assertEquals(on, withDnsWatch(on, on = true))
        assertEquals(other, withDnsWatch(on, on = false))
        assertEquals("", withDnsWatch(DNS_WATCH_LINE + "\n", on = false))
        assertTrue(hasOtherCronJobs(on))
        assertFalse(hasOtherCronJobs(DNS_WATCH_LINE + "\n"))
    }

    @Test
    fun `el script del vigilante solo acepta nombres y direcciones validos`() {
        val script = dnsWatchScript("cfg01411c", DOH_PORT, "1.1.1.1")
        assertTrue("dhcp.cfg01411c.server" in script)
        assertTrue("127.0.0.1#$DOH_PORT" in script)
        assertTrue("probe 53 1.1.1.1" in script)
        for ((section, ip) in listOf("x; rm -rf /" to "1.1.1.1", "cfg01411c" to "1.1.1.1; reboot")) {
            try {
                dnsWatchScript(section, DOH_PORT, ip)
                fail("no tenía que aceptar $section $ip")
            } catch (_: IllegalArgumentException) {
            }
        }
    }

    @Test
    fun `instala, cifra con Cloudflare y vuelve a sin cifrar`() = runTest {
        val (addons, api) = setup()
        assertFalse(api.read()!!.dohInstalled)

        api.installDoh(PackageTool.PackageManager)
        // Arrancó solo y cambió dnsmasq: la app lo para y dnsmasq queda como estaba.
        assertFalse(addons.dohRunning)
        assertTrue("https-dns-proxy stop" in addons.initActions && "https-dns-proxy disable" in addons.initActions)
        assertEquals(listOf("/casa.lan/192.168.1.5"), addons.servers())
        assertEquals("0", addons.fake.option("config", "force_dns"))
        assertEquals("-", addons.fake.option("config", "dnsmasq_config_update"))
        assertNull(addons.fake.committed["cfg01doh"])
        assertTrue(api.read()!!.dohInstalled)

        api.set(doh)
        assertTrue(addons.dohRunning)
        assertEquals(listOf("/casa.lan/192.168.1.5", DOH_SERVER), addons.servers())
        assertEquals(DnsProvider.Cloudflare.dohUrl, addons.fake.option(DOH_SECTION, "resolver_url"))
        assertEquals(doh, api.read()!!.choice)
        assertTrue(DNS_WATCH_LINE in addons.fake.files[CRONTAB].orEmpty())
        assertTrue(addons.fake.files[DNS_WATCH_SCRIPT].orEmpty().startsWith("#!/bin/sh"))

        api.set(DnsChoice.Provider(DnsProvider.Cloudflare))
        assertFalse(addons.dohRunning)
        assertEquals(listOf("/casa.lan/192.168.1.5", "1.1.1.1", "1.0.0.1"), addons.servers())
        assertFalse(DNS_WATCH_LINE in addons.fake.files[CRONTAB].orEmpty())
        assertNull(addons.fake.files[DNS_WATCH_SCRIPT])

        api.set(null)
        assertEquals(listOf("/casa.lan/192.168.1.5"), addons.servers())
        assertEquals(DnsChoice.Isp, api.read()!!.choice)
    }

    @Test
    fun `si el DoH no contesta desde el router se deshace y se para`() = runTest {
        val (addons, api) = setup()
        addons.fake.rollbackAllowed = true
        api.installDoh(PackageTool.PackageManager)
        addons.dohBlocked = true
        try {
            api.set(doh)
            fail("tenía que deshacerse")
        } catch (_: ChangeRevertedException) {
        }
        assertFalse(addons.dohRunning)
        assertEquals(listOf("/casa.lan/192.168.1.5"), addons.servers())
        assertEquals(DnsChoice.Isp, api.read()!!.choice)
        assertFalse(DNS_WATCH_LINE in addons.fake.files[CRONTAB].orEmpty())
    }

    @Test
    fun `sin instalar no se puede cifrar`() = runTest {
        val (_, api) = setup()
        try {
            api.set(doh)
            fail("falta https-dns-proxy")
        } catch (_: dev.angel.wrtcontrol.UserFacingException) {
        }
    }

    @Test
    fun `lo que dejo el vigilante se lee como el DNS cifrado sin contestar`() {
        val section = uciSection(
            "cfg01411c", "dnsmasq",
            DNS_MARK to "cloudflare", DNS_PROTO to "https", DNS_FALLBACK to "1", DNS_BACKUP_SERVER to listOf("9.9.9.10"),
            "server" to listOf("9.9.9.10"),
        )
        assertEquals(doh, dnsChoiceOf(section))
        assertTrue(inFallback(section))
        // Volver a elegirlo lo devuelve al cifrado y quita la marca.
        val changes = dnsChanges(section, doh)
        assertTrue(DnsOption.Items("server", listOf(DOH_SERVER)) in changes)
        assertTrue(DnsOption.Text(DNS_FALLBACK, null) in changes)
    }
}
