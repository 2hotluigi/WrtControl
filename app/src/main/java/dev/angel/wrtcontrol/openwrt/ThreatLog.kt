package dev.angel.wrtcontrol.openwrt

import dev.angel.wrtcontrol.ubus.UbusJson
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/*
 * Qué se bloqueó y qué se permite (ver Threats.kt). Los bloqueos salen del registro del router, donde
 * banIP apunta los de salida: "banIP/outbound/reject/hagezi.v4: IN=br-lan OUT=eth1 MAC=… SRC=… DST=…
 * PROTO=TCP SPT=… DPT=80". El registro está en memoria: se vacía al reiniciar y lo viejo se pierde.
 *
 * Permitir es añadir la dirección a `banip.allowlist` y recargar banIP. Mientras recarga sigue
 * bloqueando lo demás, y el permiso vale en cuanto lee la lista. Las líneas de la app llevan su marca;
 * las de otros (y las que escribe banIP) se conservan.
 */

internal const val BANIP_ALLOWLIST = "/etc/banip/banip.allowlist"

/** Lo que cuenta banIP de sí mismo desde 1.9 (25.12); su ACL deja leerlo. */
internal const val BANIP_RUNTIME = "/var/run/banIP/banIP.runtime.json"

/** Un aparato que quiso ir a una dirección peligrosa. */
data class ThreatBlock(
    /** null: entró por una interfaz sin MAC, como un teléfono conectado por WireGuard. */
    val mac: String?,
    val source: String,
    val destination: String,
    val list: ThreatList?,
    /** Puertos a los que iba. */
    val ports: Set<Int>,
    val times: Int,
    /** La última vez, en milisegundos UTC. */
    val last: Long,
)

/** Una dirección que se deja pasar aunque esté en las listas. [untilNight]: solo hasta la próxima madrugada. */
data class ThreatPermit(val address: String, val untilNight: Boolean)

/** [recorded] false: esta versión de banIP no apunta los bloqueos (24.10), así que [blocks] no dice nada. */
data class ThreatActivity(val recorded: Boolean, val blocks: List<ThreatBlock>, val permits: List<ThreatPermit>)

private val BLOCK = Regex("""banIP/outbound/[a-z]+/([A-Za-z0-9_-]+)\.v[46]: (.*)""")
private val FIELD = Regex("""\b([A-Z]+)=(\S*)""")

/** MAC=<destino><origen><tipo>: 6 bytes, 6 bytes y 2. */
private const val MAC_BYTES = 14
private const val SOURCE_START = 6
private const val SOURCE_END = 12

/** Los bloqueos de salida de [log], juntando los del mismo aparato al mismo sitio; primero el último. */
internal fun parseThreatBlocks(log: List<LogJson.Line>): List<ThreatBlock> =
    log.mapNotNull(::threatBlock).groupBy { (it.mac ?: it.source) to it.destination }.values
        .map { same ->
            same.maxBy { it.last }.copy(times = same.size, ports = same.flatMap { it.ports }.toSortedSet())
        }
        .sortedByDescending { it.last }

private fun threatBlock(line: LogJson.Line): ThreatBlock? = BLOCK.find(line.msg)?.let { match ->
    val fields = FIELD.findAll(match.groupValues[2]).associate { it.groupValues[1] to it.groupValues[2] }
    val source = fields["SRC"].orEmpty()
    val destination = fields["DST"].orEmpty()
    ThreatBlock(
        mac = fields["MAC"]?.split(':')?.takeIf { it.size == MAC_BYTES }
            ?.subList(SOURCE_START, SOURCE_END)?.joinToString(":")?.lowercase(),
        source, destination,
        list = ThreatList.entries.firstOrNull { match.groupValues[1] in it.names },
        ports = setOfNotNull(fields["DPT"]?.toIntOrNull()),
        times = 1,
        last = line.time,
    ).takeIf { isIpAddress(source) && isIpAddress(destination) }
}

/** Marcas de los permisos de la app en `banip.allowlist`. La tarea de la madrugada borra los de la segunda. */
private const val PERMIT_MARK = "# wrtc_permit"
internal const val PERMIT_NIGHT_MARK = "# wrtc_night"

private val PERMIT = Regex("""^(\S+)\s+($PERMIT_MARK|$PERMIT_NIGHT_MARK)\s*$""")

internal fun parsePermits(allowlist: String): List<ThreatPermit> = allowlist.lines().mapNotNull { line ->
    PERMIT.matchEntire(line)?.let { ThreatPermit(it.groupValues[1], untilNight = it.groupValues[2] == PERMIT_NIGHT_MARK) }
}

/** [allowlist] sin los permisos de la app que cumplen [drop] y con [add] al final; lo demás no se toca. */
internal fun withPermits(allowlist: String, add: ThreatPermit? = null, drop: (ThreatPermit) -> Boolean): String {
    val kept = allowlist.lines().dropLastWhile { it.isBlank() }.filter { line -> parsePermits(line).none(drop) }
    val added = add?.let { "${it.address} ${if (it.untilNight) PERMIT_NIGHT_MARK else PERMIT_MARK}" }
    return (kept + listOfNotNull(added)).joinToString("") { "$it\n" }
}

private val BLOCK_IPV4 = Regex("""(25[0-5]|2[0-4]\d|1?\d?\d)(\.(25[0-5]|2[0-4]\d|1?\d?\d)){3}""")
private val BLOCK_IPV6 = Regex("""(?=.*:.*:)[0-9A-Fa-f:]{2,39}""")

/** Una dirección suelta, sin nombres ni redes: lo único que se escribe en la lista de permitidas. */
internal fun isIpAddress(text: String): Boolean = BLOCK_IPV4.matches(text) || BLOCK_IPV6.matches(text)

/** Estados de banIP: cargando las listas y en marcha. Los demás (error, stopped, disabled) no cambian solos. */
internal const val BANIP_LOADING = "processing"
internal const val BANIP_ACTIVE = "active"

/** Cómo está banIP según [json], su fichero de estado; null si no lo dice (lo está escribiendo). */
internal fun threatsStatus(json: String): String? = try {
    ((UbusJson.parseToJsonElement(json) as? JsonObject)?.get("status") as? JsonPrimitive)?.contentOrNull
} catch (_: SerializationException) {
    null
}
