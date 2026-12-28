package dev.angel.wrtcontrol.openwrt

import dev.angel.wrtcontrol.data.RouterAddress
import dev.angel.wrtcontrol.ubus.Credentials
import dev.angel.wrtcontrol.ubus.UbusClient
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * El DNS cifrado (DoH) contra un OpenWrt de verdad, solo en una VM de QEMU con internet: instala
 * https-dns-proxy, cifra con Cloudflare, corta el 443 del router para ver que el vigilante vuelve al
 * DNS de antes (y al cifrado cuando contesta otra vez) y lo deja todo como estaba, sin el paquete.
 *
 *   set WRTCONTROL_VM=192.168.56.2
 *   gradlew testDebugUnitTest --tests "*EncryptedDnsVmTest*" --rerun
 */
class EncryptedDnsVmTest {

    private val vm: String? = System.getenv("WRTCONTROL_VM")
    private val sshOptions = System.getenv("WRTCONTROL_SSH_OPTS")?.split(' ')?.filter { it.isNotBlank() }.orEmpty()
    private val password: String = System.getenv("WRTCONTROL_PASSWORD").orEmpty()

    private fun ssh(command: String): String {
        val process = ProcessBuilder(listOf("ssh", "-o", "BatchMode=yes") + sshOptions + listOf("root@$vm", "sh", "-s"))
            .redirectErrorStream(true).start()
        process.outputStream.bufferedWriter().use { it.write(command) }
        val out = process.inputStream.bufferedReader().readText()
        process.waitFor(2, TimeUnit.MINUTES)
        return out.trim()
    }

    private fun client(): UbusClient {
        val http = OkHttpClient.Builder().callTimeout(10, TimeUnit.MINUTES).build()
        return UbusClient(RouterAddress.endpoint(vm!!), http, Credentials("root", password))
    }

    /** Lo que lanza cron cada minuto, tres veces seguidas. */
    private fun runWatch() = ssh("for i in 1 2 3; do sh $DNS_WATCH_SCRIPT; done")

    /** ¿Resuelve el router? Con unos segundos de margen: tras un cambio, dnsmasq y el DoH se recargan. */
    private fun resolves() = "Address" in ssh("for i in 1 2 3 4 5 6 7 8 9 10; do nslookup openwrt.org 127.0.0.1 && break; sleep 1; done")

    /**
     * ¿Acaba parándose https-dns-proxy? Con una conexión abierta al proveedor no sale al pedírselo, y
     * procd lo mata a los 5 s (visto en snapshot desde el 2026-12-24: tarda 4).
     */
    private fun stops() =
        ssh("for i in 1 2 3 4 5 6 7 8 9 10; do pidof https-dns-proxy >/dev/null || { echo parado; break; }; sleep 1; done") == "parado"

    private fun servers() = ssh("uci -q get dhcp.@dnsmasq[0].server")

    @Test
    fun `cifra con Cloudflare, vuelve al de antes si no contesta y lo recupera`(): Unit = runBlocking {
        assumeTrue("Define WRTCONTROL_VM para probar contra un router", vm != null)
        assumeTrue("Solo en una VM de QEMU", "QEMU" in ssh("cat /sys/class/dmi/id/sys_vendor 2>/dev/null"))
        val api = InternetDnsApi(client())
        assumeTrue("La VM necesita internet", api.interception() != Interception.Unknown)
        val tool = client().installedPackages()?.tool
        assumeTrue("El router tiene que poder instalar paquetes", tool != null)
        val dhcp = ssh("uci export dhcp")
        val crontab = ssh("cat /etc/crontabs/root 2>/dev/null")
        try {
            api.installDoh(tool!!)
            assertFalse("parado tras instalar", "https-dns-proxy" in ssh("ps w | grep [h]ttps-dns-proxy"))
            assertEquals("-", ssh("uci -q get https-dns-proxy.config.dnsmasq_config_update"))
            assertFalse("dnsmasq como estaba", "127.0.0.1#" in servers())

            val doh = DnsChoice.Provider(DnsProvider.Cloudflare, DnsProtocol.Https)
            api.set(doh)
            assertEquals(doh, api.read()?.choice)
            assertTrue("-p $DOH_PORT" in ssh("ps w | grep [h]ttps-dns-proxy"))
            assertTrue(DOH_SERVER in servers())
            assertTrue("el router resuelve por el DoH", resolves())
            assertTrue(DNS_WATCH_LINE in ssh("cat /etc/crontabs/root"))

            // Sin 443 hacia fuera, el DoH deja de contestar: el vigilante vuelve al DNS de antes.
            ssh(
                "nft add table inet wrtctest; nft add chain inet wrtctest out '{ type filter hook output priority 0; }';" +
                    "nft add rule inet wrtctest out tcp dport 443 drop; nft add rule inet wrtctest out udp dport 443 drop;" +
                    "/etc/init.d/https-dns-proxy restart",
            )
            runWatch()
            assertEquals("1", ssh("uci -q get dhcp.@dnsmasq[0].$DNS_FALLBACK"))
            assertFalse(DOH_SERVER in servers())
            assertTrue(api.read()!!.fallback)
            assertTrue("sigue resolviendo sin cifrar", resolves())

            ssh("nft delete table inet wrtctest; /etc/init.d/https-dns-proxy restart; sleep 5")
            runWatch()
            assertTrue(DOH_SERVER in servers())
            assertFalse(api.read()!!.fallback)

            api.set(null)
            assertEquals(DnsChoice.Isp, api.read()?.choice)
            assertTrue("parado al dejar de cifrar", stops())
            assertFalse(DNS_WATCH_LINE in ssh("cat /etc/crontabs/root 2>/dev/null"))
        } finally {
            ssh(
                "nft delete table inet wrtctest 2>/dev/null; /etc/init.d/https-dns-proxy stop; /etc/init.d/https-dns-proxy disable;" +
                    "(apk del luci-app-https-dns-proxy https-dns-proxy || opkg remove luci-app-https-dns-proxy https-dns-proxy) >/dev/null 2>&1;" +
                    "rm -f /etc/config/https-dns-proxy* $DNS_WATCH_SCRIPT /tmp/wrtc-dns-watch;" +
                    "uci import dhcp <<'EOF'\n$dhcp\nEOF\nuci commit dhcp; /etc/init.d/dnsmasq restart;" +
                    (if (crontab.isEmpty()) ": >" else "printf '%s\\n' '${crontab.replace("'", "")}' >") + " /etc/crontabs/root; /etc/init.d/cron restart",
            )
        }
    }
}
