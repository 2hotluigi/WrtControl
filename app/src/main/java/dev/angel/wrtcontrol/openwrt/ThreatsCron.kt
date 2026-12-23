package dev.angel.wrtcontrol.openwrt

import dev.angel.wrtcontrol.R
import dev.angel.wrtcontrol.UserFacingException
import dev.angel.wrtcontrol.txt
import dev.angel.wrtcontrol.ubus.UbusCaller

/** Marca la línea de la app en el crontab. */
internal const val THREATS_CRON_MARK = "wrtc_banip"
private const val THREATS_HOUR = 4

/** La línea que de madrugada, en el minuto [minute], quita los permisos de un día y actualiza las listas. */
internal fun threatsCronLine(minute: Int): String = "$minute $THREATS_HOUR * * * sed -i '/$PERMIT_NIGHT_MARK/d' $BANIP_ALLOWLIST; " +
    "/etc/init.d/$BANIP_SERVICE reload # $THREATS_CRON_MARK"

/**
 * [crontab] con la línea que actualiza las listas o, con [minute] null, sin ella. Si ya estaba, se
 * queda con su minuto; lo demás no se toca.
 */
internal fun withThreatsLine(crontab: String, minute: Int?): String {
    val lines = crontab.lines().filter { it.isNotBlank() }
    val (ours, others) = lines.partition { THREATS_CRON_MARK in it }
    val result = others + listOfNotNull(minute?.let { threatsCronLine(ours.firstOrNull()?.substringBefore(' ')?.toIntOrNull() ?: it) })
    return if (result.isEmpty()) "" else result.joinToString("\n") + "\n"
}

/** ¿Hay en [crontab] alguna tarea (de la app o de quien sea)? Sin ninguna, cron no hace falta. */
internal fun hasCronJobs(crontab: String): Boolean = crontab.lines().any { it.isNotBlank() && !it.trimStart().startsWith("#") }

/** rw------- : el crontab es de root. */
private const val CRONTAB_MODE = 0x180

/** Pone la línea de la app en el crontab (en [minute], si no estaba ya) o, con null, la quita. */
internal suspend fun UbusCaller.scheduleThreats(minute: Int?) {
    val before = fileRead(CRONTAB) ?: throw UserFacingException(txt(R.string.threats_error_cron_denied))
    val after = withThreatsLine(before, minute)
    if (after == before) return
    fileWrite(CRONTAB, after, mode = CRONTAB_MODE)
    if (minute != null) initAction("cron", "enable")
    initAction("cron", if (hasCronJobs(after)) "restart" else "stop")
}
