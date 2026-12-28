package dev.angel.wrtcontrol.openwrt

import dev.angel.wrtcontrol.ubus.Credentials
import dev.angel.wrtcontrol.ubus.FakeRouter
import dev.angel.wrtcontrol.ubus.ok
import dev.angel.wrtcontrol.ubus.status
import dev.angel.wrtcontrol.ui.home.choosablePeriods
import dev.angel.wrtcontrol.ui.home.periodEnd
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

/** Los periodos anteriores de nlbwmon: cuáles hay, de cuándo a cuándo y lo de cada aparato en uno. */
class NlbwmonPeriodsTest {

    private val nov = LocalDate.of(2026, 11, 1)
    private val dec = LocalDate.of(2026, 12, 1)
    private val oct = LocalDate.of(2026, 10, 1)
    private val sep = LocalDate.of(2026, 9, 1)

    @Test
    fun `lee los periodos del mas reciente al mas antiguo y se salta lo que no es una fecha`() {
        assertEquals(listOf(dec, nov), parsePeriods("""{ "periods": [ "2026-11-01", "2026-12-01", "x", "2026-12-01" ] }"""))
        assertEquals(emptyList<LocalDate>(), parsePeriods("""{ "periods": [  ] }"""))
        assertEquals(emptyList<LocalDate>(), parsePeriods("Usage: nlbwmon-action"))
    }

    @Test
    fun `se eligen el de ahora y los dos anteriores, y cada uno acaba la vispera del siguiente`() {
        val recorder = DeviceRecorder.Ready(emptyList(), periods = listOf(dec, nov, oct, sep))
        assertEquals(listOf(dec, nov, oct), choosablePeriods(recorder))
        assertEquals(LocalDate.of(2026, 11, 30), periodEnd(nov, recorder.periods))
        assertEquals(LocalDate.of(2026, 10, 31), periodEnd(oct, recorder.periods))
        assertEquals("el de ahora no ha acabado", null, periodEnd(dec, recorder.periods))
    }

    @Test
    fun `lee los periodos con lo de este y pide uno anterior con su fecha`() = runTest {
        val commands = mutableListOf<List<String>>()
        val router = FakeRouter { call ->
            when (call.name) {
                "session.login" -> ok("""{"ubus_rpc_session":"s1","timeout":300,"expires":300}""")
                "uci.get" -> if (call.args["config"]?.jsonPrimitive?.content == "nlbwmon") {
                    ok("""{"values":{"cfg01":{".type":"nlbwmon",".name":"cfg01","database_directory":"$NLBW_DIR","commit_interval":"1h"}}}""")
                } else {
                    ok("""{"values":{}}""")
                }
                "file.exec" -> {
                    val params = call.args["params"]!!.jsonArray.map { it.jsonPrimitive.content }
                    commands += params
                    val usage = if ("-t" in params) "[\"9C:29:76:00:00:07\",\"192.168.1.31\",1,4096,3,1024,2]" else ""
                    when (params.first()) {
                        "periods" -> ok(exec("""{ "periods": [ "2026-11-01", "2026-12-01" ] }"""))
                        "download" -> ok(exec("""{"columns":["mac","ip","conns","rx_bytes","rx_pkts","tx_bytes","tx_pkts"],"data":[$usage]}"""))
                        else -> status(6)
                    }
                }
                else -> status(3)
            }
        }
        val api = DeviceUsageApi(router.client(Credentials("root", ""), io = StandardTestDispatcher(testScheduler)))

        val recorder = api.recorder(emptyList(), freeKiB = null) as DeviceRecorder.Ready
        assertEquals(listOf(dec, nov), recorder.periods)

        val november = api.period(nov, emptyList())
        assertEquals(listOf(DeviceUsage("9C:29:76:00:00:07", 4096, 1024)), november.devices)
        assertTrue(listOf("download", "-g", "mac,ip", "-t", "2026-11-01") in commands)
    }

    private fun exec(stdout: String) = """{"code":0,"stdout":${JsonPrimitive(stdout)}}"""
}
