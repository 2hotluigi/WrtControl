package dev.angel.wrtcontrol.addons

/*
 * El bloque del acceso por el relay en el crontab de root (ver Relay.kt). Convive con el del
 * horario del Wi-Fi y con lo que no es de la app, que se respeta tal cual.
 */

internal const val RELAY_BEGIN = "# wrtcontrol: acceso remoto por el relay. Lo escribe la app WrtControl: cámbialo desde ella."
internal const val RELAY_END = "# wrtcontrol: fin del relay"
private const val RELAY_ENTRY = "# wrtcontrol relay "
internal const val RELAY_CRON_LINE = "* * * * * sh $RELAY_SCRIPT"

/** A dónde sale el router según el bloque del relay en [crontab], o null si no lo hay. */
fun parseRelay(crontab: String): RelayTarget? {
    val block = ownBlock(crontab)?.takeIf { RELAY_CRON_LINE in it }
    val parts = block?.firstOrNull { it.startsWith(RELAY_ENTRY) }?.removePrefix(RELAY_ENTRY)?.trim()?.split(' ')
    val port = parts?.takeIf { it.size == 2 }?.get(1)?.toIntOrNull()
    return if (parts != null && port != null) RelayTarget(parts[0], port) else null
}

private fun ownBlock(crontab: String): List<String>? {
    val lines = crontab.lines()
    val begin = lines.indexOf(RELAY_BEGIN).takeIf { it >= 0 } ?: return null
    val end = lines.subList(begin, lines.size).indexOf(RELAY_END).takeIf { it >= 0 }?.plus(begin) ?: lines.size
    return lines.subList(begin + 1, end)
}

/**
 * [crontab] con el bloque del relay hacia [endpoint] (o sin él, con null); lo que no es de la app
 * queda como estaba. Siempre acaba en salto de línea (cron ignora la última línea sin él), salvo
 * que no quede nada.
 */
fun withRelay(crontab: String, endpoint: RelayEndpoint?): String {
    val lines = crontab.lines()
    val begin = lines.indexOf(RELAY_BEGIN)
    val kept = if (begin < 0) {
        lines
    } else {
        val end = lines.subList(begin, lines.size).indexOf(RELAY_END).takeIf { it >= 0 }?.plus(begin) ?: lines.lastIndex
        lines.subList(0, begin) + lines.subList(end + 1, lines.size)
    }.dropLastWhile { it.isBlank() }
    val block = endpoint?.let { listOf(RELAY_BEGIN, "$RELAY_ENTRY${it.host} ${it.port}", RELAY_CRON_LINE, RELAY_END) }.orEmpty()
    val all = kept + block
    return if (all.all { it.isBlank() }) "" else all.joinToString("\n") + "\n"
}

/** ¿Queda en [crontab] alguna tarea (una línea que no es comentario)? */
internal fun hasCronJobs(crontab: String): Boolean = crontab.lines().any { it.isNotBlank() && !it.trimStart().startsWith("#") }
