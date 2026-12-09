package dev.angel.wrtcontrol.openwrt

import dev.angel.wrtcontrol.data.RouterAddress
import dev.angel.wrtcontrol.ubus.Credentials
import dev.angel.wrtcontrol.ubus.UbusClient
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * Flujos por dispositivo contra un OpenWrt de verdad (ver Flows.kt): el cliente de pruebas habla
 * con algo de fuera y la app tiene que ver ese destino en su ficha, sin que salga el tráfico con el
 * propio router.
 *
 * El tráfico de prueba va por UDP a la pasarela de la salida a internet, que para la app es "de
 * fuera" sin ser internet: así no hace falta que la VM tenga salida, y sobre todo el flujo sigue
 * **vivo** mientras se lee. Con TCP no serviría: en cuanto se cierra pasa a TIME_WAIT y
 * `getConntrackList` se salta esos (lo hace su propio código, ver Flows.kt).
 *
 * No escribe nada en el router: solo lee y manda unos paquetes desde el cliente de pruebas.
 *
 *   set WRTCONTROL_VM=192.168.56.2
 *   gradlew testDebugUnitTest --tests "*FlowsVmTest*" --rerun
 */
class FlowsVmTest {

    private val vm: String? = System.getenv("WRTCONTROL_VM")
    private val sshOptions = System.getenv("WRTCONTROL_SSH_OPTS")?.split(' ')?.filter { it.isNotBlank() }.orEmpty()
    private val password: String = System.getenv("WRTCONTROL_PASSWORD").orEmpty()

    /** Ejecuta [command] en el router por la entrada de `sh -s`, para que las comillas lleguen tal cual. */
    private fun ssh(command: String): String {
        val process = ProcessBuilder(listOf("ssh", "-o", "BatchMode=yes") + sshOptions + listOf("root@$vm", "sh -s"))
            .redirectErrorStream(true).start()
        process.outputStream.bufferedWriter().use { it.write(command) }
        val out = process.inputStream.bufferedReader().readText()
        process.waitFor(SSH_TIMEOUT_S, TimeUnit.SECONDS)
        return out.trim()
    }

    /** Manda unas consultas desde el cliente de pruebas a [target]: UDP al 53, que se queda vivo en conntrack. */
    private fun talkToOutside(target: String) {
        ssh("for i in 1 2 3; do $NETNS nslookup openwrt.org $target >/dev/null 2>&1; done; true")
    }

    @Test
    fun `los destinos del cliente de pruebas salen en su ficha`(): Unit = runBlocking {
        assumeTrue("Define WRTCONTROL_VM para probar contra la VM", vm != null)
        assumeTrue("Hace falta el cliente de pruebas", ssh("$IP_FULL netns list 2>/dev/null").contains("wrtc_client"))
        val gateway = ssh("$IP_FULL route show default").split(' ').getOrNull(2).orEmpty()
        assumeTrue("Hace falta la pasarela de la salida a internet: '$gateway'", gateway.matches(Regex("[0-9.]+")))

        val host = vm!!
        val http = OkHttpClient.Builder().callTimeout(1, TimeUnit.MINUTES).build()
        val api = OpenWrtApi(UbusClient(RouterAddress.endpoint(host), http, Credentials("root", password)))
        val interfaces = api.interfaces()

        // Que el router lo tenga en la tabla de vecinos: si no, la app no sabe qué dirección es suya.
        ssh("$NETNS ping -c 1 -W 1 $host >/dev/null 2>&1; true")
        val devices = api.devices(interfaces)
        val client = devices.firstOrNull { it.mac == CLIENT_MAC }
        assumeTrue("El cliente de pruebas tiene que estar en Dispositivos: ${devices.map { it.mac }}", client != null)

        // Los flujos son los vivos: se genera el tráfico y se lee enseguida, con un par de intentos.
        var reading: FlowReading = FlowReading.NotAllowed
        var target: FlowTarget? = null
        repeat(TRIES) {
            talkToOutside(gateway)
            reading = api.flows.read(devices, interfaces)
            target = (reading as? FlowReading.Ready)
                ?.devices?.firstOrNull { it.mac == CLIENT_MAC }
                ?.targets?.firstOrNull { it.address == gateway }
            if (target != null) return@repeat
            Thread.sleep(RETRY_MS)
        }

        assertTrue("el router deja leer los flujos: $reading", reading is FlowReading.Ready)
        val ready = reading as FlowReading.Ready
        val found = target
        assertTrue("el destino de fuera sale en la ficha del cliente: ${ready.devices}", found != null)
        assertTrue("es la consulta de DNS que se mandó: $found", found!!.port == DNS_PORT && found.protocol == "udp")
        assertTrue("con tráfico contado: $found", found.totalBytes > 0 && found.flows > 0)

        // Lo que va al propio router es tráfico de dentro y no cuenta como un destino.
        val routerOwn = routerAddresses(interfaces)
        val all = ready.devices.flatMap { device -> device.targets.map { it.address } }
        assertTrue("el propio router no sale como destino: $all", all.none { it in routerOwn })
    }

    private companion object {
        const val IP_FULL = "/usr/libexec/ip-full"
        const val NETNS = "$IP_FULL netns exec wrtc_client"
        const val CLIENT_MAC = "02:00:00:00:00:99"
        const val DNS_PORT = 53
        const val SSH_TIMEOUT_S = 60L
        const val TRIES = 3
        const val RETRY_MS = 1000L
    }
}
