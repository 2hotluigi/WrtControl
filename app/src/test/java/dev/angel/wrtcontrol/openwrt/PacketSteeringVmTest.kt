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
 * El reparto entre núcleos contra un OpenWrt de verdad: leerlo en cualquier router; cambiarlo (con
 * `uci apply`, que recarga la red) solo en una VM de QEMU, y se deja como estaba.
 *
 *   set WRTCONTROL_VM=192.168.56.2
 *   gradlew testDebugUnitTest --tests "*PacketSteeringVmTest*" --rerun
 */
class PacketSteeringVmTest {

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
    fun `lo lee como la configuracion`(): Unit = runBlocking {
        assumeTrue("Define WRTCONTROL_VM para probar contra un router", vm != null)
        val value = PacketSteeringApi(client()).read()
        assertNotNull(value)
        val raw = ssh("uci -q get network.@globals[0].packet_steering")
        assertEquals(steeringOf(uciSection("globals", "globals", "packet_steering" to raw.ifEmpty { null })), value)
    }

    @Test
    fun `lo cambia con reversion y la red sigue levantada`(): Unit = runBlocking {
        assumeTrue("Define WRTCONTROL_VM para probar contra un router", vm != null)
        assumeTrue("Solo en una VM de QEMU", "QEMU" in ssh("cat /sys/class/dmi/id/sys_vendor 2>/dev/null"))
        val api = PacketSteeringApi(client())
        val before = ssh("uci -q get network.@globals[0].packet_steering")
        try {
            val target = if (api.read() == Steering.AllCpus) Steering.Off else Steering.AllCpus
            api.set(target)
            assertEquals(target.uci, ssh("uci -q get network.@globals[0].packet_steering"))
            assertEquals(target, api.read())
            assertTrue("la red de casa sigue levantada", ssh("ifstatus lan | jsonfilter -e @.up") == "true")
        } finally {
            val restore = if (before.isEmpty()) "uci -q delete network.@globals[0].packet_steering" else "uci set network.@globals[0].packet_steering=$before"
            ssh("$restore; uci commit network; /etc/init.d/packet_steering reload")
        }
    }
}
