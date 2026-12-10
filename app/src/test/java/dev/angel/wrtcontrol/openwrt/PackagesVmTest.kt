package dev.angel.wrtcontrol.openwrt

import dev.angel.wrtcontrol.data.RouterAddress
import dev.angel.wrtcontrol.ubus.Credentials
import dev.angel.wrtcontrol.ubus.UbusClient
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * El listado de paquetes contra un OpenWrt de verdad: se lee (y trae `base-files`), y con el gestor
 * de paquetes roto se dice que no se puede leer en vez de dar todo por no instalado. Romperlo (mover
 * `apk`, o el fichero de estado de opkg en 24.10, y dejarlo después como estaba) solo en una VM de
 * QEMU, nunca en un router de casa.
 *
 *   set WRTCONTROL_VM=192.168.56.2
 *   gradlew testDebugUnitTest --tests "*PackagesVmTest*" --rerun
 */
class PackagesVmTest {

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
        val http = OkHttpClient.Builder().callTimeout(30, TimeUnit.SECONDS).build()
        return UbusClient(RouterAddress.endpoint(vm!!), http, Credentials("root", password))
    }

    @Test
    fun `lee los paquetes instalados`(): Unit = runBlocking {
        assumeTrue("Define WRTCONTROL_VM para probar contra un router", vm != null)
        val packages = client().installedPackages()
        assertNotNull(packages)
        assertTrue(packages!!.readable)
        assertTrue("base-files" in packages)
    }

    @Test
    fun `con el gestor de paquetes roto dice que no se puede leer`(): Unit = runBlocking {
        assumeTrue("Define WRTCONTROL_VM para probar contra un router", vm != null)
        assumeTrue("Solo en una VM de QEMU", "QEMU" in ssh("cat /sys/class/dmi/id/sys_vendor 2>/dev/null"))
        // 25.12: sin apk, package-manager-call lee el estado de opkg, que no existe. 24.10: sin ese fichero.
        val target = if (ssh("[ -x /usr/bin/apk ] && echo apk") == "apk") "/usr/bin/apk" else "/usr/lib/opkg/status"
        ssh("mv $target $target.wrtc")
        try {
            val packages = client().installedPackages()!!
            assertFalse(packages.readable)
            assertTrue(packages.versions.isEmpty())
        } finally {
            ssh("mv $target.wrtc $target")
        }
        assertTrue("vuelve a leerse", client().installedPackages()!!.readable)
    }
}
