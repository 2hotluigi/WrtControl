package dev.angel.wrtcontrol.openwrt

import dev.angel.wrtcontrol.UserFacingException
import dev.angel.wrtcontrol.ubus.Credentials
import dev.angel.wrtcontrol.ubus.FakeRouter
import dev.angel.wrtcontrol.ubus.accessDenied
import dev.angel.wrtcontrol.ubus.ok
import dev.angel.wrtcontrol.ubus.status
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Que el historial de consumo sobreviva a una actualización de OpenWrt (ver UpgradeKeep.kt). */
class UpgradeKeepTest {

    /** El de serie en 24.10 y 25.12. */
    private val stock = "## This file contains files and directories that should\n## be preserved during an upgrade.\n\n# /etc/example.conf\n"
    private val ready = Recorder.Ready(UsageHistory(emptyList(), emptyList()))

    private var conf: String? = stock
    private var readable = true
    private var writable = true
    private var writes = 0

    private fun TestScope.api(): UpgradeKeepApi {
        val router = FakeRouter { call ->
            when (call.name) {
                "session.login" -> ok("""{"ubus_rpc_session":"s1","timeout":300,"expires":300}""")
                "uci.get" -> ok("""{"values":{"c":{".type":"nlbwmon",".name":"c","database_directory":"$NLBW_DIR","commit_interval":"1h"}}}""")
                "file.read" -> if (!readable) accessDenied else conf?.let { ok("""{"data":${JsonPrimitive(it)}}""") } ?: status(4)
                "file.write" -> if (!writable) accessDenied else {
                    assertEquals(SYSUPGRADE_CONF, call.args["path"]!!.jsonPrimitive.content)
                    conf = call.args["data"]!!.jsonPrimitive.content
                    writes++
                    ok()
                }
                else -> status(3)
            }
        }
        return UpgradeKeepApi(router.client(Credentials("root", ""), io = StandardTestDispatcher(testScheduler)))
    }

    @Test
    fun `una carpeta se conserva si esta ella o la que la contiene, no un comentario ni un nombre parecido`() {
        for (line in listOf(VNSTAT_DIR, "$VNSTAT_DIR/", "  $VNSTAT_DIR/  ", "/etc/", "/etc", "/")) {
            assertTrue(line, keepsOnUpgrade("$stock$line\n", VNSTAT_DIR))
        }
        for (line in listOf("", "# $VNSTAT_DIR/", "$VNSTAT_DIR-viejo/", "$VNSTAT_DIR/vnstat.db", "/etc/wrtc")) {
            assertFalse(line, keepsOnUpgrade("$stock$line\n", VNSTAT_DIR))
        }
    }

    @Test
    fun `anade solo lo que falta y conserva lo demas tal cual`() {
        assertEquals("$stock$VNSTAT_DIR/\n$NLBW_DIR/\n", withKeptDirs(stock, listOf(VNSTAT_DIR, NLBW_DIR)))
        assertEquals("sin salto al final", "/etc/a\n$NLBW_DIR/\n", withKeptDirs("/etc/a", listOf(NLBW_DIR)))
        assertEquals("$NLBW_DIR/\n", withKeptDirs("", listOf(NLBW_DIR)))
        val byHand = "$stock$VNSTAT_DIR\n"
        assertEquals(byHand, withKeptDirs(byHand, listOf(VNSTAT_DIR)))
    }

    @Test
    fun `ve lo que se perderia, lo apunta una vez y ya no lo pide`() = runTest {
        val api = api()
        assertEquals(listOf(VNSTAT_DIR, NLBW_DIR), api.atRisk(ready))
        assertEquals("sin vnStat listo, su carpeta no cuenta", listOf(NLBW_DIR), api.atRisk(Recorder.NeedsSetup))
        api.keep(listOf(VNSTAT_DIR, NLBW_DIR))
        assertEquals("$stock$VNSTAT_DIR/\n$NLBW_DIR/\n", conf)
        assertEquals(emptyList<String>(), api.atRisk(ready))
        api.keep(listOf(VNSTAT_DIR))
        assertEquals("apuntado ya, no se vuelve a escribir", 1, writes)
    }

    @Test
    fun `sin el fichero lo crea`() = runTest {
        conf = null
        api().keep(listOf(NLBW_DIR))
        assertEquals("$NLBW_DIR/\n", conf)
    }

    @Test
    fun `si el router no deja, no lo ofrece y al intentarlo lo dice`() = runTest {
        val api = api()
        writable = false
        try {
            api.keep(listOf(NLBW_DIR))
            fail("tenía que fallar")
        } catch (_: UserFacingException) {
        }
        assertEquals(stock, conf)
        readable = false
        assertEquals(emptyList<String>(), api.atRisk(ready))
    }
}
