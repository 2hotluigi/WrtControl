package dev.angel.wrtcontrol.openwrt

import dev.angel.wrtcontrol.data.RouterAddress
import dev.angel.wrtcontrol.ubus.Credentials
import dev.angel.wrtcontrol.ubus.UbusClient
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * El DNS de internet contra un OpenWrt de verdad: leerlo y la prueba de si el proveedor intercepta el
 * DNS en cualquier router; cambiarlo (recarga dnsmasq) solo en una VM de QEMU con internet, y se deja
 * como estaba.
 *
 *   set WRTCONTROL_VM=192.168.56.2
 *   gradlew testDebugUnitTest --tests "*InternetDnsVmTest*" --rerun
 */
class InternetDnsVmTest {

    private val vm: String? = System.getenv("WRTCONTROL_VM")
    private val sshOptions = System.getenv("WRTCONTROL_SSH_OPTS")?.split(' ')?.filter { it.isNotBlank() }.orEmpty()
    private val password: String = System.getenv("WRTCONTROL_PASSWORD").orEmpty()

    private fun ssh(command: String): String {
        val process = ProcessBuilder(listOf("ssh", "-o", "BatchMode=yes") + sshOptions + listOf("root@$vm", "sh", "-s"))
            .redirectErrorStream(true).start()
        process.outputStream.bufferedWriter().use { it.write(command) }
        val out = process.inputStream.bufferedReader().readText()
        process.waitFor(60, TimeUnit.SECONDS)
        return out.trim()
    }

    private fun client(): UbusClient {
        val http = OkHttpClient.Builder().callTimeout(2, TimeUnit.MINUTES).build()
        return UbusClient(RouterAddress.endpoint(vm!!), http, Credentials("root", password))
    }

    @Test
    fun `lo lee y hace la prueba con el ACL de LuCI`(): Unit = runBlocking {
        assumeTrue("Define WRTCONTROL_VM para probar contra un router", vm != null)
        val api = InternetDnsApi(client())
        assertNotNull("el ACL deja leer dhcp", api.read())
        assertNotNull("el ACL deja usar nslookup", api.interception())
    }

    @Test
    fun `cambia a Cloudflare con reversion y vuelve al de antes`(): Unit = runBlocking {
        assumeTrue("Define WRTCONTROL_VM para probar contra un router", vm != null)
        assumeTrue("Solo en una VM de QEMU", "QEMU" in ssh("cat /sys/class/dmi/id/sys_vendor 2>/dev/null"))
        val api = InternetDnsApi(client())
        assumeTrue("La VM necesita internet", api.interception() != Interception.Unknown)
        val backup = ssh("uci export dhcp")
        try {
            assertEquals(DnsChoice.Isp, api.read()?.choice)
            api.set(DnsChoice.Provider(DnsProvider.Cloudflare))
            assertEquals("1", ssh("uci -q get dhcp.@dnsmasq[0].noresolv"))
            assertTrue("1.1.1.1" in ssh("uci -q get dhcp.@dnsmasq[0].server"))
            assertTrue("el router sigue resolviendo", "Address" in ssh("nslookup openwrt.org 127.0.0.1"))
            assertEquals(DnsChoice.Provider(DnsProvider.Cloudflare), api.read()?.choice)

            api.set(null)
            assertEquals(DnsChoice.Isp, api.read()?.choice)
            assertEquals("", ssh("uci -q get dhcp.@dnsmasq[0].noresolv"))
        } finally {
            ssh("uci import dhcp <<'EOF'\n$backup\nEOF\nuci commit dhcp; /etc/init.d/dnsmasq restart")
        }
    }
}
