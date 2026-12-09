package dev.angel.wrtcontrol.openwrt

import dev.angel.wrtcontrol.R
import dev.angel.wrtcontrol.UserFacingException
import dev.angel.wrtcontrol.txt
import dev.angel.wrtcontrol.ubus.UbusCaller
import dev.angel.wrtcontrol.ubus.UbusClient
import dev.angel.wrtcontrol.ubus.UbusException
import dev.angel.wrtcontrol.ubus.callAs
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/*
 * Encender un equipo de casa con Wake-on-LAN, como la página de LuCI (luci-app-wol, unos 20 KB con
 * etherwake). El router manda el "paquete mágico" por la red de casa con
 * `etherwake -i <puente> <MAC>`. Lo deja su ACL, de dos formas:
 *
 * - 25.12: el objeto `luci.wol` (`exec` con `name` = /usr/bin/etherwake y sus argumentos).
 * - 24.10: `file exec` de /usr/bin/etherwake.
 *
 * Que el equipo despierte depende de él: Wake-on-LAN activado en su BIOS o en su tarjeta de red, y
 * casi siempre conectado por cable.
 */

/** Lo que se instala: trae etherwake y el permiso de LuCI para usarlo. */
const val WOL_PACKAGE = "luci-app-wol"

internal const val ETHERWAKE = "/usr/bin/etherwake"

private val WOL_MAC = Regex("^[0-9A-Fa-f]{2}(:[0-9A-Fa-f]{2}){5}$")
private val NET_DEVICE = Regex("^[A-Za-z0-9._@-]{1,15}$")

/** Si se pueden encender equipos desde el router: listo, se puede instalar, o no (sin gestor de paquetes). */
enum class WakeSupport { Ready, Installable, Unavailable }

/** Lo que dice el listado de paquetes. Sin listado (o sin poder leerlo) no se ofrece nada. */
fun wakeSupport(packages: InstalledPackages?): WakeSupport = when {
    packages == null || !packages.readable -> WakeSupport.Unavailable
    WOL_PACKAGE in packages && "etherwake" in packages -> WakeSupport.Ready
    packages.tool != null -> WakeSupport.Installable
    else -> WakeSupport.Unavailable
}

class WakeApi(private val ubus: UbusClient, private val writeLock: Mutex = Mutex()) {

    /**
     * Manda el paquete mágico a [mac] por la red de casa ([interfaces] y [layout], ya leídos). No
     * cambia nada en el router: no va con reversión.
     */
    suspend fun wake(mac: String, interfaces: List<NetInterface>, layout: HomeLayout) {
        val device = interfaces.firstOrNull { it.name == layout.main }?.let { it.l3Device ?: it.device }
        if (!WOL_MAC.matches(mac) || device == null || !NET_DEVICE.matches(device)) {
            throw UserFacingException(txt(R.string.wake_error_failed))
        }
        val code = ubus.etherwake(listOf("-i", device, mac.uppercase()))
        if (code != 0) throw UserFacingException(txt(R.string.wake_error_failed))
    }

    /** Instala luci-app-wol (con etherwake). */
    suspend fun install() = writeLock.withLock {
        val tool = ubus.installedPackages()?.tool ?: throw UserFacingException(txt(R.string.wake_error_cannot_install))
        ubus.installPackages(tool, listOf(WOL_PACKAGE))
    }
}

/** etherwake con [args]: por `luci.wol` (25.12) o, si no está, por `file exec` (24.10). Su código de salida. */
private suspend fun UbusCaller.etherwake(args: List<String>): Int {
    val viaLuci = try {
        callAs<JsonObject>(
            "luci.wol",
            "exec",
            buildJsonObject {
                put("name", ETHERWAKE)
                putJsonArray("args") { args.forEach { add(it) } }
            },
        )
    } catch (_: UbusException.AccessDenied) {
        null
    } catch (_: UbusException.Status) {
        null
    } catch (_: UbusException.Protocol) {
        // 24.10: rpcd contesta "Object not found" como error de JSON-RPC.
        null
    }
    if (viaLuci != null) return viaLuci["code"]?.toString()?.toIntOrNull() ?: -1
    return exec(ETHERWAKE, args).code
}
