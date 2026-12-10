package dev.angel.wrtcontrol.openwrt

import dev.angel.wrtcontrol.parental.ChangeRevertedException
import dev.angel.wrtcontrol.parental.FakeOpenWrt
import dev.angel.wrtcontrol.ubus.Credentials
import dev.angel.wrtcontrol.ubus.ok
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class PacketSteeringTest {

    private fun TestScope.api(fake: FakeOpenWrt): PacketSteeringApi {
        fake.clock = { testScheduler.currentTime }
        return PacketSteeringApi(fake.router.client(Credentials("root", ""), io = StandardTestDispatcher(testScheduler)))
    }

    @Test
    fun `sin la opcion es lo de serie`() {
        assertEquals(Steering.Default, steeringOf(null))
        assertEquals(Steering.Default, steeringOf(uciSection("globals", "globals", "ula_prefix" to "fd00::/48")))
        assertEquals(Steering.AllCpus, steeringOf(uciSection("globals", "globals", "packet_steering" to "2")))
        assertEquals(Steering.Off, steeringOf(uciSection("globals", "globals", "packet_steering" to "0")))
    }

    @Test
    fun `lo cambia en globals y conserva lo demas`() = runTest {
        val fake = FakeOpenWrt()
        fake.section("globals", "globals", "ula_prefix" to "fd00::/48", "packet_steering" to "1")
        val api = api(fake)
        assertEquals(Steering.Default, api.read())

        api.set(Steering.AllCpus)

        assertEquals("2", fake.option("globals", "packet_steering"))
        assertEquals("fd00::/48", fake.option("globals", "ula_prefix"))
        assertEquals(Steering.AllCpus, api.read())
    }

    @Test
    fun `sin seccion globals la crea`() = runTest {
        val fake = FakeOpenWrt()
        api(fake).set(Steering.Off)
        assertEquals("0", fake.option("globals", "packet_steering"))
    }

    @Test
    fun `si una red se cae con el cambio, se deshace`() = runTest {
        val fake = FakeOpenWrt()
        fake.section("globals", "globals", "packet_steering" to "1")
        fake.rollbackAllowed = true
        val api = api(fake)
        // Tras aplicar, la red de casa deja de estar levantada. El primer `uci apply` es el que mira si
        // hay otro cambio pendiente; el segundo, el de verdad.
        var applies = 0
        fake.intercept = { call ->
            when {
                call.name == "uci.apply" -> { applies++; null }
                call.name == "network.interface.dump" && applies >= 2 ->
                    ok("""{"interface":[{"interface":"lan","up":false},{"interface":"wan","up":true}]}""")
                else -> null
            }
        }
        try {
            api.set(Steering.AllCpus)
            fail("tenía que deshacerse")
        } catch (_: ChangeRevertedException) {
        }
        assertEquals("1", fake.option("globals", "packet_steering"))
        assertTrue(applies >= 2)
    }
}
