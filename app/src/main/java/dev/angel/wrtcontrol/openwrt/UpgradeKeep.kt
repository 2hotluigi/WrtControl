package dev.angel.wrtcontrol.openwrt

import dev.angel.wrtcontrol.R
import dev.angel.wrtcontrol.UserFacingException
import dev.angel.wrtcontrol.txt
import dev.angel.wrtcontrol.ubus.UbusCaller
import dev.angel.wrtcontrol.ubus.UbusClient
import dev.angel.wrtcontrol.ubus.UbusException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/*
 * Al actualizar OpenWrt (sysupgrade), el router solo conserva la configuración de los paquetes y lo que
 * diga /etc/sysupgrade.conf, un fichero o carpeta por línea. El historial de vnStat y el de nlbwmon
 * están en carpetas de la app ([VNSTAT_DIR], [NLBW_DIR]) que no son configuración de nadie: sin
 * apuntarlas ahí, se pierden. El ACL de luci-mod-system deja leerlo y escribirlo desde 24.10.
 */

internal const val SYSUPGRADE_CONF = "/etc/sysupgrade.conf"

/** ¿Conserva ya [conf] la carpeta [dir]? También si está apuntada una que la contiene. */
internal fun keepsOnUpgrade(conf: String, dir: String): Boolean = conf.lines()
    .map { it.trim() }
    .filter { it.startsWith("/") }
    .any { "$dir/".startsWith(it.trimEnd('/') + "/") }

/** [conf] con las carpetas de [dirs] que falten, al final; lo que había, tal cual. */
internal fun withKeptDirs(conf: String, dirs: List<String>): String {
    val missing = dirs.filter { !keepsOnUpgrade(conf, it) }
    if (missing.isEmpty()) return conf
    val start = if (conf.isEmpty() || conf.endsWith("\n")) conf else conf + "\n"
    return start + missing.joinToString("") { "$it/\n" }
}

/** Apunta [dirs] para que sobrevivan a una actualización. false: el router no deja, o no se guardó. */
internal suspend fun UbusCaller.keepOnUpgrade(dirs: List<String>): Boolean {
    val before = optional { fileRead(SYSUPGRADE_CONF) } ?: return false
    val wanted = withKeptDirs(before, dirs)
    if (wanted != before) optional { fileWrite(SYSUPGRADE_CONF, wanted) }
    return wanted == before || optional { fileRead(SYSUPGRADE_CONF) } == wanted
}

/** Que los historiales de consumo sobrevivan a una actualización de OpenWrt. */
class UpgradeKeepApi internal constructor(private val ubus: UbusClient, private val writeLock: Mutex = Mutex()) {
    /**
     * Las carpetas de historial en uso que se perderían al actualizar. [recorder]: cómo está vnStat.
     * Vacío si no se puede saber: sin permiso para leerlo, tampoco se podría arreglar.
     */
    suspend fun atRisk(recorder: Recorder?): List<String> {
        val nlbwmon = optional { ubus.uciSections("nlbwmon", "nlbwmon").firstOrNull() }
        val used = listOfNotNull(
            VNSTAT_DIR.takeIf { recorder is Recorder.Ready },
            NLBW_DIR.takeIf { nlbwmon != null && nlbwKeepsData(nlbwmon) },
        )
        val conf = if (used.isEmpty()) null else optional { ubus.fileRead(SYSUPGRADE_CONF) }
        return if (conf == null) emptyList() else used.filter { !keepsOnUpgrade(conf, it) }
    }

    suspend fun keep(dirs: List<String>) = writeLock.withLock {
        if (!ubus.keepOnUpgrade(dirs)) throw UserFacingException(txt(R.string.usage_keep_denied))
    }
}

/** Lo que puede faltar (sin permiso, sin fichero): null en vez de error. Si no se llega al router, sí falla. */
private suspend fun <T> optional(block: suspend () -> T): T? = try {
    block()
} catch (_: UbusException.AccessDenied) {
    null
} catch (_: UbusException.Status) {
    null
} catch (_: UbusException.Protocol) {
    null
}
