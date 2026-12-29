package dev.angel.wrtcontrol.openwrt

/*
 * Que el router recupere internet solo cuando se cae: si llevaba un rato con internet y deja de
 * tenerlo, reinicia la conexión (la interfaz de la WAN, no el router) y apunta el corte.
 *
 * No se instala nada: un script (resources/.../wrtc-recover.sh) que cron lanza cada minuto, como los
 * del DNS cifrado y los sitios peligrosos. Se miró antes watchcat (luci-app-watchcat):
 *
 * - En 24.10 no reinicia la interfaz: baja y sube la tarjeta de red (`ip link`), y con PPPoE la
 *   tarjeta es `pppoe-wan`, que así no se vuelve a conectar.
 * - Solo pregunta con ping. En una red que no lo deja salir creería que nunca hay internet y cortaría
 *   la conexión una y otra vez.
 * - Al instalarse arranca solo, en un modo que reinicia el router entero.
 *
 * Lo que no hace el script: tocar nada si no hay enlace (cable suelto, módem apagado) o si alguien
 * paró la conexión a propósito. Tampoco reinicia nunca una red de casa (`home`): en un punto de acceso
 * se sale a internet por ella. Si el router arranca ya sin internet, lo intenta solo cuatro veces.
 *
 * Para saber si hay internet no pregunta a nadie nuevo: solo a los DNS de salida que el router ya usa
 * y a sus servidores de hora (README: "la app habla con tu router y con nadie más"). Un DNS de la red
 * local (el módem) puede contestar de memoria, así que con él manda la hora.
 *
 * netifd marca igual una interfaz parada a mano y una que bloquea su protocolo tras un fallo (un
 * módem sin cobertura o con la SIM bloqueada): esas tampoco las toca.
 *
 * Va en su propia sección de /etc/config/system, que el ACL de LuCI deja leer y escribir y que se
 * conserva al actualizar OpenWrt. El script apunta ahí `ready` y `wan` (ha visto internet y por dónde:
 * lo que espera la app para dar el cambio por bueno), `down` (desde cuándo no hay) y un `event` por
 * corte acabado. Nadie más hace caso de ella.
 */

/** Tipo y nombre de la sección, y marca de la línea del crontab. */
internal const val RECOVER_MARK = "wrtc_recover"
internal const val RECOVER_SCRIPT = "/etc/luci-uploads/wrtc-recover.sh"
internal const val RECOVER_CRON_LINE = "* * * * * sh $RECOVER_SCRIPT # $RECOVER_MARK"

/** Minutos sin internet antes del primer reinicio (lo dice también el texto de la tarjeta). */
const val RECOVER_FIRST_MINUTES = 5

/** Los cortes más cortos no se apuntan: cada apunte es una escritura en la flash. Con margen: cron no es puntual. */
private const val MIN_SECONDS = 170

/** Si vuelve antes de esto tras un reinicio, se da el reinicio por bueno. */
private const val FIXED_MINUTES = 3
private const val SECONDS = 60
private const val MINUTES = 60

/** Tras cuatro reinicios sin éxito, uno cada tantas horas: reiniciar no lo está arreglando. */
private const val LATER_HOURS = 6
private const val MAX_EVENTS = 10

/** Un corte de internet: cuándo empezó y acabó (segundos UTC) y qué se hizo. */
data class Outage(
    val start: Long,
    val end: Long,
    /** Cuántas veces se reinició la conexión. */
    val restarts: Int,
    /** Volvió justo después de reiniciarla; si no, volvió por su cuenta. */
    val afterRestart: Boolean,
)

/**
 * Si está encendido, los últimos cortes (del más nuevo al más viejo) y, si ahora no hay internet,
 * desde cuándo ([downSince], segundos UTC).
 */
data class Recovery(val on: Boolean, val outages: List<Outage> = emptyList(), val downSince: Long? = null)

internal fun recoverScript(): String {
    val values = mapOf(
        "SECTION" to RECOVER_MARK,
        "FIRST_SECONDS" to (RECOVER_FIRST_MINUTES * SECONDS).toString(),
        "MIN_SECONDS" to MIN_SECONDS.toString(),
        "FIXED_SECONDS" to (FIXED_MINUTES * SECONDS).toString(),
        "MAX_EVENTS" to MAX_EVENTS.toString(),
        "LATER_SECONDS" to (LATER_HOURS * MINUTES * SECONDS).toString(),
        "PROBE" to UPSTREAM_PROBE,
        "DOH_PORT" to DOH_PORT.toString(),
    )
    return values.entries.fold(routerScript("openwrt/wrtc-recover.sh")) { text, (name, value) -> text.replace("@$name@", value) }
}

private val EVENT = Regex("""^(\d{1,12})-(\d{1,12})-(\d{1,6})-([01])$""")

/** Lee un `event` del script ("inicio-fin-reinicios-1"); null si no se entiende. */
internal fun parseOutage(event: String): Outage? = EVENT.find(event)?.destructured?.let { (start, end, restarts, fixed) ->
    Outage(start.toLong(), end.toLong(), restarts.toInt(), fixed == "1")
}

/** [crontab] con la línea que lanza el script (una sola vez, con [on]) o sin ella; lo demás, como estaba. */
internal fun withRecoverLine(crontab: String, on: Boolean): String {
    val lines = crontab.lines().filter { it.isNotBlank() && RECOVER_MARK !in it } + listOfNotNull(RECOVER_CRON_LINE.takeIf { on })
    return if (lines.isEmpty()) "" else lines.joinToString("\n") + "\n"
}
