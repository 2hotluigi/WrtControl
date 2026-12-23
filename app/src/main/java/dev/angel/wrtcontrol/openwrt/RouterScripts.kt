package dev.angel.wrtcontrol.openwrt

/**
 * El script para el router guardado en resources/dev/angel/wrtcontrol/[path]. Con la ruta entera:
 * en la release, R8 cambia las clases de paquete, y buscándolo junto a una clase no se encuentra.
 */
internal fun routerScript(path: String): String =
    checkNotNull(UciSection::class.java.getResourceAsStream("/dev/angel/wrtcontrol/$path")) { "falta $path" }
        .bufferedReader().use { it.readText() }.replace("\r\n", "\n")
