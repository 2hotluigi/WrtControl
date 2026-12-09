package dev.angel.wrtcontrol.openwrt

import dev.angel.wrtcontrol.data.RouterAddress
import dev.angel.wrtcontrol.ubus.Credentials
import dev.angel.wrtcontrol.ubus.UbusClient
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * Encender un equipo contra un OpenWrt de verdad: instala luci-app-wol si falta (solo en una VM de
 * QEMU: en un router de casa instalaría un paquete) y manda la señal al cliente de pruebas por la
 * red de casa, por `luci.wol` en 25.12 y por `file exec` en 24.10.
 *
 *   set WRTCONTROL_VM=192.168.56.2
 *   gradlew testDebugUnitTest --tests "*WakeOnLanVmTest*" --rerun
 */
class WakeOnLanVmTest {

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

    @Test
    fun `instala lo necesario y manda la senal por la red de casa`(): Unit = runBlocking {
        assumeTrue("Define WRTCONTROL_VM para probar contra la VM", vm != null)
        assumeTrue("Solo en una VM de QEMU", "QEMU" in ssh("cat /sys/class/dmi/id/sys_vendor 2>/dev/null"))
        val http = OkHttpClient.Builder().callTimeout(3, TimeUnit.MINUTES).build()
        val api = OpenWrtApi(UbusClient(RouterAddress.endpoint(vm!!), http, Credentials("root", password)))

        if (wakeSupport(api.addons.packages()) == WakeSupport.Installable) api.wake.install()
        assertEquals(WakeSupport.Ready, wakeSupport(api.addons.packages()))

        // Sin excepción: etherwake salió con 0 por el puente de la red de casa.
        api.wake.wake(CLIENT_MAC, api.interfaces(), api.homeLayout())
    }

    private companion object {
        const val CLIENT_MAC = "02:00:00:00:00:99"
    }
}
