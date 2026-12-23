package dev.angel.wrtcontrol.openwrt

import dev.angel.wrtcontrol.ubus.UbusException
import dev.angel.wrtcontrol.ubus.UbusJson
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

/** Las reglas de banIP en `nft --terse --json list ruleset`; null si no está en marcha. */
internal fun parseThreatCounters(json: String): ThreatCounters? {
    val items = (UbusJson.parseToJsonElement(json) as? JsonObject)?.get("nftables") as? JsonArray
        ?: throw UbusException.Protocol("El listado del firewall no tiene el formato esperado")
    val objects = items.filterIsInstance<JsonObject>()
    val table = objects.mapNotNull { it["table"] as? JsonObject }.any { it.str("family") == "inet" && it.str("name") == BANIP_TABLE }
    if (!table) return null
    val rules = objects.mapNotNull { it["rule"] as? JsonObject }.filter { it.str("table") == BANIP_TABLE }
        .mapNotNull(::threatRule).filter { it.list != "allowlist" }
    return ThreatCounters(
        lists = rules.map { it.list }.filter { it != "blocklist" }.toSet(),
        outgoing = rules.filter { it.chain == "_outbound" }.sumOf { it.packets },
        incoming = rules.filter { it.chain == "_inbound" }.sumOf { it.packets },
    )
}

/** Una regla que compara con una lista: cuál, en qué cadena y cuántos paquetes ha cogido. */
private class ThreatRule(val list: String, val chain: String?, val packets: Long)

private fun threatRule(rule: JsonObject): ThreatRule? {
    val expr = (rule["expr"] as? JsonArray).orEmpty()
    val set = expr.firstNotNullOfOrNull(::matchedSet) ?: return null
    val packets = expr.sumOf { ((it as? JsonObject)?.get("counter") as? JsonObject)?.get("packets").number() }
    return ThreatRule(set.substringBefore('.'), rule.str("chain"), packets)
}

private const val BANIP_TABLE = "banIP"

/** El conjunto con el que compara una condición (`@hagezi.v4` → "hagezi.v4"), o null. */
private fun matchedSet(expr: JsonElement): String? =
    ((expr as? JsonObject)?.get("match") as? JsonObject)?.str("right")?.takeIf { it.startsWith("@") }?.drop(1)

private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

private fun JsonElement?.number(): Long = (this as? JsonPrimitive)?.longOrNull ?: 0L
