package dev.angel.wrtcontrol.data

import dev.angel.wrtcontrol.R
import dev.angel.wrtcontrol.txt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.net.InetSocketAddress

class RelayRouteTest {

    private val config = RelayConfig("Router|aa", "relay.example.org", 443, "ssh-ed25519 AAAA", "abcde12345", "", 443, "00")
    private val home = InetSocketAddress("192.168.1.1", 443)

    private class FakeEngine(private val failWith: String? = null) : RelayEngine {
        var started = 0
        var stopped = 0

        override fun start(config: RelayConfig): RelayHandle {
            failWith?.let { throw IllegalStateException(it) }
            started++
            return object : RelayHandle {
                override val localPort = 40000
                override fun check() = Unit
                override fun stop() {
                    stopped++
                }
            }
        }
    }

    private fun route(engine: RelayEngine?, local: Boolean = true, homeAnswers: Boolean = true, clock: () -> Long = { 0L }) =
        RelayRoute(engine, onLocalNetwork = { local }, now = clock, reachable = { _, _ -> homeAnswers }).also { it.config = config }

    @Test
    fun `sin relay, todo directo`() {
        val r = RelayRoute(FakeEngine(), onLocalNetwork = { false })
        assertEquals(home, r.route(home, directOnly = false))
    }

    @Test
    fun `en casa directo, fuera por el relay`() {
        val engine = FakeEngine()
        assertEquals(home, route(engine).route(home, directOnly = false))
        assertEquals(0, engine.started)

        val away = route(engine, local = false)
        val target = away.route(home, directOnly = false)
        assertEquals(RouterTransport.LOOPBACK_V4, target.address)
        assertEquals(40000, target.port)
        assertTrue(away.viaRelay)

        // En un Wi-Fi que no es el de casa (el router no contesta), también por el relay.
        assertEquals(40000, route(engine, homeAnswers = false).route(home, directOnly = false).port)
        // Al quitar el acceso desde este teléfono, solo directo.
        assertEquals(home, route(engine, local = false).route(home, directOnly = true))
    }

    @Test
    fun `lo de casa se recuerda un rato y la conexion con el relay se reutiliza`() {
        var now = 0L
        var asked = 0
        val engine = FakeEngine()
        val r = RelayRoute(engine, onLocalNetwork = { true }, now = { now }, reachable = { _, _ -> asked++; false }).also { it.config = config }
        repeat(3) { r.route(home, directOnly = false) }
        assertEquals("se mira una vez", 1, asked)
        assertEquals("un solo arranque", 1, engine.started)
        now += RelayRoute.HOME_CACHE_MS + 1
        r.route(home, directOnly = false)
        assertEquals(2, asked)
        now += RelayRoute.IDLE_MS + 1
        r.stopIfIdle()
        assertFalse(r.viaRelay)
        assertEquals(1, engine.stopped)
    }

    @Test
    fun `cambiar o quitar la configuracion cierra la conexion`() {
        val engine = FakeEngine()
        val r = route(engine, local = false)
        r.route(home, directOnly = false)
        r.config = config.copy(relayRouterId = "otro")
        assertFalse(r.viaRelay)
        assertEquals(1, engine.stopped)
    }

    @Test
    fun `si el relay falla, lo explica`() {
        val cases = mapOf(
            "relay_router_offline" to R.string.relay_error_router_offline,
            "relay_rejected" to R.string.relay_error_phone_rejected,
            "relay_host_key" to R.string.relay_error_phone_host_key,
            "dial tcp: i/o timeout" to R.string.relay_unavailable,
        )
        for ((message, text) in cases) {
            try {
                route(FakeEngine(failWith = message), local = false).route(home, directOnly = false)
                fail("tenía que fallar: $message")
            } catch (e: TunnelUnavailableException) {
                assertEquals(message, txt(text), e.text)
            }
        }
        try {
            route(null, local = false).route(home, directOnly = false)
            fail("sin la librería nativa tenía que fallar")
        } catch (e: TunnelUnavailableException) {
            assertEquals(txt(R.string.router_tunnel_missing), e.text)
        }
    }
}
