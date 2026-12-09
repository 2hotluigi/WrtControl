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
 * Las luces contra un OpenWrt de verdad. Que el ACL de LuCI deja verlas y escribir `system` se mira
 * en cualquier router (solo lee). Apagarlas y encenderlas, solo si el router tiene luces (la VM de
 * QEMU no tiene) y se pide con `WRTCONTROL_VM_LEDS=1`: en un router de casa se apagan de verdad
 * un momento.
 *
 *   set WRTCONTROL_VM=192.168.56.2
 *   gradlew testDebugUnitTest --tests "*LedsVmTest*" --rerun
 */
class LedsVmTest {

    private val vm: String? = System.getenv("WRTCONTROL_VM")
    private val password: String = System.getenv("WRTCONTROL_PASSWORD").orEmpty()

    private fun client(): UbusClient {
        val http = OkHttpClient.Builder().callTimeout(2, TimeUnit.MINUTES).build()
        return UbusClient(RouterAddress.endpoint(vm!!), http, Credentials("root", password))
    }

    @Test
    fun `el ACL de LuCI deja ver las luces y escribir system`(): Unit = runBlocking {
        assumeTrue("Define WRTCONTROL_VM para probar contra un router", vm != null)
        val client = client()
        client.login(Credentials("root", password))
        val acl = client.acl()
        assertTrue("luci getLEDs", acl.canCall("luci", "getLEDs"))
        assertTrue("uci system", acl.canWrite("system"))
        // Sin luces (la VM) se lee igual, sin errores, y no se ofrece nada.
        val lights = LedsApi(client).read()
        assertFalse(lights.off)
    }

    @Test
    fun `apagarlas y encenderlas deja el router como estaba`(): Unit = runBlocking {
        assumeTrue("Define WRTCONTROL_VM para probar contra un router", vm != null)
        assumeTrue("Define WRTCONTROL_VM_LEDS=1 para apagar las luces", System.getenv("WRTCONTROL_VM_LEDS") == "1")
        val client = client()
        val api = LedsApi(client)
        assumeTrue("El router no tiene luces", api.read().leds.isNotEmpty())
        val before = client.uciSections("system", "led")
        try {
            api.set(off = true)
            assertTrue(api.read().off)
            api.set(off = false)
            assertFalse(api.read().off)
            assertEquals(before, client.uciSections("system", "led"))
        } finally {
            if (api.read().off) api.set(off = false)
        }
    }
}
