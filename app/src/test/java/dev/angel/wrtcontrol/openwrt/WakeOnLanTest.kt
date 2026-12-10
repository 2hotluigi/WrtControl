package dev.angel.wrtcontrol.openwrt

import dev.angel.wrtcontrol.UserFacingException
import dev.angel.wrtcontrol.ubus.Credentials
import dev.angel.wrtcontrol.ubus.FakeRouter
import dev.angel.wrtcontrol.ubus.Reply
import dev.angel.wrtcontrol.ubus.ok
import dev.angel.wrtcontrol.ubus.status
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

class WakeOnLanTest {

    private val interfaces = listOf(NetInterface("lan", up = true, device = "br-lan", l3Device = "br-lan"))
    private val layout = HomeLayout(listOf("lan"), null)
    private val pc = "9c:29:76:00:00:0a"

    private val calls = mutableListOf<String>()

    /** [luciWol]: el router tiene el objeto `luci.wol` (25.12); si no, solo `file exec` (24.10). [code]: lo que da etherwake. */
    private fun TestScope.api(luciWol: Boolean, code: Int = 0): WakeApi {
        val router = FakeRouter { call ->
            when (call.name) {
                "session.login" -> ok("""{"ubus_rpc_session":"s1","timeout":300,"expires":300}""")
                // Como rpcd en 24.10, sin el objeto: error de JSON-RPC, no un estado de ubus.
                "luci.wol.exec" -> if (!luciWol) Reply.Result("""{"error":{"code":-32000,"message":"Object not found"}}""") else {
                    calls += "luci.wol " + call.args["name"]!!.jsonPrimitive.content + " " +
                        call.args["args"]!!.jsonArray.joinToString(" ") { it.jsonPrimitive.content }
                    ok("""{"stdout":"","stderr":"","code":$code}""")
                }
                "file.exec" -> {
                    calls += "file " + call.args["command"]!!.jsonPrimitive.content + " " +
                        call.args["params"]!!.jsonArray.joinToString(" ") { it.jsonPrimitive.content }
                    ok("""{"code":$code,"stdout":""}""")
                }
                else -> status(3)
            }
        }
        return WakeApi(router.client(Credentials("root", ""), io = StandardTestDispatcher(testScheduler)))
    }

    @Test
    fun `en 25_12 va por luci_wol con el puente de casa`() = runTest {
        api(luciWol = true).wake(pc, interfaces, layout)
        assertEquals(listOf("luci.wol /usr/bin/etherwake -i br-lan 9C:29:76:00:00:0A"), calls)
    }

    @Test
    fun `en 24_10, sin luci_wol, va por file exec`() = runTest {
        api(luciWol = false).wake(pc, interfaces, layout)
        assertEquals(listOf("file /usr/bin/etherwake -i br-lan 9C:29:76:00:00:0A"), calls)
    }

    @Test
    fun `si etherwake falla o la MAC no vale, lo dice`() = runTest {
        for ((mac, code) in listOf(pc to 1, "no-es-una-mac" to 0)) {
            try {
                api(luciWol = true, code = code).wake(mac, interfaces, layout)
                fail("tenía que fallar con $mac")
            } catch (_: UserFacingException) {
            }
        }
    }

    @Test
    fun `se ofrece segun los paquetes`() {
        val tool = PackageTool.PackageManager
        assertEquals(WakeSupport.Ready, wakeSupport(InstalledPackages(tool, mapOf(WOL_PACKAGE to "1", "etherwake" to "1"))))
        assertEquals(WakeSupport.Installable, wakeSupport(InstalledPackages(tool, mapOf("base-files" to "1"))))
        assertEquals(WakeSupport.Unavailable, wakeSupport(InstalledPackages(null, mapOf("base-files" to "1"))))
        assertEquals(WakeSupport.Unavailable, wakeSupport(InstalledPackages(tool, emptyMap(), readable = false)))
        assertEquals(WakeSupport.Unavailable, wakeSupport(null))
    }
}
