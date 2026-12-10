package dev.angel.wrtcontrol.openwrt

import dev.angel.wrtcontrol.UserFacingException
import dev.angel.wrtcontrol.parental.ChangeRevertedException
import dev.angel.wrtcontrol.parental.FakeOpenWrt
import dev.angel.wrtcontrol.ubus.Credentials
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class InternetDnsTest {

    private fun TestScope.api(fake: FakeOpenWrt): InternetDnsApi {
        fake.clock = { testScheduler.currentTime }
        return InternetDnsApi(fake.router.client(Credentials("root", ""), io = StandardTestDispatcher(testScheduler)))
    }

    /** La instancia principal como viene de serie, con un reenvío por dominio que puso alguien. */
    private fun FakeOpenWrt.stock(vararg options: Pair<String, Any>) =
        section("cfg01411c", "dnsmasq", "domain" to "lan", "server" to listOf("/casa.lan/192.168.1.5"), *options)

    @Test
    fun `lee lo que dice la instancia principal`() {
        val stock = uciSection("cfg01411c", "dnsmasq", "domain" to "lan")
        assertEquals(DnsChoice.Isp, dnsChoiceOf(stock))
        assertEquals(DnsChoice.Isp, dnsChoiceOf(uciSection("x", "dnsmasq", "server" to listOf("/casa.lan/192.168.1.5"))))
        val ours = uciSection("x", "dnsmasq", "noresolv" to "1", "server" to listOf("1.1.1.1", "1.0.0.1"), DNS_MARK to "cloudflare")
        assertEquals(DnsChoice.Provider(DnsProvider.Cloudflare), dnsChoiceOf(ours))
        val luci = uciSection("x", "dnsmasq", "noresolv" to "1", "server" to listOf("9.9.9.10"))
        assertEquals(DnsChoice.Other(listOf("9.9.9.10")), dnsChoiceOf(luci))
        // Lo cambiaron en LuCI después de la app: ya no es el de la app.
        val changed = uciSection("x", "dnsmasq", "noresolv" to "1", "server" to listOf("8.8.8.8"), DNS_MARK to "cloudflare")
        assertEquals(DnsChoice.Other(listOf("8.8.8.8")), dnsChoiceOf(changed))
    }

    @Test
    fun `la principal es la primera que no es de un perfil`() {
        val profile = uciSection("wrtc_dns_p1", "dnsmasq", "port" to "5301")
        val main = uciSection("cfg01411c", "dnsmasq")
        assertEquals("cfg01411c", mainDnsmasq(listOf(profile, main))?.name)
        assertNull(mainDnsmasq(listOf(profile)))
    }

    @Test
    fun `elige un proveedor y vuelve dejando lo de antes`() = runTest {
        val fake = FakeOpenWrt()
        fake.stock()
        val api = api(fake)
        assertEquals(DnsChoice.Isp, api.read()?.choice)

        api.set(DnsChoice.Provider(DnsProvider.Cloudflare))
        assertEquals("1", fake.option("cfg01411c", "noresolv"))
        assertEquals(listOf("/casa.lan/192.168.1.5", "1.1.1.1", "1.0.0.1"), fake.list("cfg01411c", "server"))
        assertEquals(DnsChoice.Provider(DnsProvider.Cloudflare), api.read()?.choice)

        // De uno a otro: la copia de lo de antes no se pisa.
        api.set(DnsChoice.Provider(DnsProvider.Quad9))
        assertEquals(listOf("/casa.lan/192.168.1.5", "9.9.9.9", "149.112.112.112"), fake.list("cfg01411c", "server"))

        api.set(null)
        assertNull(fake.option("cfg01411c", "noresolv"))
        assertEquals(listOf("/casa.lan/192.168.1.5"), fake.list("cfg01411c", "server"))
        assertNull(fake.option("cfg01411c", DNS_MARK))
        assertNull(fake.option("cfg01411c", DNS_BACKUP_SERVER))
        assertEquals("lan", fake.option("cfg01411c", "domain"))
        assertEquals(DnsChoice.Isp, api.read()?.choice)
    }

    @Test
    fun `al volver deja los servidores que habia puesto alguien`() = runTest {
        val fake = FakeOpenWrt()
        fake.section("cfg01411c", "dnsmasq", "domain" to "lan", "noresolv" to "1", "server" to listOf("/casa.lan/192.168.1.5", "9.9.9.10"))
        val api = api(fake)
        assertEquals(DnsChoice.Other(listOf("9.9.9.10")), api.read()?.choice)

        api.set(DnsChoice.Provider(DnsProvider.Google))
        assertEquals(listOf("/casa.lan/192.168.1.5", "8.8.8.8", "8.8.4.4"), fake.list("cfg01411c", "server"))
        api.set(null)
        assertEquals("1", fake.option("cfg01411c", "noresolv"))
        assertEquals(listOf("/casa.lan/192.168.1.5", "9.9.9.10"), fake.list("cfg01411c", "server"))
    }

    @Test
    fun `si el proveedor no contesta desde el router no se toca nada`() = runTest {
        val fake = FakeOpenWrt()
        fake.stock()
        fake.unreachableDns = DnsProvider.AdGuard.servers.toSet()
        try {
            api(fake).set(DnsChoice.Provider(DnsProvider.AdGuard))
            fail("no tenía que cambiarse")
        } catch (_: UserFacingException) {
        }
        assertNull(fake.option("cfg01411c", "noresolv"))
        assertNull(fake.option("cfg01411c", DNS_MARK))
    }

    @Test
    fun `si el router deja de resolver con el cambio se deshace`() = runTest {
        val fake = FakeOpenWrt()
        fake.stock()
        fake.rollbackAllowed = true
        val api = api(fake)
        var applies = 0
        fake.intercept = { call ->
            if (call.name == "uci.apply") applies++
            // El primer apply mira si hay otro pendiente; tras el de verdad, dnsmasq no resuelve.
            fake.localDnsDown = applies >= 2
            null
        }
        try {
            api.set(DnsChoice.Provider(DnsProvider.Cloudflare))
            fail("tenía que deshacerse")
        } catch (_: ChangeRevertedException) {
        }
        assertNull(fake.option("cfg01411c", "noresolv"))
        assertEquals(listOf("/casa.lan/192.168.1.5"), fake.list("cfg01411c", "server"))
        assertTrue(applies >= 2)
    }

    @Test
    fun `sabe si el proveedor intercepta el DNS`() = runTest {
        val fake = FakeOpenWrt()
        fake.stock()
        val api = api(fake)
        assertEquals(Interception.NotIntercepted, api.interception())
        fake.ispAnswersAnyServer = true
        assertEquals(Interception.Intercepted, api.interception())
        fake.ispAnswersAnyServer = false
        fake.offline = true
        assertEquals(Interception.Unknown, api.interception())
    }
}
