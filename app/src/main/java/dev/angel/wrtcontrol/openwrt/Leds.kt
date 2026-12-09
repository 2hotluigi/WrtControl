package dev.angel.wrtcontrol.openwrt

import dev.angel.wrtcontrol.R
import dev.angel.wrtcontrol.parental.applySafely
import dev.angel.wrtcontrol.parental.ensureNoPendingApply
import dev.angel.wrtcontrol.txt
import dev.angel.wrtcontrol.ubus.UbusCaller
import dev.angel.wrtcontrol.ubus.UbusClient
import dev.angel.wrtcontrol.ubus.UbusException
import dev.angel.wrtcontrol.ubus.callAs
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject

/*
 * Las luces del router ("modo noche"), con las secciones `led` de /etc/config/system, como la
 * página de LEDs de LuCI (luci-mod-system: `luci getLEDs` para saber cuáles hay y la configuración
 * `system`, que el ACL deja leer y escribir).
 *
 * Para apagarlas, la app añade una sección suya por luz (`wrtc_led_N`: sin disparador y a 0) y
 * arranca /etc/init.d/led, que las carga después de las del router y por eso mandan. Para
 * encenderlas las quita y lo vuelve a arrancar: ese script guarda en /var/run/led.state cómo
 * estaba cada luz antes de tocarla y lo restaura al empezar, así que vuelven a hacer lo de antes
 * (también las que no tienen sección, que siguen lo que les pone el kernel). Las secciones del
 * router no se tocan.
 */

/** Las luces del router: cuáles hay ([leds], vacío si no las deja ver) y si las apagó la app. */
data class RouterLights(val leds: List<String> = emptyList(), val off: Boolean = false)

/** Prefijo de las secciones `led` que escribe la app. */
internal const val LED_SECTION_PREFIX = "wrtc_led_"

/** Las secciones que apagan [leds], una por luz, en orden. */
internal fun lightsOffSections(leds: List<String>): List<UciSection> = leds.sorted().mapIndexed { i, led ->
    uciSection("$LED_SECTION_PREFIX$i", "led", "name" to "Apagada por WrtControl", "sysfs" to led, "trigger" to "none", "default" to "0")
}

internal fun List<UciSection>.ownLeds(): List<UciSection> = filter { it.type == "led" && it.name.startsWith(LED_SECTION_PREFIX) }

class LedsApi(private val ubus: UbusClient, private val writeLock: Mutex = Mutex()) {

    /** Las luces y si están apagadas. Sin permiso para verlas (o sin luces), la lista va vacía. */
    suspend fun read(): RouterLights {
        val leds = ubus.ledNames() ?: return RouterLights()
        val off = try {
            ubus.uciSections("system", "led").ownLeds().isNotEmpty()
        } catch (_: UbusException.AccessDenied) {
            false
        }
        return RouterLights(leds, off)
    }

    /**
     * Apaga ([off]) o enciende las luces. Con reversión, como todo lo que escribe la app, aunque
     * esto no puede dejar a nadie sin internet: basta con que el router siga contestando.
     */
    suspend fun set(off: Boolean) = writeLock.withLock {
        val tx = ubus.openSession()
        tx.ensureNoPendingApply()
        val before = tx.uciSections("system", "led")
        val ours = before.ownLeds()
        if (off) {
            if (ours.isNotEmpty()) return@withLock
            val leds = tx.ledNames().orEmpty()
            if (leds.isEmpty()) return@withLock
            lightsOffSections(leds).forEach { tx.uciAdd("system", it) }
        } else {
            if (ours.isEmpty()) return@withLock
            ours.forEach { tx.uciDelete("system", it.name) }
        }
        tx.applySafely(
            failure = txt(R.string.lights_error_not_applied),
            isReverted = { fresh -> fresh.uciSections("system", "led") == before },
            afterApply = { tx.initAction("led", "start") },
            afterRevert = { tx.initAction("led", "start") },
            isLive = { tx.ledNames() != null },
        )
    }
}

/** Los nombres de las luces (`/sys/class/leds`), o null si el ACL no deja preguntarlo. */
private suspend fun UbusCaller.ledNames(): List<String>? = try {
    callAs<JsonObject>("luci", "getLEDs").keys.sorted()
} catch (_: UbusException.AccessDenied) {
    null
} catch (_: UbusException.Status) {
    null
}
