package dev.angel.wrtcontrol.addons

import dev.angel.wrtcontrol.R
import dev.angel.wrtcontrol.UserFacingException
import dev.angel.wrtcontrol.data.RouterAddress
import dev.angel.wrtcontrol.openwrt.CRONTAB
import dev.angel.wrtcontrol.txt
import dev.angel.wrtcontrol.ubus.Credentials
import dev.angel.wrtcontrol.ubus.UbusClient
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.security.KeyPairGenerator
import java.util.concurrent.TimeUnit

/**
 * El acceso por el relay contra un OpenWrt de verdad y un relay de verdad (relay/): la app escribe
 * llave, script y crontab con el ACL de LuCI, cron abre el túnel con dbclient y el relay llega por
 * él a la web HTTPS del router (y no llega si la web está parada). Al quitarlo,
 * el túnel se cierra y el router queda como estaba. Con la llave de otro relay, no se activa y lo
 * explica.
 *
 * WRTCONTROL_RELAY es host:puerto del relay visto desde el router; WRTCONTROL_RELAY_ADMIN, la orden
 * que llega a su CLI (en la CI, el binario; en casa, por ejemplo,
 * "ssh mi-servidor docker exec -i wrtc-relay wrtc-relay"):
 *
 *   set WRTCONTROL_VM=192.168.56.2
 *   set WRTCONTROL_RELAY=192.168.56.1:2443
 *   set WRTCONTROL_RELAY_ADMIN=ssh mi-servidor docker exec -i wrtc-relay wrtc-relay
 *   gradlew testDebugUnitTest --tests "*RelayVmTest*" --rerun
 */
class RelayVmTest {

    private val vm: String? = System.getenv("WRTCONTROL_VM")
    private val relay: String? = System.getenv("WRTCONTROL_RELAY")
    private val admin = System.getenv("WRTCONTROL_RELAY_ADMIN")?.split(' ')?.filter { it.isNotBlank() }.orEmpty()
    private val sshOptions = System.getenv("WRTCONTROL_SSH_OPTS")?.split(' ')?.filter { it.isNotBlank() }.orEmpty()
    private val password: String = System.getenv("WRTCONTROL_PASSWORD").orEmpty()

    private fun run(command: List<String>, input: String? = null): Pair<Int, String> {
        val process = ProcessBuilder(command).redirectErrorStream(true).start()
        process.outputStream.bufferedWriter().use { if (input != null) it.write(input) }
        val out = process.inputStream.bufferedReader().readText()
        process.waitFor(2, TimeUnit.MINUTES)
        return process.exitValue() to out.trim()
    }

    /** Ejecuta [command] en el router; lo manda por la entrada estándar (sin comillas que se pierdan en Windows). */
    private fun ssh(command: String): String =
        run(listOf("ssh", "-o", "BatchMode=yes") + sshOptions + listOf("root@$vm", "sh", "-s"), command).second

    /** Una orden de la CLI del relay (sus líneas); falla la prueba si no sale bien. */
    private fun relayCli(vararg args: String, input: String? = null): List<String> {
        val (code, out) = run(admin + args, input)
        assertEquals("wrtc-relay ${args.joinToString(" ")}: $out", 0, code)
        return out.lines()
    }

    private fun probeFails(id: String): Boolean = run(admin + listOf("probe", id)).first != 0

    private fun routerKey(): RelayRouterKey {
        val pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        return RelayRouterKey(pair.private.encoded.takeLast(32).toByteArray(), pair.public.encoded.takeLast(32).toByteArray())
    }

    private fun relayFiles(): String = ssh("ls /etc/luci-uploads/ | grep wrtc-relay || true")

    @Test
    fun `el router sale hacia el relay, se llega a su web y al quitarlo queda como estaba`(): Unit = runBlocking {
        assumeTrue("Define WRTCONTROL_VM, WRTCONTROL_RELAY y WRTCONTROL_RELAY_ADMIN", vm != null && relay != null && admin.isNotEmpty())
        val http = OkHttpClient.Builder().callTimeout(30, TimeUnit.SECONDS).build()
        val api = RelayApi(UbusClient(RouterAddress.endpoint(vm!!), http, Credentials("root", password)))
        val (host, port) = relay!!.substringBeforeLast(':') to relay.substringAfterLast(':').toInt()
        // `hostkey` da la llave del relay y, debajo, su huella.
        val endpoint = RelayEndpoint(host, port, relayCli("hostkey").first { it.startsWith("ssh-ed25519 ") })
        val key = routerKey()
        val id = relayCli("add-router", "-name", "RelayVmTest", input = key.authorizedKey + "\n").last()

        val existed = ssh("test -f $CRONTAB && echo si || echo no") == "si"
        val original = if (existed) ssh("cat $CRONTAB") + "\n" else ""
        val wasRunning = ssh("pgrep crond >/dev/null && echo si || echo no") == "si"
        try {
            assertTrue("el relay no lo ve antes de activarlo", probeFails(id))

            api.enable(endpoint, key)
            assertEquals(RelayTarget(host, port), api.read()?.target)
            assertEquals(true, api.read()?.running)
            relayCli("probe", id) // el relay llega por el túnel a la web del router
            // Con la web parada, dbclient no confirma el canal: probe mira el camino entero, no solo el túnel.
            ssh("/etc/init.d/uhttpd stop")
            try {
                assertTrue("probe con la web del router parada", probeFails(id))
            } finally {
                ssh("/etc/init.d/uhttpd start; for i in 1 2 3 4 5 6 7 8 9 10; do wget -q -O /dev/null http://127.0.0.1/ && break; sleep 1; done")
            }
            assertTrue(ssh("cat $CRONTAB").startsWith(original.trim()))

            api.disable()
            assertEquals(original, if (existed) ssh("cat $CRONTAB") + "\n" else "")
            assertEquals("", relayFiles())
            assertEquals("sin túnel", "", ssh("pgrep -f '^dbclient .*wrtc-relay' || true"))
            assertTrue("el relay ya no llega", probeFails(id))

            // Con la llave de otro relay no se activa, lo explica y no deja nada.
            val other = routerKey().authorizedKey
            try {
                api.enable(endpoint.copy(hostKey = other), key)
                fail("tenía que fallar con otra llave de relay")
            } catch (e: UserFacingException) {
                assertEquals(txt(R.string.relay_error_host_key), e.text)
            }
            assertEquals(original, if (existed) ssh("cat $CRONTAB") + "\n" else "")
            assertEquals("", relayFiles())
        } finally {
            runCatching { api.disable() }
            if (existed) ssh("cat > $CRONTAB <<'WRTC_EOF'\n${original}WRTC_EOF\n") else ssh("rm -f $CRONTAB")
            ssh(if (wasRunning) "/etc/init.d/cron restart" else "/etc/init.d/cron stop")
            run(admin + listOf("revoke", id))
        }
        assertFalse(ssh("test -f $CRONTAB && echo si || echo no") == "si" && !existed)
    }
}
