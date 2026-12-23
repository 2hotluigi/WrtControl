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
 * El bloqueo de sitios peligrosos contra un OpenWrt de verdad, solo en una VM de QEMU con internet:
 * lo enciende (cron lanza el script, que baja la lista), comprueba que el router deja de resolver un
 * sitio de la lista y sigue resolviendo los demás, lo permite y lo apaga sin dejar rastro.
 *
 *   set WRTCONTROL_VM=192.168.56.2
 *   gradlew testDebugUnitTest --tests "*ThreatSitesVmTest*" --rerun
 */
class ThreatSitesVmTest {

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

    private fun resolves(name: String) = "NXDOMAIN" !in ssh("nslookup -type=a $name 127.0.0.1 2>&1")

    @Test
    fun `bloquea los sitios de la lista, deja pasar uno y se apaga`(): Unit = runBlocking {
        assumeTrue("Define WRTCONTROL_VM para probar contra un router", vm != null)
        assumeTrue("Solo en una VM de QEMU", "QEMU" in ssh("cat /sys/class/dmi/id/sys_vendor 2>/dev/null"))
        // En la CI siempre hay internet: saltarse la prueba allí la daría por buena sin hacerla.
        val online = (1..ONLINE_TRIES).any { ssh("wget -q -T 15 -O /dev/null https://downloads.openwrt.org/ && echo bien") == "bien" }
        if (System.getenv("CI") != null) assertTrue("la VM no tiene internet", online) else assumeTrue("La VM necesita internet", online)
        val http = OkHttpClient.Builder().callTimeout(2, TimeUnit.MINUTES).build()
        val api = ThreatSitesApi(UbusClient(RouterAddress.endpoint(vm!!), http, Credentials("root", password)))
        val before = ssh("cat /etc/config/dhcp /etc/crontabs/root 2>/dev/null")
        assumeTrue("Ya está encendido", api.read() == ThreatSites.Ready(on = false, sites = null, allowed = emptyList()))
        try {
            api.set(true)
            val on = api.read() as ThreatSites.Ready
            assertTrue("$on", on.on && on.sites!! >= SITES_MIN)

            val bad = ssh("sed -n 's#^local=/\\(.*\\)/\$#\\1#p' /tmp/dnsmasq*.d/wrtc_threat_sites.conf | grep -m1 '^[a-z]*\\.com\$'")
            assertTrue("un sitio de la lista: $bad", bad.endsWith(".com"))
            assertFalse("lo bloquea", resolves(bad))
            assertTrue("deja pasar lo demás", resolves("openwrt.org"))

            api.permit(bad, allow = true)
            assertTrue("permitido", resolves(bad))
            assertTrue("los demás siguen bloqueados", (api.read() as ThreatSites.Ready).sites!! >= SITES_MIN)

            api.permit(bad, allow = false)
            api.set(false)
            assertEquals(ThreatSites.Ready(on = false, sites = null, allowed = emptyList()), api.read())
            assertEquals(before, ssh("cat /etc/config/dhcp /etc/crontabs/root 2>/dev/null"))
            assertTrue("sin rastro", ssh("ls -d /tmp/wrtc-threat-sites* $SITES_SCRIPT /tmp/dnsmasq*.d/wrtc_threat* 2>/dev/null").isEmpty())
            assertTrue(resolves("openwrt.org"))
        } finally {
            ssh(
                "for o in $SITES_MARK $SITES_ALLOW; do uci -q delete dhcp.@dnsmasq[0].\$o; done; uci commit dhcp;" +
                    "sed -i '/$SITES_MARK/d;/wrtc-threat-sites/d' /etc/crontabs/root; /etc/init.d/cron restart;" +
                    "rm -rf $SITES_SCRIPT /tmp/wrtc-threat-sites* /tmp/dnsmasq*.d/wrtc_threat*; /etc/init.d/dnsmasq restart",
            )
        }
    }

    private companion object {
        const val ONLINE_TRIES = 3
    }
}
