package dev.angel.wrtcontrol.addons

import dev.angel.wrtcontrol.R
import dev.angel.wrtcontrol.Txt
import dev.angel.wrtcontrol.openwrt.LogJson
import dev.angel.wrtcontrol.txt
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.Locale

/*
 * Lo que dice el registro del router sobre el túnel del relay (ver Relay.kt): dbclient escribe en él
 * con UseSyslog. Se lee con `log read` y, si el ACL no lo deja (24.10), con syslog-wrapper, que es
 * lo que usa la página del registro de LuCI y da el texto de logread.
 */

/** El registro en texto, tal como lo da logread (lo deja ejecutar el ACL de LuCI en 24.10 y 25.12). */
internal const val SYSLOG_WRAPPER = "/usr/libexec/syslog-wrapper"

/** Por qué no se abrió el túnel, para explicarlo. */
enum class RelayFailure(val text: Txt) {
    /** El relay no tiene la llave fijada: no es el del enlace de alta (o la cambió). */
    HostKey(txt(R.string.relay_error_host_key)),

    /** El relay no reconoce la llave del router (no está dado de alta o se quitó). */
    Rejected(txt(R.string.relay_error_rejected)),

    /** El router no encuentra el relay por su nombre. */
    NoName(txt(R.string.relay_error_no_name)),

    /** El router no llega al relay. */
    Unreachable(txt(R.string.relay_error_unreachable)),
}

/** En qué quedó el último intento de dbclient según el registro: null si no hay nada todavía. */
sealed interface RelayLog {
    data object Connected : RelayLog

    data class Failed(val reason: RelayFailure) : RelayLog
}

/** Lo que dicen las líneas de dbclient de [messages] (en orden): manda la última. */
internal fun relayLog(messages: List<String>): RelayLog? = messages.filter { it.startsWith("dbclient[") }.lastNotNullOf { msg ->
    when {
        "Authentication succeeded" in msg -> RelayLog.Connected
        "host key mismatch" in msg || "validate host key" in msg -> RelayLog.Failed(RelayFailure.HostKey)
        "No auth methods" in msg -> RelayLog.Failed(RelayFailure.Rejected)
        "Error resolving" in msg -> RelayLog.Failed(RelayFailure.NoName)
        " exited: " in msg -> RelayLog.Failed(RelayFailure.Unreachable)
        else -> null
    }
}

private inline fun <T, R : Any> List<T>.lastNotNullOf(transform: (T) -> R?): R? = asReversed().firstNotNullOfOrNull(transform)

/** "Mon Nov 30 22:48:03 2026 authpriv.info dbclient[3565]: …": fecha, origen y mensaje. */
private val SYSLOG_LINE = Regex("""^(\w{3} \w{3} +\d{1,2} \d{2}:\d{2}:\d{2} \d{4}) \S+ (.*)$""")
private val SYSLOG_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("EEE MMM d HH:mm:ss yyyy", Locale.ENGLISH)

/**
 * Las líneas de logread como las de `log read`: el mensaje y su hora (ms, la del reloj del router
 * tomada como UTC; solo sirve para comparar). Las que no se entienden se saltan.
 */
internal fun parseSyslog(text: String): List<LogJson.Line> = text.lines().mapNotNull { line ->
    val m = SYSLOG_LINE.matchEntire(line) ?: return@mapNotNull null
    val time = try {
        LocalDateTime.parse(m.groupValues[1].replace(Regex(" +"), " "), SYSLOG_TIME).toInstant(ZoneOffset.UTC).toEpochMilli()
    } catch (_: DateTimeParseException) {
        return@mapNotNull null
    }
    LogJson.Line(m.groupValues[2], time)
}
