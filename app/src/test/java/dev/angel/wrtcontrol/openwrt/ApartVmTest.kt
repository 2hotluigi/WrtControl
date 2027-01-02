package dev.angel.wrtcontrol.openwrt

import dev.angel.wrtcontrol.data.RouterAddress
import dev.angel.wrtcontrol.ubus.Credentials
import dev.angel.wrtcontrol.ubus.UbusClient
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * Apartar aparatos contra un OpenWrt de verdad (como DevicesVmTest): la red que crea la app, lo que
 * netifd y dnsmasq hacen con ella y que se quita al devolver el último. Usa dos aparatos inventados
 * (MAC privadas que no son de nadie) y lo borra todo al terminar. La red y dnsmasq se recargan.
 *
 *   set WRTCONTROL_VM=192.168.56.2
 *   gradlew testDebugUnitTest --tests "*ApartVmTest*" --rerun
 */
class ApartVmTest {

    private val vm: String? = System.getenv("WRTCONTROL_VM")
    private val sshOptions = System.getenv("WRTCONTROL_SSH_OPTS")?.split(' ')?.filter { it.isNotBlank() }.orEmpty()
    private val password: String = System.getenv("WRTCONTROL_PASSWORD").orEmpty()

    private val tv = "02:00:00:00:00:A1"
    private val camera = "02:00:00:00:00:A2"
    private val sections = listOf("host_0200000000a1", "host_0200000000a2")

    private fun ssh(command: String): String {
        var out = ""
        repeat(4) {
            val process = ProcessBuilder(listOf("ssh", "-o", "BatchMode=yes") + sshOptions + listOf("root@$vm", command))
                .redirectErrorStream(true).start()
            out = process.inputStream.bufferedReader().readText()
            process.waitFor(60, TimeUnit.SECONDS)
            if (process.exitValue() != 255) return out.trim()
            Thread.sleep(1000)
        }
        return out.trim()
    }

    private fun dnsmasq(pattern: String): String = ssh("grep -ih '$pattern' /var/etc/dnsmasq.conf.* 2>/dev/null || true")

    /** dnsmasq se reinicia otra vez cuando la interfaz nueva ya está levantada: se le da un momento. */
    private fun dnsmasqSoon(pattern: String): String {
        repeat(WAIT_TRIES) {
            dnsmasq(pattern).ifEmpty { null }?.let { return it }
            Thread.sleep(WAIT_MS)
        }
        return ""
    }

    /** ¿Resuelve nombres? Recién reiniciado tarda un instante en volver a contestar. */
    private fun resolves(): Boolean {
        repeat(WAIT_TRIES) {
            if (ssh("nslookup localhost 127.0.0.1 >/dev/null 2>&1 && echo si || echo no").endsWith("si")) return true
            Thread.sleep(WAIT_MS)
        }
        return false
    }

    @Test
    fun `apartar dos aparatos y devolverlos en un router de verdad`(): Unit = runBlocking {
        assumeTrue("Define WRTCONTROL_VM para probar contra la VM", vm != null)
        assumeTrue("Ya hay una red apartada en el router", ssh("uci -q get network.$APART_INTERFACE || true").isEmpty())
        val http = OkHttpClient.Builder().callTimeout(90, TimeUnit.SECONDS).build()
        val api = OpenWrtApi(UbusClient(RouterAddress.endpoint(vm!!), http, Credentials("root", password)))
        val home = api.interfaces().first { it.name == api.homeLayout().main }
        val firewall = ssh("uci show firewall")

        try {
            api.deviceSettings.save(DeviceEdit(tv, "Tele de la sala", null), api.interfaces())
            api.apart.set(tv, true)

            // La red: una dirección más del router sobre el mismo puente, fuera de la red de casa.
            val net = apartNetwork(api.interfaces())!!
            assertFalse("otra red que la de casa", ipv4InSubnet(net.address, home.ipv4.first()))
            assertEquals(home.device, ssh("uci -q get network.$APART_INTERFACE.device"))
            assertTrue("el puente tiene las dos", ssh("ip -4 addr show ${home.device}").contains(net.address + "/"))
            assertTrue("la de casa sigue", ssh("ip -4 addr show ${home.device}").contains(home.ipv4.first().address + "/"))
            assertEquals("el cortafuegos no se toca", firewall, ssh("uci show firewall"))

            // El reparto: solo reservas, y la de la tele es de esa red. Conserva su nombre.
            val range = dnsmasqSoon("dhcp-range=set:$APART_INTERFACE")
            assertTrue("solo direcciones reservadas: $range", range.contains("static"))
            val tvIp = ssh("uci -q get dhcp.${sections[0]}.ip")
            assertTrue("la tele, en la red apartada: $tvIp", ipv4InSubnet(tvIp, net))
            assertTrue("dnsmasq la reserva", dnsmasqSoon(tv).contains(tvIp))
            assertEquals("Tele de la sala", ssh("uci -q get dhcp.${sections[0]}.$LABEL_OPTION"))
            assertTrue("dnsmasq sigue resolviendo", resolves())

            // La app la enseña apartada; repetirlo no cambia nada.
            assertTrue(api.devices().single { it.mac == tv }.apart)
            api.apart.set(tv, true)
            assertEquals(tvIp, ssh("uci -q get dhcp.${sections[0]}.ip"))

            // Otro aparato: misma red, otra dirección.
            api.apart.set(camera, true)
            val cameraIp = ssh("uci -q get dhcp.${sections[1]}.ip")
            assertTrue(ipv4InSubnet(cameraIp, net))
            assertNotEquals(tvIp, cameraIp)

            // Devolver uno deja la red para el otro; la tele conserva el nombre y pierde la dirección.
            api.apart.set(tv, false)
            assertEquals("", ssh("uci -q get dhcp.${sections[0]}.ip"))
            assertEquals("Tele de la sala", ssh("uci -q get dhcp.${sections[0]}.$LABEL_OPTION"))
            assertFalse(api.devices().single { it.mac == tv }.apart)
            assertEquals(net.address, apartNetwork(api.interfaces())?.address)

            // Devolver el último quita la red y el reparto: el router queda como estaba.
            api.apart.set(camera, false)
            assertEquals("", ssh("uci -q show network.$APART_INTERFACE"))
            assertEquals("", ssh("uci -q show dhcp.$APART_POOL"))
            assertEquals("", ssh("uci -q show dhcp.${sections[1]}"))
            assertFalse("el puente ya no tiene esa dirección", ssh("ip -4 addr show ${home.device}").contains(net.address + "/"))
            assertTrue("dnsmasq sigue resolviendo", resolves())
            assertEquals("", dnsmasq("dhcp-range=set:$APART_INTERFACE"))
            assertTrue("dnsmasq sigue resolviendo", resolves())
        } finally {
            ssh(
                (sections.map { "dhcp.$it" } + "dhcp.$APART_POOL" + "network.$APART_INTERFACE").joinToString("; ") { "uci -q delete $it" } +
                    "; uci commit; /etc/init.d/network reload; /etc/init.d/dnsmasq restart; true",
            )
        }
    }

    private companion object {
        const val WAIT_TRIES = 15
        const val WAIT_MS = 2000L
    }
}
