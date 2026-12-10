package dev.angel.wrtcontrol.openwrt

import dev.angel.wrtcontrol.R
import dev.angel.wrtcontrol.UserFacingException
import dev.angel.wrtcontrol.txt
import dev.angel.wrtcontrol.ubus.UbusCaller
import dev.angel.wrtcontrol.ubus.UbusClient
import dev.angel.wrtcontrol.ubus.UbusException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/** https-dns-proxy y su vigilante en el router (ver EncryptedDns.kt), para [InternetDnsApi]. */
internal class DohRouter(private val ubus: UbusClient, private val installWaitMs: Long, private val pollMs: Long) {

    suspend fun start() {
        ubus.initAction(DOH_SERVICE, "enable")
        ubus.initAction(DOH_SERVICE, "start")
    }

    suspend fun stop() {
        ubus.initAction(DOH_SERVICE, "stop")
        ubus.initAction(DOH_SERVICE, "disable")
    }

    /** Pone el vigilante con [script], o lo quita con null (el script y su línea del crontab). */
    suspend fun setWatch(script: String?) {
        val before = ubus.fileRead(CRONTAB) ?: throw UserFacingException(txt(R.string.dns_error_cron_denied))
        val after = withDnsWatch(before, on = script != null)
        if (script != null) ubus.fileWrite(DNS_WATCH_SCRIPT, script, mode = PRIVATE_MODE)
        if (after != before) {
            ubus.fileWrite(CRONTAB, after, mode = PRIVATE_MODE)
            if (script != null) ubus.initAction("cron", "enable")
            ubus.initAction("cron", if (script != null || hasOtherCronJobs(after)) "restart" else "stop")
        }
        if (script == null) {
            try {
                ubus.fileRemove(DNS_WATCH_SCRIPT)
            } catch (_: UbusException.Status) {
                // No estaba.
            }
        }
    }

    /**
     * Instalar un `luci-*` recarga rpcd: se espera a que el router vuelva a contestar. Mientras se
     * recarga, uhttpd puede no atender o ubus decir que `uci` no existe (visto en 25.12).
     */
    suspend fun awaitRouter() {
        withTimeoutOrNull(installWaitMs) {
            while (true) {
                try {
                    ubus.uciSections("dhcp", "dnsmasq")
                    return@withTimeoutOrNull
                } catch (_: UbusException.Network) {
                    delay(pollMs)
                } catch (_: UbusException.Protocol) {
                    delay(pollMs)
                }
            }
        } ?: throw UbusException.Network("El router no volvió a responder después de instalar el paquete.")
    }
}

/** ¿Está https-dns-proxy (con su permiso de LuCI)? */
internal suspend fun UbusCaller.dohInstalled(): Boolean = try {
    uciSections(DOH_CONFIG)
    true
} catch (_: UbusException.AccessDenied) {
    false
} catch (_: UbusException.Status) {
    false
}

internal suspend fun UbusCaller.stageDoh(change: DohChange) {
    when (change) {
        is DohChange.Add -> uciAdd(DOH_CONFIG, change.section)
        is DohChange.Set -> uciSet(DOH_CONFIG, change.section, change.values)
        is DohChange.Delete -> uciDelete(DOH_CONFIG, change.section)
    }
}

private const val PRIVATE_MODE = 0x180
