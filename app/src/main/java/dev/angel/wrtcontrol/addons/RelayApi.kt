package dev.angel.wrtcontrol.addons

import dev.angel.wrtcontrol.R
import dev.angel.wrtcontrol.UserFacingException
import dev.angel.wrtcontrol.openwrt.CRONTAB
import dev.angel.wrtcontrol.openwrt.LogJson
import dev.angel.wrtcontrol.openwrt.exec
import dev.angel.wrtcontrol.openwrt.fileList
import dev.angel.wrtcontrol.openwrt.fileRead
import dev.angel.wrtcontrol.openwrt.fileRemove
import dev.angel.wrtcontrol.openwrt.fileWrite
import dev.angel.wrtcontrol.openwrt.initAction
import dev.angel.wrtcontrol.openwrt.serviceRunning
import dev.angel.wrtcontrol.openwrt.uciSections
import dev.angel.wrtcontrol.txt
import dev.angel.wrtcontrol.ubus.UbusCaller
import dev.angel.wrtcontrol.ubus.UbusException
import dev.angel.wrtcontrol.ubus.callAs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.Base64

/** rw------- : la llave, el script y el crontab, solo para root. */
private const val PRIVATE_MODE = 0x180

/** Líneas del registro que se miran: de sobra para lo que escribe dbclient en un par de minutos. */
private const val LOG_LINES = 200

/** Cron lanza el script en el próximo minuto; luego, el saludo con el relay. */
internal const val RELAY_WAIT_MS = 100_000L
internal const val RELAY_POLL_MS = 2_000L

/** Cómo está el acceso por el relay en el router. */
data class RelayState(
    /** A dónde sale, según el crontab; null si no está puesto. */
    val target: RelayTarget?,
    /** ¿Hay ahora un túnel de la app en marcha? null si el router no deja verlo. */
    val running: Boolean?,
)

/**
 * El lado del router del acceso por el relay (ver Relay.kt). Escribe en el crontab, igual que el
 * horario del Wi-Fi: [writeLock] tiene que ser el mismo que el suyo.
 */
class RelayApi(
    private val ubus: UbusCaller,
    private val writeLock: Mutex = Mutex(),
    private val waitMs: Long = RELAY_WAIT_MS,
    private val pollMs: Long = RELAY_POLL_MS,
) {

    /** Cómo está, o null si el router no deja leer el crontab. */
    suspend fun read(): RelayState? {
        val crontab = ubus.fileRead(CRONTAB) ?: return null
        return RelayState(parseRelay(crontab), tunnels()?.isNotEmpty())
    }

    /**
     * Deja el router saliendo hacia [endpoint] con [key] (la llave que el teléfono dio de alta en el
     * relay) y espera a que el túnel se abra. Si no se abre, lo deja todo como estaba y explica por
     * qué. Si ya salía hacia otro relay, lo sustituye (y si falla, queda sin ninguno).
     */
    suspend fun enable(endpoint: RelayEndpoint, key: RelayRouterKey) = writeLock.withLock {
        if (!endpoint.isValid) throw UserFacingException(txt(R.string.relay_error_invalid))
        val target = relayTarget(optional { ubus.uciSections("uhttpd") }.orEmpty())
            ?: throw UserFacingException(txt(R.string.relay_error_no_https))
        val before = ubus.fileRead(CRONTAB) ?: throw UserFacingException(txt(R.string.relay_error_denied))
        // Que no exista no es lo mismo que vacío: con un crontab, aunque esté vacío, cron arranca con el router.
        val existed = ubus.fileList(CRONTAB.substringBeforeLast('/'))?.contains(CRONTAB.substringAfterLast('/')) ?: true
        val cronWasRunning = ubus.serviceRunning("cron") == true
        val since = lastLogTime()
        stopTunnels()
        var done = false
        try {
            ubus.fileWrite(RELAY_KEY, Base64.getEncoder().encodeToString(key.dropbear()), mode = PRIVATE_MODE, base64 = true)
            ubus.fileWrite(RELAY_SCRIPT, relayScript(endpoint, target), mode = PRIVATE_MODE)
            val after = withRelay(before, endpoint)
            ubus.fileWrite(CRONTAB, after, mode = PRIVATE_MODE)
            ubus.initAction("cron", "enable")
            ubus.initAction("cron", "restart")
            if (ubus.fileRead(CRONTAB) != after) throw UserFacingException(txt(R.string.relay_error_denied))
            awaitTunnel(since)
            done = true
        } finally {
            // Si algo falló (o se canceló) a medias, el router vuelve a como estaba.
            if (!done) withContext(NonCancellable) { undo(before, existed, cronWasRunning) }
        }
    }

    /** Quita el acceso por el relay: el bloque del crontab, el túnel abierto, la llave y el script. */
    suspend fun disable() = writeLock.withLock {
        val current = ubus.fileRead(CRONTAB) ?: throw UserFacingException(txt(R.string.relay_error_denied))
        val after = withRelay(current, null)
        if (after != current) {
            ubus.fileWrite(CRONTAB, after, mode = PRIVATE_MODE)
            ubus.initAction("cron", if (hasCronJobs(after)) "restart" else "stop")
        }
        stopTunnels()
        removeFiles()
    }

    /** Espera a que el registro diga que el túnel se abrió y esté en marcha; si no, explica por qué. */
    private suspend fun awaitTunnel(since: Long) {
        var last: RelayLog? = null
        var done: Boolean? = null
        withTimeoutOrNull(waitMs) {
            while (done == null) {
                delay(pollMs)
                last = relayLog(logSince(since))
                done = when (val state = last) {
                    RelayLog.Connected -> if (tunnels()?.isNotEmpty() != false) true else null
                    // Sin camino puede ser algo pasajero (cron lo vuelve a intentar); lo demás no cambia solo.
                    is RelayLog.Failed -> if (state.reason != RelayFailure.Unreachable) false else null
                    null -> null
                }
            }
        }
        if (done != true) {
            val reason = (last as? RelayLog.Failed)?.reason?.text ?: txt(R.string.relay_error_timeout)
            throw UserFacingException(reason)
        }
    }

    private suspend fun undo(before: String, existed: Boolean, cronWasRunning: Boolean) {
        optional {
            val current = ubus.fileRead(CRONTAB).orEmpty()
            // Tal cual estaba si nadie lo ha tocado mientras tanto; si no, lo de ahora sin el relay.
            val target = if (withRelay(current, null) == withRelay(before, null)) before else withRelay(current, null)
            when {
                !existed && target.isEmpty() -> ubus.fileRemove(CRONTAB)
                target != current -> ubus.fileWrite(CRONTAB, target, mode = PRIVATE_MODE)
            }
            ubus.initAction("cron", if (cronWasRunning || hasCronJobs(target)) "restart" else "stop")
        }
        optional { stopTunnels() }
        removeFiles()
    }

    private suspend fun removeFiles() {
        for (path in listOf(RELAY_KEY, RELAY_SCRIPT)) {
            try {
                ubus.fileRemove(path)
            } catch (e: UbusException.Status) {
                if (e.code != UBUS_NOT_FOUND) throw e
            }
        }
    }

    /** PID de los túneles de la app en marcha, o null si el router no deja ver los procesos. */
    private suspend fun tunnels(): List<String>? = optional {
        ubus.callAs<ProcessListJson>("luci", "getProcessList").result.map { it.pid to it.command }
    }?.let(::relayTunnels)

    private suspend fun stopTunnels() {
        tunnels().orEmpty().forEach { pid -> optional { ubus.exec("/bin/kill", listOf(pid)) } }
    }

    /** Hora (ms) de la última línea del registro: lo que venga después es de este intento. */
    private suspend fun lastLogTime(): Long = readLog()?.maxOfOrNull { it.time } ?: 0L

    private suspend fun logSince(since: Long): List<String> = readLog().orEmpty().filter { it.time > since }.map { it.msg }

    /** El registro: con `log read` y, si el ACL no lo deja (24.10), con syslog-wrapper. */
    private suspend fun readLog(): List<LogJson.Line>? = optional {
        ubus.callAs<LogJson>("log", "read", buildJsonObject {
            put("lines", LOG_LINES)
            put("stream", false)
            put("oneshot", true)
        }).log
    } ?: optional { parseSyslog(ubus.exec(SYSLOG_WRAPPER, emptyList()).stdout) }
}

private const val UBUS_NOT_FOUND = 4

@Serializable
private data class ProcessListJson(val result: List<ProcessJson> = emptyList())

@Serializable
private data class ProcessJson(
    @SerialName("PID") val pid: String = "",
    @SerialName("COMMAND") val command: String = "",
)

/** Lo que el router puede no tener o no dejar: null en vez de error. Si no se llega a él, sí falla. */
private suspend fun <T> optional(block: suspend () -> T): T? = try {
    block()
} catch (e: CancellationException) {
    throw e
} catch (e: UbusException.Network) {
    throw e
} catch (_: UbusException) {
    null
}
