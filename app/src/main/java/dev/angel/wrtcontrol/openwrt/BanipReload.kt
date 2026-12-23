package dev.angel.wrtcontrol.openwrt

import dev.angel.wrtcontrol.R
import dev.angel.wrtcontrol.UserFacingException
import dev.angel.wrtcontrol.txt
import dev.angel.wrtcontrol.ubus.UbusCaller
import dev.angel.wrtcontrol.ubus.UbusException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/** Recarga las listas de banIP y sigue cómo va por su fichero de estado (desde 25.12; ver ThreatLog.kt). */
internal class BanipReload(private val ubus: UbusCaller, private val pollMs: Long) {
    /** Espera a que acabe la carga que esté en marcha. */
    suspend fun awaitIdle() {
        withTimeoutOrNull(RELOAD_TIMEOUT_MS) { while (threatsStatus(runtime()) == BANIP_LOADING) delay(pollMs) }
            ?: throw UserFacingException(txt(R.string.threats_error_busy))
    }

    /**
     * Pide recargar hasta que se ve empezar: su fichero de estado cambia. Unos segundos después de cada
     * carga banIP aún rechaza órdenes, y `rc init` no lo dice.
     */
    suspend fun start(): Boolean {
        val before = runtime()
        repeat(RELOAD_TRIES) {
            askReload()
            if (started(before)) return true
        }
        return false
    }

    /** Espera a que termine de cargar. false: acabó mal o tarda demasiado. */
    suspend fun finished(): Boolean = withTimeoutOrNull(RELOAD_TIMEOUT_MS) {
        var status = threatsStatus(runtime())
        while (status == null || status == BANIP_LOADING) {
            delay(pollMs)
            status = threatsStatus(runtime())
        }
        status == BANIP_ACTIVE
    } ?: false

    private suspend fun started(before: String): Boolean = withTimeoutOrNull(START_TIMEOUT_MS) {
        while (!changedFrom(before)) delay(pollMs)
        true
    } ?: false

    private suspend fun askReload() {
        try {
            ubus.banipAction("reload")
        } catch (_: UbusException.Refused) {
            // Aún ocupado: se vuelve a pedir.
        } catch (_: UbusException.Status) {
            // Igual, por `rc init`.
        } catch (_: UbusException.Network) {
            // Quizá solo se perdió la respuesta: lo dice si empieza a cargar.
        }
    }

    private suspend fun changedFrom(before: String): Boolean = try {
        runtime() != before
    } catch (_: UbusException.Network) {
        false
    }

    private suspend fun runtime(): String = ubus.fileRead(BANIP_RUNTIME).orEmpty()
}

private const val RELOAD_TIMEOUT_MS = 120_000L

/** En la VM empieza en menos de un segundo. */
private const val START_TIMEOUT_MS = 5_000L
private const val RELOAD_TRIES = 6
