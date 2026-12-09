package dev.angel.wrtcontrol.openwrt

import dev.angel.wrtcontrol.ubus.UbusCaller
import dev.angel.wrtcontrol.ubus.UbusException
import dev.angel.wrtcontrol.ubus.UbusJson
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Flujos por dispositivo (ver Flows.kt). Las direcciones de fuera son las de documentación
 * (192.0.2.0/24, 198.51.100.0/24, 2001:db8::/32) y las MAC, de las de uso local: aquí no entra
 * nada de una casa de verdad.
 */
class FlowsTest {

    private val interfaces = listOf(
        NetInterface("lan", up = true, proto = "static", ipv4 = listOf(IpAddress("192.168.56.1", 24))),
        NetInterface("wan", up = true, proto = "dhcp", ipv4 = listOf(IpAddress("10.0.3.15", 24))),
    )

    private val tele = Device("02:00:00:00:00:11", "tele", listOf("192.168.56.120"), emptyList(), LeaseState.None)
    private val telefono = Device("02:00:00:00:00:22", "teléfono", listOf("192.168.56.121"), listOf("2001:db8:1::2"), LeaseState.None)
    private val devices = listOf(tele, telefono)
    private val router = routerAddresses(interfaces)

    private fun entry(
        src: String,
        dst: String,
        dport: Int = 443,
        sport: Int = 40001,
        bytes: Long = 1000,
        packets: Long = 10,
        layer4: String = "tcp",
    ) = ConntrackEntry(src = src, dst = dst, sport = sport, dport = dport, layer3 = "ipv4", layer4 = layer4, bytes = bytes, packets = packets)

    @Test
    fun `decodifica la respuesta de getConntrackList tal como la da el router`() {
        // Con los campos que la app no usa (timeout, mark, zone, use), que llegan como número o texto.
        val json = """
            {"result":[
              {"bytes":4096,"packets":12,"layer3":"ipv4","layer4":"tcp","timeout":117,
               "src":"192.168.56.120","dst":"192.0.2.10","sport":40001,"dport":443,
               "mark":"0","zone":"0","use":"2"},
              {"bytes":0,"packets":0,"layer3":"ipv6","layer4":"udp","timeout":30,
               "src":"2001:db8:1::2","dst":"2001:db8:2::9","sport":5353,"dport":53,
               "mark":"0","zone":"0","use":"2"}
            ]}
        """.trimIndent()
        val list = UbusJson.decodeFromString(ConntrackList.serializer(), json)
        assertEquals(2, list.result.size)
        assertEquals("192.0.2.10", list.result[0].dst)
        assertEquals(4096L, list.result[0].bytes)
        assertEquals("udp", list.result[1].layer4)
        assertEquals(53, list.result[1].dport)
    }

    @Test
    fun `suma los flujos a la misma direccion y puerto, y los cuenta`() {
        val flows = deviceFlows(
            listOf(
                entry("192.168.56.120", "192.0.2.10", bytes = 1000, packets = 10),
                entry("192.168.56.120", "192.0.2.10", sport = 40002, bytes = 500, packets = 5),
            ),
            devices,
            router,
        )
        assertEquals(1, flows.size)
        assertEquals(tele.mac, flows[0].mac)
        val target = flows[0].targets.single()
        assertEquals("192.0.2.10", target.address)
        assertEquals(443, target.port)
        assertEquals(1500L, target.totalBytes)
        assertEquals(15L, target.packets)
        assertEquals(2, target.flows)
    }

    @Test
    fun `un flujo que entra se le cuenta al aparato, con el puerto de quien llama`() {
        val flows = deviceFlows(listOf(entry("198.51.100.5", "192.168.56.121", sport = 8080, dport = 50000)), devices, router)
        assertEquals(telefono.mac, flows.single().mac)
        val target = flows.single().targets.single()
        assertEquals("198.51.100.5", target.address)
        assertEquals(8080, target.port)
    }

    @Test
    fun `no cuenta lo que no sale de casa`() {
        val flows = deviceFlows(
            listOf(
                // Entre dos aparatos de casa.
                entry("192.168.56.120", "192.168.56.121"),
                // Al propio router: el DNS de casa llenaría la lista y no es tráfico con fuera.
                entry("192.168.56.120", "192.168.56.1", dport = 53, layer4 = "udp"),
                // De un aparato que no se conoce: no se le puede atribuir a nadie.
                entry("192.168.56.200", "192.0.2.10"),
            ),
            devices,
            router,
        )
        assertTrue("no debería quedar nada: $flows", flows.isEmpty())
    }

    @Test
    fun `ordena por trafico y recorta a los destinos que se piden`() {
        val flows = deviceFlows(
            listOf(
                entry("192.168.56.120", "192.0.2.1", bytes = 100),
                entry("192.168.56.120", "192.0.2.2", bytes = 900),
                entry("192.168.56.120", "192.0.2.3", bytes = 500),
            ),
            devices,
            router,
            targetsPerDevice = 2,
        )
        assertEquals(listOf("192.0.2.2", "192.0.2.3"), flows.single().targets.map { it.address })
        assertEquals(1400L, flows.single().totalBytes)
    }

    @Test
    fun `el aparato que mas gasta va primero`() {
        val flows = deviceFlows(
            listOf(
                entry("192.168.56.120", "192.0.2.1", bytes = 100),
                entry("192.168.56.121", "192.0.2.2", bytes = 900),
            ),
            devices,
            router,
        )
        assertEquals(listOf(telefono.mac, tele.mac), flows.map { it.mac })
    }

    @Test
    fun `sin protocolo lo deja en unknown`() {
        val flows = deviceFlows(listOf(entry("192.168.56.120", "192.0.2.10", layer4 = "")), devices, router)
        assertEquals("unknown", flows.single().targets.single().protocol)
    }

    @Test
    fun `si el router no deja leer los flujos lo dice, no devuelve una lista vacia`() = runTest {
        val denied = Fake { target, _ ->
            if (target == "luci.getConntrackList") throw UbusException.AccessDenied(target) else null
        }
        assertEquals(FlowReading.NotAllowed, FlowsApi(denied).read(devices, interfaces))

        // Un router viejo sin el método responde con un código de error: tampoco es que no haya nada.
        val old = Fake { target, _ -> if (target == "luci.getConntrackList") throw UbusException.Status(1, target) else null }
        assertEquals(FlowReading.NotAllowed, FlowsApi(old).read(devices, interfaces))
    }

    @Test
    fun `pone el nombre que sabe el DNS del router y deja sin nombre lo que no sabe`() = runTest {
        val conntrack = """
            {"result":[
              {"bytes":4096,"packets":12,"layer3":"ipv4","layer4":"tcp","timeout":117,
               "src":"192.168.56.120","dst":"192.0.2.10","sport":40001,"dport":443},
              {"bytes":2048,"packets":6,"layer3":"ipv4","layer4":"tcp","timeout":117,
               "src":"192.168.56.120","dst":"198.51.100.5","sport":40002,"dport":443}
            ]}
        """.trimIndent()
        // rrdns devuelve la propia dirección cuando no hay nombre inverso: eso no dice nada.
        val names = """{"192.0.2.10":"servidor.example","198.51.100.5":"198.51.100.5"}"""
        val fake = Fake { target, _ ->
            when (target) {
                "luci.getConntrackList" -> UbusJson.parseToJsonElement(conntrack)
                "network.rrdns.lookup" -> UbusJson.parseToJsonElement(names)
                else -> null
            }
        }
        val reading = FlowsApi(fake).read(devices, interfaces) as FlowReading.Ready
        val targets = reading.devices.single().targets
        assertEquals("servidor.example", targets.first { it.address == "192.0.2.10" }.name)
        assertNull(targets.first { it.address == "198.51.100.5" }.name)
        // Pregunta por las dos direcciones de una vez, no una llamada por cada una.
        assertEquals(1, fake.calls.count { it == "network.rrdns.lookup" })
    }

    @Test
    fun `dice si la descarga de flujos va por hardware`() = runTest {
        val conntrack = """{"result":[]}"""
        fun firewall(vararg options: Pair<String, String>): Fake = Fake { target, _ ->
            when (target) {
                "luci.getConntrackList" -> UbusJson.parseToJsonElement(conntrack)
                "uci.get" -> UbusJson.parseToJsonElement(
                    options.joinToString(",", """{"values":{"cfg01":{".type":"defaults",".name":"cfg01",""", "}}}") { (k, v) -> "\"$k\":\"$v\"" },
                )
                else -> null
            }
        }
        suspend fun offload(fake: Fake) = (FlowsApi(fake).read(devices, interfaces) as FlowReading.Ready).hardwareOffload

        assertTrue(offload(firewall("flow_offloading" to "1", "flow_offloading_hw" to "1")))
        assertFalse("por software sí cuenta", offload(firewall("flow_offloading" to "1")))
        assertFalse("sin la de software, la de hardware no hace nada", offload(firewall("flow_offloading_hw" to "1")))
        assertFalse(offload(firewall("input" to "REJECT")))
        val denied = Fake { target, _ ->
            when (target) {
                "luci.getConntrackList" -> UbusJson.parseToJsonElement(conntrack)
                else -> throw UbusException.AccessDenied(target)
            }
        }
        assertFalse("si no deja leer el cortafuegos, no se avisa", offload(denied))
    }

    @Test
    fun `si no se pueden preguntar los nombres, la lista sigue valiendo`() = runTest {
        val conntrack = """
            {"result":[{"bytes":4096,"packets":12,"layer3":"ipv4","layer4":"tcp",
             "src":"192.168.56.120","dst":"192.0.2.10","sport":40001,"dport":443}]}
        """.trimIndent()
        val fake = Fake { target, _ ->
            when (target) {
                "luci.getConntrackList" -> UbusJson.parseToJsonElement(conntrack)
                else -> throw UbusException.AccessDenied(target)
            }
        }
        val reading = FlowsApi(fake).read(devices, interfaces) as FlowReading.Ready
        val target = reading.devices.single().targets.single()
        assertEquals("192.0.2.10", target.address)
        assertNull(target.name)
    }

    @Test
    fun `la casa junta el mismo destino de varios aparatos y dice cuantos son`() {
        val flows = deviceFlows(
            listOf(
                entry("192.168.56.120", "192.0.2.10", bytes = 1000, packets = 10),
                entry("192.168.56.121", "192.0.2.10", sport = 40002, bytes = 500, packets = 5),
            ),
            devices,
            router,
        )
        val target = houseTargets(flows).single()
        assertEquals("192.0.2.10", target.address)
        assertEquals(1500L, target.totalBytes)
        assertEquals(2, target.flows)
        assertEquals(2, target.devices)
    }

    @Test
    fun `la casa separa el mismo destino en puertos distintos`() {
        val flows = deviceFlows(
            listOf(
                entry("192.168.56.120", "192.0.2.10", dport = 443),
                entry("192.168.56.120", "192.0.2.10", dport = 853, sport = 40002),
            ),
            devices,
            router,
        )
        assertEquals(listOf(443, 853), houseTargets(flows).map { it.port }.sorted())
    }

    @Test
    fun `la casa ordena por trafico, recorta y conserva el nombre que alguien sepa`() {
        val targets = listOf(
            DeviceFlows(tele.mac, listOf(FlowTarget("192.0.2.1", 443, "tcp", 100, 1, 1))),
            DeviceFlows(
                telefono.mac,
                listOf(
                    FlowTarget("192.0.2.2", 443, "tcp", 900, 9, 1, name = "servidor.example"),
                    FlowTarget("192.0.2.1", 443, "tcp", 50, 1, 1),
                ),
            ),
        )
        val house = houseTargets(targets, atMost = 1)
        assertEquals("192.0.2.2", house.single().address)
        assertEquals("servidor.example", house.single().name)
        // Sin recortar, el otro destino junta lo de los dos aparatos.
        assertEquals(150L, houseTargets(targets).first { it.address == "192.0.2.1" }.totalBytes)
    }

    /** Un router que apunta lo que se le pide y contesta con [reply]. */
    private class Fake(private val reply: (String, JsonObject) -> JsonElement?) : UbusCaller {
        val calls = mutableListOf<String>()

        override suspend fun call(target: String, method: String, args: JsonObject): JsonElement? {
            calls += "$target.$method"
            return reply("$target.$method", args)
        }
    }
}
