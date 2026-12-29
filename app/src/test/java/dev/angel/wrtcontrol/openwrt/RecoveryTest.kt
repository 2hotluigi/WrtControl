package dev.angel.wrtcontrol.openwrt

import dev.angel.wrtcontrol.R
import dev.angel.wrtcontrol.UserFacingException
import dev.angel.wrtcontrol.parental.ChangeRevertedException
import dev.angel.wrtcontrol.parental.FakeOpenWrt
import dev.angel.wrtcontrol.txt
import dev.angel.wrtcontrol.ubus.Credentials
import dev.angel.wrtcontrol.ubus.ok
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class RecoveryTest {

    private val inits = mutableListOf<String>()
    private val cron = "0 3 * * * /sbin/reboot\n"

    /** El router llega a internet: el script, cuando cron lo lanza, lo apunta. */
    private var online = true

    /** La interfaz por la que el router sale a internet. */
    private var exit = "wan"

    private fun TestScope.setup(): Pair<FakeOpenWrt, RecoveryApi> {
        val fake = FakeOpenWrt()
        fake.clock = { testScheduler.currentTime }
        fake.files[CRONTAB] = cron
        fake.section("cfg01e48a", "system", "hostname" to "OpenWrt", config = "system")
        fake.intercept = { call ->
            when (call.name) {
                "luci.setInitAction" -> {
                    inits += "${call.args["name"]} ${call.args["action"]}".replace("\"", "")
                    ok("""{"result":true}""")
                }
                "network.interface.dump" ->
                    ok("""{"interface":[{"interface":"$exit","up":true,"route":[{"target":"0.0.0.0","mask":0,"nexthop":"192.0.2.1"}]}]}""")
                "uci.get" -> {
                    if (online && RECOVER_SCRIPT in fake.files && RECOVER_CRON_LINE in fake.files[CRONTAB].orEmpty()) {
                        fake.committed[RECOVER_MARK]?.put("ready", JsonPrimitive("1"))
                    }
                    null
                }
                else -> null
            }
        }
        return fake to RecoveryApi(fake.router.client(Credentials("root", ""), io = StandardTestDispatcher(testScheduler)))
    }

    @Test
    fun `se enciende y se apaga sin dejar rastro ni tocar lo demas`() = runTest {
        val (fake, api) = setup()
        val before = fake.committed.toMap()
        assertEquals(Recovery(on = false), api.read())

        api.set(true)
        assertEquals(Recovery(on = true), api.read())
        assertEquals("$cron$RECOVER_CRON_LINE\n", fake.files[CRONTAB])
        assertEquals(recoverScript(), fake.files[RECOVER_SCRIPT])
        assertEquals(listOf("cron enable", "cron restart"), inits)

        api.set(false)
        assertEquals(Recovery(on = false), api.read())
        assertEquals(before, fake.committed.toMap())
        assertEquals(cron, fake.files[CRONTAB])
        assertFalse(RECOVER_SCRIPT in fake.files)
    }

    @Test
    fun `si el router no reconoce internet, se deshace del todo`() = runTest {
        val (fake, api) = setup()
        online = false
        try {
            api.set(true)
            fail("tenía que deshacerse")
        } catch (_: ChangeRevertedException) {
        }
        assertEquals(Recovery(on = false), api.read())
        assertEquals(cron, fake.files[CRONTAB])
        assertFalse(RECOVER_SCRIPT in fake.files)
    }

    @Test
    fun `en un punto de acceso no se enciende, porque reiniciaria la red de casa`() = runTest {
        val (fake, api) = setup()
        exit = "lan"
        try {
            api.set(true)
            fail("cortaría la red de casa")
        } catch (e: UserFacingException) {
            assertEquals(txt(R.string.recover_error_access_point), e.text)
        }
        assertEquals(cron, fake.files[CRONTAB])
        assertFalse(RECOVER_SCRIPT in fake.files)
    }

    @Test
    fun `le dice al script cuales son las redes de casa y lee desde cuando no hay internet`() = runTest {
        val (fake, api) = setup()
        api.set(true)
        assertEquals("[\"lan\"]", fake.committed[RECOVER_MARK]!!["home"].toString())
        fake.committed[RECOVER_MARK]!!["down"] = JsonPrimitive("1798000000")
        assertEquals(1_798_000_000L, api.read()!!.downSince)
    }

    @Test
    fun `el script no pregunta a nadie que el router no use ya`() {
        val script = recoverScript()
        assertFalse(Regex("@[A-Z_]+@").containsMatchIn(script))
        // Ni Cloudflare, ni Quad9, ni Google: solo direcciones de documentación.
        val addresses = Regex("""\b\d{1,3}(\.\d{1,3}){3}\b""").findAll(script).map { it.value }.toSet()
        assertEquals(setOf("192.0.2.1", "127.0.0.1"), addresses)
        assertFalse("2606:" in script)
        assertTrue("ip -6 route get 2001:db8::1" in script)
    }

    @Test
    fun `sin su linea en el crontab esta apagado, y encenderlo la vuelve a poner sin perder los cortes`() = runTest {
        val (fake, api) = setup()
        val event = "1798000000-1798000600-1-1"
        fake.section(RECOVER_MARK, RECOVER_MARK, "ready" to "1", "event" to listOf(event), config = "system")
        assertFalse(api.read()!!.on)

        api.set(true)
        assertEquals(Recovery(on = true, listOf(Outage(1_798_000_000, 1_798_000_600, 1, afterRestart = true))), api.read())
        assertTrue(RECOVER_CRON_LINE in fake.files[CRONTAB]!!)
    }

    @Test
    fun `los cortes salen del mas nuevo al mas viejo y lo que no se entiende se salta`() = runTest {
        val (fake, api) = setup()
        val events = listOf("100-400-0-0", "roto", "900-5000-2-0")
        fake.section(RECOVER_MARK, RECOVER_MARK, "event" to events, config = "system")
        assertEquals(
            listOf(Outage(900, 5000, 2, afterRestart = false), Outage(100, 400, 0, afterRestart = false)),
            api.read()!!.outages,
        )
        assertNull(parseOutage("1-2-3-4"))
    }

    @Test
    fun `el script va completo y su linea no se repite`() {
        val script = recoverScript()
        assertFalse(Regex("@[A-Z_]+@").containsMatchIn(script))
        assertTrue("WAIT=300 ;;" in script)
        assertEquals("a\n$RECOVER_CRON_LINE\n", withRecoverLine("a\n$RECOVER_CRON_LINE\n", on = true))
        assertEquals("", withRecoverLine("$RECOVER_CRON_LINE\n", on = false))
    }
}
