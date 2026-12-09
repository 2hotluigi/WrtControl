package dev.angel.wrtcontrol.openwrt

import dev.angel.wrtcontrol.ubus.UbusCaller
import dev.angel.wrtcontrol.ubus.UbusException
import dev.angel.wrtcontrol.ubus.callAs
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/** Como mucho, a cuántas direcciones se les pregunta el nombre de una vez: las de más tráfico. */
private const val NAMES_AT_MOST = 30

/** Lo que se espera al DNS del router por esos nombres, en milisegundos. */
private const val RRDNS_TIMEOUT_MS = 2000

/** Con quién habla cada aparato de casa ahora mismo (ver Flows.kt). Solo lee: no toca el router. */
class FlowsApi internal constructor(private val ubus: UbusCaller) {

    /**
     * Los flujos vivos agrupados por aparato y destino. [devices] e [interfaces], que ya se han
     * leído, dicen de quién es cada dirección y cuáles son del propio router.
     *
     * Si el router no los deja leer, [FlowReading.NotAllowed]: no es lo mismo que no haya nadie
     * hablando con fuera. Los nombres van a mayores, y sin ellos la lista sigue valiendo.
     */
    suspend fun read(devices: List<Device>, interfaces: List<NetInterface>): FlowReading {
        val list = optional { ubus.callAs<ConntrackList>("luci", "getConntrackList") } ?: return FlowReading.NotAllowed
        val flows = ubus.withNames(deviceFlows(list.result, devices, routerAddresses(interfaces)))
        return FlowReading.Ready(flows, hardwareOffload = ubus.hardwareOffload())
    }
}

/** Si el cortafuegos tiene la descarga de flujos por hardware (que solo vale con la de software puesta). */
internal suspend fun UbusCaller.hardwareOffload(): Boolean {
    val defaults = optional { uciSections("firewall", "defaults") }.orEmpty()
    return defaults.any { it.text("flow_offloading") == "1" && it.text("flow_offloading_hw") == "1" }
}

/** Les pone a las direcciones de más tráfico el nombre que sepa el DNS del router. */
private suspend fun UbusCaller.withNames(flows: List<DeviceFlows>): List<DeviceFlows> {
    val addresses = flows.flatMap { it.targets }
        .sortedByDescending { it.totalBytes }
        .map { it.address }
        .distinct()
        .take(NAMES_AT_MOST)
    val names = if (addresses.isEmpty()) emptyMap() else reverseNames(addresses)
    if (names.isEmpty()) return flows
    return flows.map { device -> device.copy(targets = device.targets.map { it.copy(name = names[it.address]) }) }
}

/**
 * `network.rrdns lookup`: el nombre al revés de cada dirección, lo que el DNS del router sepa. En
 * las redes de distribución no dice gran cosa; con un servidor propio o un servicio conocido, sí.
 * Vacío si no se puede preguntar.
 */
private suspend fun UbusCaller.reverseNames(addresses: List<String>): Map<String, String> = optional {
    callAs<JsonObject>(
        "network.rrdns",
        "lookup",
        buildJsonObject {
            putJsonArray("addrs") { addresses.forEach { add(it) } }
            put("timeout", RRDNS_TIMEOUT_MS)
        },
    ).mapNotNull { (address, value) ->
        val name = (value as? JsonPrimitive)?.contentOrNull?.trim()
        // Cuando no hay nombre inverso devuelve la propia dirección, que no dice nada nuevo.
        if (name.isNullOrEmpty() || name == address) null else address to name
    }.toMap()
}.orEmpty()

/** Lo que el router puede no tener o no dejar ver: null en vez de error. Si no se llega a él, sí falla. */
private suspend fun <T> optional(block: suspend () -> T): T? = try {
    block()
} catch (_: UbusException.AccessDenied) {
    null
} catch (_: UbusException.Status) {
    null
} catch (_: UbusException.Protocol) {
    null
}
