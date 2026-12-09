package dev.angel.wrtcontrol.openwrt

import dev.angel.wrtcontrol.parental.FakeOpenWrt
import dev.angel.wrtcontrol.ubus.Credentials
import dev.angel.wrtcontrol.ubus.accessDenied
import dev.angel.wrtcontrol.ubus.ok
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LedsTest {

    /** Las luces de un router de ejemplo, como las da `luci getLEDs`. */
    private val ledsJson = """
        {"green:wan":{"triggers":["none","netdev"],"active_trigger":"netdev","brightness":1,"max_brightness":1},
         "blue:status":{"triggers":["none","default-on"],"active_trigger":"default-on","brightness":1,"max_brightness":1}}
    """.trimIndent()

    private val inits = mutableListOf<String>()

    private fun TestScope.api(fake: FakeOpenWrt, leds: String? = ledsJson): LedsApi {
        fake.clock = { testScheduler.currentTime }
        fake.intercept = { call ->
            when (call.name) {
                "luci.getLEDs" -> if (leds == null) accessDenied else ok(leds)
                "luci.setInitAction" -> {
                    inits += "${call.args["name"]} ${call.args["action"]}".replace("\"", "")
                    ok("""{"result":true}""")
                }
                else -> null
            }
        }
        return LedsApi(fake.router.client(Credentials("root", ""), io = StandardTestDispatcher(testScheduler)))
    }

    /** La sección que pone el propio router a la luz de internet (board.d), que la app no toca. */
    private fun FakeOpenWrt.board() = apply {
        section("led_wan", "led", "name" to "WAN", "sysfs" to "green:wan", "trigger" to "netdev", "dev" to "eth1")
    }

    @Test
    fun `lee las luces que hay y si estan apagadas`() = runTest {
        val lights = api(FakeOpenWrt().board()).read()
        assertEquals(listOf("blue:status", "green:wan"), lights.leds)
        assertFalse(lights.off)
    }

    @Test
    fun `apagarlas añade una seccion por luz y arranca led, sin tocar las del router`() = runTest {
        val fake = FakeOpenWrt().board()
        val api = api(fake)

        api.set(off = true)

        assertEquals("blue:status", fake.option("wrtc_led_0", "sysfs"))
        assertEquals("green:wan", fake.option("wrtc_led_1", "sysfs"))
        listOf("wrtc_led_0", "wrtc_led_1").forEach {
            assertEquals("none", fake.option(it, "trigger"))
            assertEquals("0", fake.option(it, "default"))
        }
        assertEquals("netdev", fake.option("led_wan", "trigger"))
        assertEquals(listOf("led start"), inits)
        assertTrue(api.read().off)

        // Otra vez apagar no duplica nada.
        api.set(off = true)
        assertNull(fake.option("wrtc_led_2", "sysfs"))
        assertEquals(1, inits.size)
    }

    @Test
    fun `encenderlas quita solo las secciones de la app`() = runTest {
        val fake = FakeOpenWrt().board()
        val api = api(fake)
        api.set(off = true)

        api.set(off = false)

        assertNull(fake.option("wrtc_led_0", "sysfs"))
        assertNull(fake.option("wrtc_led_1", "sysfs"))
        assertEquals("netdev", fake.option("led_wan", "trigger"))
        assertEquals(listOf("led start", "led start"), inits)
        assertFalse(api.read().off)
    }

    @Test
    fun `sin permiso para ver las luces no se ofrece nada`() = runTest {
        val api = api(FakeOpenWrt().board(), leds = null)
        assertEquals(RouterLights(), api.read())
        api.set(off = true)
        assertTrue("no escribe nada", inits.isEmpty())
    }
}
