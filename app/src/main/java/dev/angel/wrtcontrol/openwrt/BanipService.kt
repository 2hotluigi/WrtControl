package dev.angel.wrtcontrol.openwrt

import dev.angel.wrtcontrol.ubus.UbusCaller
import dev.angel.wrtcontrol.ubus.UbusException
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Como [initAction], pero primero con `rc init`. `luci.setInitAction` ejecuta el script dentro de
 * rpcd, que no atiende a nadie mientras; y el de banIP, con cualquier orden, le pregunta a rpcd qué
 * paquetes hay. Se esperan el uno al otro hasta los 30 s de ubus, y la app se queda sin router.
 */
internal suspend fun UbusCaller.banipAction(action: String) {
    val args = buildJsonObject {
        put("name", BANIP_SERVICE)
        put("action", action)
    }
    try {
        call("rc", "init", args)
    } catch (_: UbusException.AccessDenied) {
        initAction(BANIP_SERVICE, action)
    }
}
