package dev.angel.wrtcontrol.addons

import dev.angel.wrtcontrol.R
import dev.angel.wrtcontrol.UserFacingException
import dev.angel.wrtcontrol.openwrt.CRONTAB
import dev.angel.wrtcontrol.openwrt.UciSection
import dev.angel.wrtcontrol.openwrt.UciValue
import dev.angel.wrtcontrol.openwrt.withWifiSchedule
import dev.angel.wrtcontrol.parental.Schedule
import dev.angel.wrtcontrol.txt
import dev.angel.wrtcontrol.ubus.UbusCaller
import dev.angel.wrtcontrol.ubus.UbusException
import dev.angel.wrtcontrol.ubus.UbusJson
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.nio.ByteBuffer
import java.security.KeyPairGenerator
import java.time.DayOfWeek
import java.time.LocalTime
import java.util.Base64

class RelayTest {

    private val hostKey = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIP1DkTWzz3oEXrbtv7fT4RdAxKTowYhJ0sklsu39ngU6"
    private val endpoint = RelayEndpoint("relay.example.org", 443, hostKey)

    /** Una llave de verdad de la JVM: semilla y pública salen del final de sus codificaciones. */
    private fun routerKey(): RelayRouterKey {
        val pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val seed = pair.private.encoded.takeLast(32).toByteArray()
        val pub = pair.public.encoded.takeLast(32).toByteArray()
        return RelayRouterKey(seed, pub)
    }

    @Test
    fun `la llave del router en formato de Dropbear y en el de authorized_keys`() {
        val seed = ByteArray(32) { it.toByte() }
        val pub = ByteArray(32) { (100 + it).toByte() }
        val key = RelayRouterKey(seed, pub)
        val db = ByteBuffer.wrap(key.dropbear())
        assertEquals(11, db.int)
        assertEquals("ssh-ed25519", String(ByteArray(11).also { db.get(it) }))
        assertEquals(64, db.int)
        assertArrayEquals(seed + pub, ByteArray(64).also { db.get(it) })
        assertFalse(db.hasRemaining())
        assertArrayEquals(pub, ed25519Key(key.authorizedKey))
        assertTrue(key.authorizedKey.startsWith("ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAI"))
    }

    @Test
    fun `solo se aceptan datos que se pueden escribir en el script sin peligro`() {
        assertTrue(endpoint.isValid)
        assertTrue(endpoint.copy(host = "203.0.113.7", port = 2443).isValid)
        val bad = listOf(
            endpoint.copy(host = "relay.example.org;reboot"),
            endpoint.copy(host = "relay'.example.org"),
            endpoint.copy(host = "relay..example.org"),
            endpoint.copy(host = "-oProxyCommand=x"),
            endpoint.copy(host = "2001:db8::1"),
            endpoint.copy(host = ""),
            endpoint.copy(port = 0),
            endpoint.copy(port = 70000),
            endpoint.copy(hostKey = "ssh-rsa AAAAB3NzaC1yc2EAAAADAQABAAAAgQC7"),
            endpoint.copy(hostKey = "$hostKey' ; reboot ; '"),
            endpoint.copy(hostKey = "ssh-ed25519 AAAA"),
        )
        bad.forEach { assertFalse(it.toString(), it.isValid) }
    }

    @Test
    fun `el script lleva los datos, saltos de linea de Unix y nada sin rellenar`() {
        val script = relayScript(endpoint, "127.0.0.1:443")
        assertFalse(script.contains('\r'))
        assertFalse(script.contains('@'.toString() + "HOST"))
        assertFalse(Regex("@[A-Z]+@").containsMatchIn(script))
        assertTrue(script.contains("H='relay.example.org'"))
        assertTrue(script.contains("P='443'"))
        assertTrue(script.contains("HOSTKEY='$hostKey'"))
        assertTrue(script.contains("-R 443:127.0.0.1:443"))
        assertTrue(script.contains("-i \"\$K\""))
        assertTrue(script.startsWith("#!/bin/sh\n"))
        // Por IPv4 si el relay la tiene (ver el script), y a esa dirección conecta dbclient.
        assertTrue(script.contains("nslookup -type=a \"\$H\""))
        assertTrue(script.contains("\"router@\$T/\$P\""))
    }

    private fun uhttpd(vararg https: String) =
        listOf(UciSection("main", "uhttpd", mapOf("listen_https" to UciValue.Items(https.toList()))))

    @Test
    fun `el tunel apunta a la web HTTPS del router segun uhttpd`() {
        assertEquals("127.0.0.1:443", relayTarget(uhttpd("0.0.0.0:443", "[::]:443")))
        assertEquals("127.0.0.1:8443", relayTarget(uhttpd("[::]:8443", "0.0.0.0:8443")))
        assertEquals("127.0.0.1:443", relayTarget(uhttpd("443")))
        assertEquals("192.168.1.1:443", relayTarget(uhttpd("192.168.1.1:443")))
        assertNull("sin HTTPS", relayTarget(listOf(UciSection("main", "uhttpd", emptyMap()))))
        assertNull("solo IPv6", relayTarget(uhttpd("[::]:443")))
    }

    @Test
    fun `el bloque del crontab respeta lo demas, tambien el horario del Wi-Fi`() {
        val foreign = "17 4 * * * true # de otro\n"
        val wifi = withWifiSchedule(foreign, listOf(Schedule("0", setOf(DayOfWeek.SUNDAY), LocalTime.of(3, 0), LocalTime.of(3, 5))))
        val with = withRelay(wifi, endpoint)
        assertTrue(with.startsWith(wifi))
        assertTrue(with.endsWith("$RELAY_END\n"))
        assertEquals(RelayTarget("relay.example.org", 443), parseRelay(with))
        // Cambiar de relay sustituye el bloque; quitarlo deja lo de antes, byte a byte.
        val other = withRelay(with, endpoint.copy(host = "otro.example.org", port = 2443))
        assertEquals(1, Regex(Regex.escape(RELAY_BEGIN)).findAll(other).count())
        assertEquals(RelayTarget("otro.example.org", 2443), parseRelay(other))
        assertEquals(wifi, withRelay(other, null))
        // El horario del Wi-Fi se puede quitar sin tocar el bloque del relay.
        assertEquals(withRelay(foreign, endpoint), withWifiSchedule(with, emptyList()))
        assertEquals("", withRelay(withRelay("", endpoint), null))
        assertNull(parseRelay(foreign))
    }

    @Test
    fun `el registro dice si se abrio y, si no, por que`() {
        // Lo que escribe dbclient 2025.89 en cada caso (visto en la VM).
        val ok = "dbclient[31161]: Authentication succeeded."
        val mismatch = "dbclient[30387]: Connection to router@203.0.113.7:2443 exited:   ssh-ed25519 host key mismatch for 203.0.113.7 ! Fingerprint is SHA256:x"
        val rejected = "dbclient[30388]: Connection to router@203.0.113.7:2443 exited: No auth methods could be used."
        val refused = "dbclient[30390]: Connection to router@203.0.113.7:2444 exited: Connect failed: Connection refused"
        val noName = "dbclient[30396]: Connection to router@no-existe.invalid:2443 exited: Connect failed: Error resolving 'no-existe.invalid' port '2443'. Name does not resolve"
        assertEquals(RelayLog.Connected, relayLog(listOf("dropbear[1]: algo", ok)))
        assertEquals(RelayLog.Failed(RelayFailure.HostKey), relayLog(listOf(mismatch)))
        assertEquals(RelayLog.Failed(RelayFailure.Rejected), relayLog(listOf(rejected)))
        assertEquals(RelayLog.Failed(RelayFailure.Unreachable), relayLog(listOf(refused)))
        assertEquals(RelayLog.Failed(RelayFailure.NoName), relayLog(listOf(noName)))
        assertEquals("manda la última", RelayLog.Connected, relayLog(listOf(refused, ok)))
        assertNull(relayLog(listOf("kernel: nada que ver")))
    }

    @Test
    fun `solo cuenta como tunel el dbclient con la llave de la app`() {
        val procs = listOf(
            "100" to "ash -c dbclient -i $RELAY_KEY x@h", // la orden de cron, no el túnel
            "101" to "dbclient -f -N -T -K 30 -i $RELAY_KEY -R 443:127.0.0.1:443 router@relay.example.org/443",
            "102" to "dbclient -i /root/.ssh/otra router@h", // de otro
            "103" to "sh $RELAY_SCRIPT",
        )
        assertEquals(listOf("101"), relayTunnels(procs))
    }

    // ---------- RelayApi contra un router simulado ----------

    /** Un router con lo justo: ficheros, cron, registro y procesos. Al reiniciar cron "lanza" el script. */
    private class FakeRouter(
        var crontab: String?,
        /** Como en 24.10: el ACL no deja `log read` y el registro sale de syslog-wrapper. */
        private val logReadDenied: Boolean = false,
        private val onCron: FakeRouter.() -> Unit,
    ) : UbusCaller {
        val files = mutableMapOf<String, ByteArray>()
        val log = mutableListOf<String>()
        val procs = mutableMapOf<String, String>()
        var cronRunning = false
        private var clock = 1_000L
        private var pid = 500

        fun start(command: String) {
            procs["${pid++}"] = command
        }

        fun log(msg: String) {
            log += msg
        }

        private fun data(text: String) = buildJsonObject { put("data", text) }

        override suspend fun call(target: String, method: String, args: JsonObject): JsonElement? = when (target) {
            "file" -> file(method, args)
            "rc", "service" -> cron("$target.$method", args)
            else -> other("$target.$method")
        }

        private fun notFound(): Nothing = throw UbusException.Status(4, "file")

        private fun denied(): Nothing = throw UbusException.Status(6, "file")

        private fun file(method: String, args: JsonObject): JsonElement? {
            val path = args["path"]?.jsonPrimitive?.content
            return when (method) {
                "read" -> if (path == CRONTAB) crontab?.let(::data) ?: notFound() else denied()
                "list" -> buildJsonObject { putJsonArray("entries") { if (crontab != null) add(buildJsonObject { put("name", "root") }) } }
                "write" -> {
                    val text = args["data"]!!.jsonPrimitive.content
                    val bytes = if (args["base64"] != null) Base64.getDecoder().decode(text) else text.toByteArray()
                    if (path == CRONTAB) crontab = String(bytes) else files[path!!] = bytes
                    null
                }
                "remove" -> {
                    if (path == CRONTAB) crontab = null else files.remove(path) ?: notFound()
                    null
                }
                else -> exec(args["command"]!!.jsonPrimitive.content, args["params"]!!.jsonArray.map { it.jsonPrimitive.content })
            }
        }

        private fun exec(command: String, params: List<String>): JsonElement = when (command) {
            SYSLOG_WRAPPER -> buildJsonObject {
                put("code", 0)
                put("stdout", log.joinToString("") { "Mon Nov 30 22:48:${"%02d".format(clock++ % 60)} 2026 authpriv.info $it\n" })
            }
            else -> {
                procs.remove(params[0]) // /bin/kill PID
                buildJsonObject { put("code", 0) }
            }
        }

        private fun cron(call: String, args: JsonObject): JsonElement? {
            if (call == "service.list") {
                return buildJsonObject { putJsonObject("cron") { putJsonObject("instances") { putJsonObject("i") { put("running", cronRunning) } } } }
            }
            when (args["action"]!!.jsonPrimitive.content) {
                "restart" -> {
                    cronRunning = true
                    if (crontab.orEmpty().contains(RELAY_CRON_LINE)) onCron()
                }
                "stop" -> cronRunning = false
            }
            return null
        }

        private fun other(call: String): JsonElement? = when (call) {
            "uci.get" -> UbusJson.parseToJsonElement("""{"values":{"main":{".type":"uhttpd","listen_https":["0.0.0.0:443","[::]:443"]}}}""")
            "luci.setInitAction" -> throw UbusException.AccessDenied(call)
            "log.read" -> if (logReadDenied) throw UbusException.AccessDenied(call) else buildJsonObject {
                putJsonArray("log") { log.forEach { m -> add(buildJsonObject { put("msg", m); put("time", clock++) }) } }
            }
            "luci.getProcessList" -> buildJsonObject {
                put("result", buildJsonArray { procs.forEach { (p, c) -> add(buildJsonObject { put("PID", p); put("COMMAND", c) }) } })
            }
            else -> error("llamada inesperada: $call")
        }
    }

    private val tunnel = "dbclient -f -N -T -K 30 -i $RELAY_KEY -R 443:127.0.0.1:443 router@relay.example.org/443"

    @Test
    fun `activar escribe llave, script y crontab, espera al tunel y quitarlo lo deja como estaba`() = runTest {
        val before = "17 4 * * * true # de otro\n"
        val router = FakeRouter(before) {
            log("dbclient[600]: Authentication succeeded.")
            start(tunnel)
        }
        val api = RelayApi(router, waitMs = 10_000, pollMs = 10)
        val key = routerKey()
        api.enable(endpoint, key)

        assertArrayEquals(key.dropbear(), router.files[RELAY_KEY])
        assertEquals(relayScript(endpoint, "127.0.0.1:443"), String(router.files[RELAY_SCRIPT]!!))
        assertEquals(withRelay(before, endpoint), router.crontab)
        assertEquals(RelayState(RelayTarget("relay.example.org", 443), true), api.read())

        api.disable()
        assertEquals(before, router.crontab)
        assertTrue("sin llave ni script", router.files.isEmpty())
        assertTrue("el túnel se cerró", router.procs.isEmpty())
        assertTrue("cron sigue, hay otra tarea", router.cronRunning)
        assertEquals(RelayState(null, false), api.read())
    }

    @Test
    fun `si el relay no es el esperado, explica por que y no deja nada`() = runTest {
        val router = FakeRouter(null) {
            log("dbclient[600]: Connection to router@relay.example.org:443 exited:   ssh-ed25519 host key mismatch for relay.example.org !")
        }
        val api = RelayApi(router, waitMs = 10_000, pollMs = 10)
        try {
            api.enable(endpoint, routerKey())
            fail("tenía que fallar")
        } catch (e: UserFacingException) {
            assertEquals(txt(R.string.relay_error_host_key), e.text)
        }
        assertNull("no había crontab y no lo hay", router.crontab)
        assertTrue(router.files.isEmpty())
        assertFalse("cron parado, como estaba", router.cronRunning)
    }

    @Test
    fun `en 24 punto 10 el registro se lee con syslog-wrapper`() = runTest {
        val router = FakeRouter("", logReadDenied = true) {
            log("dbclient[600]: Authentication succeeded.")
            start(tunnel)
        }
        RelayApi(router, waitMs = 10_000, pollMs = 10).enable(endpoint, routerKey())
        assertEquals(RelayTarget("relay.example.org", 443), parseRelay(router.crontab.orEmpty()))
    }

    @Test
    fun `las lineas de logread se entienden como las de log read`() {
        val text = "Mon Nov 30 22:48:03 2026 authpriv.info dbclient[3565]: Connection to x@127.0.0.1:1 exited: Connect failed\n" +
            "Tue Dec  1 00:00:00 2026 cron.err crond[1]: USER root pid 2 cmd sh /etc/luci-uploads/wrtc-relay.sh\n" +
            "basura sin fecha\n"
        val lines = parseSyslog(text)
        assertEquals(2, lines.size)
        assertEquals("dbclient[3565]: Connection to x@127.0.0.1:1 exited: Connect failed", lines[0].msg)
        assertTrue("en orden de tiempo", lines[1].time > lines[0].time)
        assertEquals(RelayLog.Failed(RelayFailure.Unreachable), relayLog(lines.map { it.msg }))
    }

    @Test
    fun `si cron no lo lanza a tiempo, lo deshace`() = runTest {
        val before = "17 4 * * * true\n"
        val router = FakeRouter(before) {}
        try {
            RelayApi(router, waitMs = 200, pollMs = 10).enable(endpoint, routerKey())
            fail("tenía que fallar")
        } catch (e: UserFacingException) {
            assertEquals(txt(R.string.relay_error_timeout), e.text)
        }
        assertEquals(before, router.crontab)
        assertTrue(router.files.isEmpty())
    }

    @Test
    fun `con datos raros no toca nada`() = runTest {
        val router = FakeRouter("") { error("no debería llegar a cron") }
        try {
            RelayApi(router).enable(endpoint.copy(host = "a;b"), routerKey())
            fail("tenía que fallar")
        } catch (e: UserFacingException) {
            assertEquals(txt(R.string.relay_error_invalid), e.text)
        }
        assertEquals("", router.crontab)
    }
}
