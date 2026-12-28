package dev.angel.wrtcontrol.openwrt

import dev.angel.wrtcontrol.data.RouterAddress
import dev.angel.wrtcontrol.ubus.Credentials
import dev.angel.wrtcontrol.ubus.UbusClient
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * Lo que gasta cada red (ver NetworkUsage.kt) contra un OpenWrt de verdad: con el ACL de LuCI, la app
 * separa lo del cliente de pruebas de casa y lo de otro en una segunda red. Crea esa red y recarga la
 * del router: solo en una máquina virtual, con el cliente de pruebas (tools/vm/netns-client.sh). Lo
 * deja como estaba.
 */
class NetworkUsageVmTest {

    private val vm: String? = System.getenv("WRTCONTROL_VM")
    private val sshOptions = System.getenv("WRTCONTROL_SSH_OPTS")?.split(' ')?.filter { it.isNotBlank() }.orEmpty()

    private fun ssh(command: String): String {
        val process = ProcessBuilder(listOf("ssh", "-o", "BatchMode=yes") + sshOptions + listOf("root@$vm", "sh -s"))
            .redirectErrorStream(true).start()
        process.outputStream.bufferedWriter().use { it.write(command) }
        val out = StringBuilder()
        val reader = Thread { process.inputStream.bufferedReader().forEachLine { out.appendLine(it) } }.apply { isDaemon = true; start() }
        if (!process.waitFor(SSH_TIMEOUT_S, TimeUnit.SECONDS)) process.destroyForcibly()
        reader.join(READER_WAIT_MS)
        return out.toString().trim()
    }

    @Test
    fun `separa lo de casa y lo de otra red`(): Unit = runBlocking {
        assumeTrue("Define WRTCONTROL_VM para probar contra la VM", vm != null)
        assumeTrue("Solo en una máquina virtual", ssh("cat /sys/class/dmi/id/sys_vendor 2>/dev/null").let { "QEMU" in it || "innotek" in it })
        assumeTrue("Hace falta el cliente de pruebas", ssh("$IP netns list 2>/dev/null").contains("wrtc_client"))
        val http = OkHttpClient.Builder().callTimeout(2, TimeUnit.MINUTES).build()
        val password = System.getenv("WRTCONTROL_PASSWORD").orEmpty()
        val api = OpenWrtApi(UbusClient(RouterAddress.endpoint(vm!!), http, Credentials("root", password)))
        when (api.deviceUsage.recorder(api.interfaces(), null)) {
            is DeviceRecorder.Missing -> api.deviceUsage.install(api.interfaces())
            DeviceRecorder.NeedsSetup -> api.deviceUsage.setUp(api.interfaces())
            is DeviceRecorder.Ready -> Unit
        }
        ssh("cp /etc/config/network /tmp/labred-network.bak; cp /etc/config/firewall /tmp/labred-firewall.bak")
        try {
            ssh(SECOND_NETWORK)
            val target = ssh("nslookup downloads.openwrt.org 2>/dev/null | awk '/^Address/ {print \$NF}' | grep -v : | tail -1")
            assertTrue("el router resuelve nombres: $target", target.matches(Regex("[0-9.]+")))
            // Contesta con un error por no llevar el nombre, pero el tráfico cuenta (cada 30 s).
            for (client in listOf("wrtc_client", "labred")) {
                ssh("for i in 1 2 3; do $IP netns exec $client wget -T 5 -q -O /dev/null http://$target/ 2>/dev/null; done")
            }
            ssh("sleep $NLBW_REFRESH_S")

            val networks = (api.deviceUsage.recorder(api.interfaces(), null) as DeviceRecorder.Ready).networks
            assertTrue("hay más de una red: $networks", splitsByNetwork(networks))
            val home = networks.single { it.kind == NetworkKind.Home }
            val other = networks.single { it.name == "labred" }
            assertEquals(NetworkKind.Other, other.kind)
            assertEquals("en la otra red, solo su aparato", listOf(OTHER_MAC), other.devices.map { it.mac })
            assertTrue("el cliente de casa, en casa: $home", home.devices.any { it.mac == "02:00:00:00:00:99" })
            assertTrue("y no el de la otra", home.devices.none { it.mac == OTHER_MAC })
            assertTrue("con lo recibido y lo enviado: $other", other.receivedBytes > 0 && other.sentBytes > 0)

            // Con esa red apagada, sigue saliendo: su dirección está en la configuración.
            ssh("ifdown labred; sleep 2")
            val off = (api.deviceUsage.recorder(api.interfaces(), null) as DeviceRecorder.Ready).networks
            assertTrue("apagada, lo que gastó sigue ahí: $off", off.any { it.name == "labred" && it.totalBytes >= other.totalBytes })
        } finally {
            ssh(
                "$IP netns del labred; $IP link del labred0 2>/dev/null; cp /tmp/labred-network.bak /etc/config/network; " +
                    "cp /tmp/labred-firewall.bak /etc/config/firewall; rm -f /tmp/labred-*.bak; ubus call network reload; fw4 -q reload; sleep 3",
            )
        }
    }

    private companion object {
        const val IP = "/usr/libexec/ip-full"
        const val OTHER_MAC = "02:00:00:00:00:78"

        /** Una red como la de invitados, con su zona y salida a internet, y un aparato en ella. */
        val SECOND_NETWORK = """
            uci -q batch <<-E
            set network.labred_dev=device
            set network.labred_dev.name=br-labred
            set network.labred_dev.type=bridge
            set network.labred_dev.bridge_empty=1
            set network.labred=interface
            set network.labred.proto=static
            set network.labred.device=br-labred
            set network.labred.ipaddr=192.168.78.1
            set network.labred.netmask=255.255.255.0
            set firewall.labred=zone
            set firewall.labred.name=labred
            set firewall.labred.network=labred
            set firewall.labred.input=REJECT
            set firewall.labred.output=ACCEPT
            set firewall.labred.forward=REJECT
            set firewall.labred_fwd=forwarding
            set firewall.labred_fwd.src=labred
            set firewall.labred_fwd.dest=wan
            commit network
            commit firewall
            E
            ubus call network reload; sleep 4; fw4 -q reload
            $IP netns add labred
            $IP link add labred0 type veth peer name labred1
            $IP link set labred1 netns labred
            $IP link set labred0 master br-labred up
            $IP netns exec labred $IP link set labred1 address $OTHER_MAC up
            $IP netns exec labred $IP addr add 192.168.78.50/24 dev labred1
            $IP netns exec labred $IP route add default via 192.168.78.1
            sleep 3
        """.trimIndent()

        /** Lo que tarda nlbwmon en contar una conexión abierta (refresh_interval), con margen. */
        const val NLBW_REFRESH_S = 35
        const val SSH_TIMEOUT_S = 90L
        const val READER_WAIT_MS = 2_000L
    }
}
