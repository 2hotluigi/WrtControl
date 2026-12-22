package dev.angel.wrtcontrol.openwrt

import dev.angel.wrtcontrol.R
import dev.angel.wrtcontrol.txt
import dev.angel.wrtcontrol.ubus.UbusCaller
import dev.angel.wrtcontrol.ubus.UbusException
import dev.angel.wrtcontrol.ubus.callAs
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** Valor de una opción UCI: `option` (un texto) o `list` (varios). */
sealed interface UciValue {
    data class Text(val value: String) : UciValue

    data class Items(val values: List<String>) : UciValue
}

/** Sección UCI sin los campos internos de rpcd (`.name`, `.type`, `.index`...). */
data class UciSection(val name: String, val type: String, val options: Map<String, UciValue>) {

    fun text(key: String): String? = when (val v = options[key]) {
        is UciValue.Text -> v.value
        is UciValue.Items -> v.values.firstOrNull()
        null -> null
    }

    /** Como hace fw4, un `option` con espacios también cuenta como lista. */
    fun items(key: String): List<String> = when (val v = options[key]) {
        is UciValue.Text -> v.value.split(' ', '\t').filter { it.isNotEmpty() }
        is UciValue.Items -> v.values
        null -> emptyList()
    }

    fun valuesJson(): JsonObject = buildJsonObject {
        for ((key, value) in options) {
            when (value) {
                is UciValue.Text -> put(key, value.value)
                is UciValue.Items -> putJsonArray(key) { value.values.forEach { add(it) } }
            }
        }
    }
}

/** Atajo para construir secciones: los `List<String>` se guardan como `list`; un [UciValue], tal cual. */
fun uciSection(name: String, type: String, vararg options: Pair<String, Any?>): UciSection =
    UciSection(
        name, type,
        options.mapNotNull { (key, value) ->
            when (value) {
                null -> null
                is UciValue -> key to value
                is String -> key to UciValue.Text(value)
                is List<*> -> key to UciValue.Items(value.map { it.toString() })
                else -> key to UciValue.Text(value.toString())
            }
        }.toMap(),
    )

/** Decodifica la respuesta de `uci get` sin sección: `{ "values": { nombre: { ".type": ..., opción: ... } } }`. */
fun parseUciSections(response: JsonObject): List<UciSection> {
    val values = response["values"] as? JsonObject ?: return emptyList()
    return values.mapNotNull { (name, element) ->
        val obj = element as? JsonObject ?: return@mapNotNull null
        val type = (obj[".type"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
        val index = (obj[".index"] as? JsonPrimitive)?.intOrNull ?: Int.MAX_VALUE
        val options = obj.filterKeys { !it.startsWith(".") }.mapValues { (_, v) ->
            when (v) {
                is JsonArray -> UciValue.Items(v.map { (it as JsonPrimitive).content })
                else -> UciValue.Text((v as JsonPrimitive).content)
            }
        }
        index to UciSection(name, type, options)
    }.sortedBy { it.first }.map { it.second }
}

// ---------- llamadas uci / file / luci ----------

suspend fun UbusCaller.uciSections(config: String, type: String? = null): List<UciSection> {
    val args = buildJsonObject {
        put("config", config)
        if (type != null) put("type", type)
    }
    return parseUciSections(callAs<JsonObject>("uci", "get", args))
}

suspend fun UbusCaller.uciAdd(config: String, section: UciSection) {
    call("uci", "add", buildJsonObject {
        put("config", config)
        put("type", section.type)
        put("name", section.name)
        put("values", section.valuesJson())
    })
}

suspend fun UbusCaller.uciDelete(config: String, section: String) {
    call("uci", "delete", buildJsonObject {
        put("config", config)
        put("section", section)
    })
}

/** Quita una opción de una sección (la sección se queda). */
suspend fun UbusCaller.uciDeleteOption(config: String, section: String, option: String) {
    call("uci", "delete", buildJsonObject {
        put("config", config)
        put("section", section)
        put("option", option)
    })
}

suspend fun UbusCaller.uciSet(config: String, section: String, values: Map<String, String>) {
    call("uci", "set", buildJsonObject {
        put("config", config)
        put("section", section)
        putJsonObject("values") { values.forEach { (k, v) -> put(k, v) } }
    })
}

/** Cambia una lista entera de una sección (`uci set` con un array la sustituye). */
suspend fun UbusCaller.uciSetList(config: String, section: String, option: String, values: List<String>) {
    call("uci", "set", buildJsonObject {
        put("config", config)
        put("section", section)
        putJsonObject("values") { putJsonArray(option) { values.forEach { add(it) } } }
    })
}

/** Aplica los cambios pendientes de la sesión. Con [rollback], el router los deshace solo si no se confirman a tiempo. */
suspend fun UbusCaller.uciApply(rollback: Boolean, timeoutSeconds: Int) {
    call("uci", "apply", buildJsonObject {
        put("rollback", rollback)
        put("timeout", timeoutSeconds)
    })
}

suspend fun UbusCaller.uciConfirm() {
    call("uci", "confirm")
}

suspend fun UbusCaller.uciRollback() {
    call("uci", "rollback")
}

/**
 * Escribe [data] en [path]. [mode] (p. ej. 0600): rpcd de 22.03 crea con 0666 si no se indica. Con
 * [base64], [data] va en base64 y rpcd escribe los bytes que codifica (para ficheros binarios).
 */
suspend fun UbusCaller.fileWrite(path: String, data: String, mode: Int? = null, base64: Boolean = false) {
    call("file", "write", buildJsonObject {
        put("path", path)
        put("data", data)
        if (mode != null) put("mode", mode)
        if (base64) put("base64", true)
    })
}

/** Códigos de estado de ubus: no existe, y sin permiso. */
internal const val UBUS_NOT_FOUND = 4
private const val UBUS_NO_DATA = 5
private const val UBUS_PERMISSION_DENIED = 6

/** El contenido de [path]: vacío si no existe o está vacío, null si el ACL no deja leerlo. */
suspend fun UbusCaller.fileRead(path: String): String? = try {
    (callAs<JsonObject>("file", "read", buildJsonObject { put("path", path) })["data"] as? JsonPrimitive)?.contentOrNull.orEmpty()
} catch (_: UbusException.AccessDenied) {
    null
} catch (e: UbusException.Status) {
    when {
        e.code == UBUS_NOT_FOUND -> "" // no existe
        e.code == UBUS_NO_DATA -> "" // vacío: así responde rpcd en 24.10
        e.code == UBUS_PERMISSION_DENIED -> null
        else -> throw e
    }
}

/** Nombres de los ficheros de [dir], o null si el ACL no deja listarlo. */
suspend fun UbusCaller.fileList(dir: String): List<String>? {
    val response = try {
        callAs<JsonObject>("file", "list", buildJsonObject { put("path", dir) })
    } catch (_: UbusException.AccessDenied) {
        return null
    } catch (e: UbusException.Status) {
        if (e.code == 6 || e.code == 4) return null // sin permiso o sin directorio
        throw e
    }
    return (response["entries"] as? JsonArray).orEmpty().mapNotNull {
        ((it as? JsonObject)?.get("name") as? JsonPrimitive)?.contentOrNull
    }
}

/** Interfaces lógicas (lan, guest...) → dispositivos de red que tienen ahora (br-lan, phy0-ap1...). */
suspend fun UbusCaller.networkDevices(): Map<String, List<String>> =
    callAs<InterfaceDump>("network.interface", "dump").interfaces.associate { i ->
        i.name to listOfNotNull(i.l3Device, i.device).filter { it.isNotBlank() }.distinct()
    }

/** Cambia la contraseña de un usuario del router (luci.setPassword, el mismo que usa LuCI). */
suspend fun UbusCaller.setPassword(username: String, password: String) {
    val result = callAs<JsonObject>("luci", "setPassword", buildJsonObject {
        put("username", username)
        put("password", password)
    })
    if ((result["result"] as? JsonPrimitive)?.contentOrNull == "false") {
        throw UbusException.Refused(txt(R.string.router_password_rejected))
    }
}

/**
 * Arranca, para, reinicia o habilita un servicio de /etc/init.d, como LuCI. Primero con
 * luci.setInitAction; desde 25.12.6 (y en snapshot) el ACL de LuCI ya no lo deja y LuCI usa
 * `rc init`, que da lo mismo y responde vacío.
 */
suspend fun UbusCaller.initAction(service: String, action: String) {
    val args = buildJsonObject {
        put("name", service)
        put("action", action)
    }
    val result = try {
        callAs<JsonObject>("luci", "setInitAction", args)
    } catch (_: UbusException.AccessDenied) {
        call("rc", "init", args)
        return
    }
    if ((result["result"] as? JsonPrimitive)?.contentOrNull == "false") {
        throw UbusException.Refused(
            txt(R.string.router_service_failed, service),
        )
    }
}

/** Protocolos que conoce netifd ahora mismo (dhcp, pppoe, wireguard...). Uno recién instalado no sale hasta reiniciar la red. */
suspend fun UbusCaller.protoHandlers(): Set<String> = callAs<JsonObject>("network", "get_proto_handlers").keys

suspend fun UbusCaller.fileRemove(path: String) {
    call("file", "remove", buildJsonObject { put("path", path) })
}

@Serializable
data class ExecResult(val code: Int = -1, val stdout: String = "", val stderr: String = "")

/** Solo funciona con los comandos exactos que permite el ACL (p. ej. el listado del firewall de LuCI). */
suspend fun UbusCaller.exec(command: String, params: List<String>): ExecResult =
    callAs("file", "exec", buildJsonObject {
        put("command", command)
        putJsonArray("params") { params.forEach { add(it) } }
    })

/** Hora local del router en segundos (lo que marca su reloj, como si fuera UTC). */
suspend fun UbusCaller.routerLocalTime(): Long = callAs<SystemInfo>("system", "info").localtime

/** Hora UTC del router (luci.getUnixtime), o null si el ACL no lo permite. */
suspend fun UbusCaller.routerUnixTime(): Long? = try {
    callAs<JsonObject>("luci", "getUnixtime")["result"]?.let { (it as? JsonPrimitive)?.longOrNull }
} catch (_: UbusException.AccessDenied) {
    null
}

/** Zonas horarias que conoce LuCI: nombre (p. ej. "America/Mexico_City") → cadena TZ ("CST6"). */
suspend fun UbusCaller.routerTimezones(): Map<String, String> =
    callAs<JsonObject>("luci", "getTimezones").mapNotNull { (zone, info) ->
        val tz = (info as? JsonObject)?.get("tzstring")?.let { (it as? JsonPrimitive)?.contentOrNull }
        tz?.let { zone to it }
    }.toMap()

/** Opciones de la primera sección `system` (hostname, zonename, timezone...). */
suspend fun UbusCaller.systemSection(): UciSection? = uciSections("system", "system").firstOrNull()

/** Instancias de un servicio de procd (nombre → en marcha), o null si el ACL no lo permite. */
suspend fun UbusCaller.serviceInstances(service: String): Map<String, Boolean>? {
    val response = try {
        callAs<JsonObject>("service", "list", buildJsonObject { put("name", service) })
    } catch (_: UbusException.AccessDenied) {
        return null
    }
    val instances = (response[service] as? JsonObject)?.get("instances") as? JsonObject ?: return emptyMap()
    return instances.mapValues { (_, v) -> ((v as? JsonObject)?.get("running") as? JsonPrimitive)?.content == "true" }
}

/**
 * ¿Está en marcha [service]? Con `service list` si se puede; si no (el ACL de LuCI de 24.10 no lo
 * deja), con `rc list`, que sí deja (lo usa la página de arranque de LuCI) aunque no distingue
 * instancias. null si no se puede saber de ninguna forma.
 */
suspend fun UbusCaller.serviceRunning(service: String): Boolean? =
    serviceInstances(service)?.values?.any { it } ?: rcRunning(service)

/** `rc list` de [service]: en marcha o no, o null si no se puede preguntar. */
private suspend fun UbusCaller.rcRunning(service: String): Boolean? {
    val response = try {
        callAs<JsonObject>("rc", "list", buildJsonObject { put("name", service) })
    } catch (_: UbusException.AccessDenied) {
        null
    } catch (_: UbusException.Status) {
        null // procd sin `rc` (versiones antiguas)
    }
    return response?.let { ((it[service] as? JsonObject)?.get("running") as? JsonPrimitive)?.content == "true" }
}

enum class Lookup { Resolved, NxDomain, Failed, Unavailable }

/** Respuesta de [resolve]: el resultado, las direcciones (tras seguir los CNAME) y los CNAME por el camino. */
data class Resolution(val status: Lookup, val addresses: List<String> = emptyList(), val cnames: List<String> = emptyList())

/**
 * Pregunta [domain] al DNS del router en [port] con el nslookup de BusyBox, el mismo que usa la
 * página de diagnóstico de LuCI (su ACL lo permite). [Lookup.Unavailable] si no hay permiso.
 */
suspend fun UbusCaller.lookup(domain: String, port: Int = 53): Lookup = resolve(domain, port).status

/**
 * Como [lookup], con las direcciones de la respuesta. [ipv6]: pregunta AAAA en vez de A. [server]:
 * a quién se pregunta (de serie, al dnsmasq del propio router).
 */
suspend fun UbusCaller.resolve(domain: String, port: Int = 53, ipv6: Boolean = false, server: String = "127.0.0.1"): Resolution {
    val type = if (ipv6) "-type=aaaa" else "-type=a"
    val result = try {
        exec("/usr/bin/nslookup", listOf(type, "-timeout=2", "-retry=1", "-port=$port", domain, server))
    } catch (_: UbusException.AccessDenied) {
        return Resolution(Lookup.Unavailable)
    } catch (e: UbusException.Status) {
        if (e.code == 6) return Resolution(Lookup.Unavailable)
        throw e
    }
    return parseNslookup(result.stdout + "\n" + result.stderr)
}

/**
 * Salida del nslookup de BusyBox: antes del primer "Name:" va la dirección del servidor; después,
 * una línea "Address: x" por cada dirección de la respuesta.
 */
internal fun parseNslookup(out: String): Resolution {
    if ("NXDOMAIN" in out) return Resolution(Lookup.NxDomain)
    val lines = out.lines()
    val first = lines.indexOfFirst { it.startsWith("Name:") }
    if (first < 0) return Resolution(Lookup.Failed)
    val addresses = lines.drop(first).filter { it.startsWith("Address:") }
        .map { it.removePrefix("Address:").trim().substringBefore(' ') }
        .filter { it.isNotEmpty() }
    val cnames = lines.mapNotNull { line -> line.substringAfter("canonical name =", "").trim().takeIf { it.isNotEmpty() } }
    return Resolution(Lookup.Resolved, addresses.distinct(), cnames.distinct())
}
