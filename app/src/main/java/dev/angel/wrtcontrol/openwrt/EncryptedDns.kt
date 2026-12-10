package dev.angel.wrtcontrol.openwrt

/*
 * DNS cifrado por HTTPS (DoH) con https-dns-proxy (luci-app-https-dns-proxy), comprobado en la VM con
 * la versión 2026.05.06 de 25.12:
 *
 * - Al instalarse arranca solo con Cloudflare y Google (puertos 5053 y 5054), cambia los `server`
 *   de TODAS las instancias de dnsmasq (las de los perfiles del control parental también: se
 *   saltarían su DNS para familias) y redirige el DNS de la LAN en el cortafuegos (`force_dns`),
 *   por delante de las redirecciones de los perfiles. Por eso la app lo para y lo desactiva nada
 *   más instalarlo (`stop` devuelve dnsmasq a como estaba con sus copias `doh_backup_*`), y deja
 *   `force_dns 0` y `dnsmasq_config_update '-'`: así no toca dnsmasq nunca y es la app la que
 *   apunta la instancia principal a él, con la misma copia de lo de antes que el DNS normal.
 * - La app usa una sección suya, `wrtc_doh`, en el puerto [DOH_PORT] (fuera de los de serie), y
 *   quita las dos de serie. Las que haya puesto alguien con otra dirección se quedan.
 * - Si el DoH deja de contestar (el proveedor corta el 443, se cae el servidor), la LAN se queda sin
 *   DNS: el paquete trae una comprobación de salud, pero comentada. De eso se encarga el vigilante:
 *   un script que cron lanza cada minuto ([dnsWatchScript]).
 */

internal const val DOH_PACKAGE = "luci-app-https-dns-proxy"
internal const val DOH_SERVICE = "https-dns-proxy"
internal const val DOH_CONFIG = "https-dns-proxy"
internal const val DOH_SECTION = "wrtc_doh"
internal const val DOH_PORT = 5153
internal const val DOH_SERVER = "127.0.0.1#$DOH_PORT"

/** Las dos instancias que trae el paquete. */
private val STOCK_DOH_URLS = setOf(DnsProvider.Cloudflare.dohUrl, DnsProvider.Google.dohUrl)

/** Un cambio en la configuración de https-dns-proxy. */
internal sealed interface DohChange {
    data class Add(val section: UciSection) : DohChange

    data class Set(val section: String, val values: Map<String, String>) : DohChange

    data class Delete(val section: String) : DohChange
}

/** Lo que no debe hacer nunca: tocar dnsmasq ni el cortafuegos (ver arriba). */
private val SAFE_GLOBALS = mapOf("force_dns" to "0", "dnsmasq_config_update" to "-")

/**
 * Lo que hay que cambiar en [sections] (la configuración de https-dns-proxy) para que pregunte a
 * [provider] por HTTPS, o para dejarlo sin instancia de la app con null. Siempre con las opciones
 * seguras y sin las instancias de serie.
 */
internal fun dohChanges(sections: List<UciSection>, provider: DnsProvider?): List<DohChange> = buildList {
    val main = sections.firstOrNull { it.type == "main" }
    if (main == null) {
        add(DohChange.Add(uciSection("config", "main", *SAFE_GLOBALS.toList().toTypedArray())))
    } else {
        val wrong = SAFE_GLOBALS.filter { (k, v) -> main.text(k) != v }
        if (wrong.isNotEmpty()) add(DohChange.Set(main.name, wrong))
    }
    sections.filter { it.type == DOH_CONFIG && it.name != DOH_SECTION && it.text("resolver_url") in STOCK_DOH_URLS }
        .forEach { add(DohChange.Delete(it.name)) }
    val own = sections.firstOrNull { it.name == DOH_SECTION }
    if (provider == null) {
        if (own != null) add(DohChange.Delete(DOH_SECTION))
        return@buildList
    }
    val wanted = dohSection(provider)
    when {
        own == null -> add(DohChange.Add(wanted))
        own != wanted -> {
            add(DohChange.Delete(DOH_SECTION))
            add(DohChange.Add(wanted))
        }
    }
}

/** La instancia de la app: pregunta a [provider] por HTTPS y escucha en 127.0.0.1:[DOH_PORT]. */
internal fun dohSection(provider: DnsProvider) = uciSection(
    DOH_SECTION, DOH_CONFIG,
    // Para encontrar el servidor de DoH sin preguntar a dnsmasq (que le pregunta a él).
    "bootstrap_dns" to provider.servers.joinToString(","),
    "resolver_url" to provider.dohUrl,
    "listen_addr" to "127.0.0.1",
    "listen_port" to DOH_PORT.toString(),
)

// ---------- el vigilante ----------

const val DNS_WATCH_SCRIPT = "/etc/luci-uploads/wrtc-dns-watch.sh"
private const val DNS_WATCH_MARK = "wrtc_dns_watch"
internal const val DNS_WATCH_LINE = "* * * * * sh $DNS_WATCH_SCRIPT # $DNS_WATCH_MARK"

/** Minutos seguidos fallando (o contestando) antes de cambiar. */
internal const val DNS_WATCH_MINUTES = 3

private val UCI_NAME = Regex("^[A-Za-z0-9_]+$")
private val DOTTED_IPV4 = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")

/**
 * El vigilante del DNS cifrado, para la sección [section] de dnsmasq. Cada minuto pregunta al
 * programa que cifra (127.0.0.1:[port]):
 *
 * - Si falla [DNS_WATCH_MINUTES] minutos seguidos y el router sí tiene internet (contesta
 *   [checkIp] sin cifrar), vuelve al DNS de antes (`wrtc_dns_server`/`wrtc_dns_noresolv`), lo
 *   marca con `wrtc_dns_fallback` y lo apunta en el registro.
 * - Si estaba en ese modo y el cifrado vuelve a contestar otros tantos minutos, lo devuelve.
 *
 * No hace nada si la sección ya no es del DNS cifrado de la app (se cambió desde la app o desde
 * LuCI, o un cambio se deshizo).
 */
internal fun dnsWatchScript(section: String, port: Int, checkIp: String): String {
    require(UCI_NAME.matches(section) && DOTTED_IPV4.matches(checkIp)) { "sección o dirección no válidas" }
    val s = "dhcp.$section"
    return """
        |#!/bin/sh
        |# wrtcontrol: vigilante del DNS cifrado. Lo escribe la app WrtControl: cámbialo desde ella.
        |[ -n "${'$'}(uci -q get $s.$DNS_PROTO)" ] || exit 0
        |STATE=/tmp/wrtc-dns-watch
        |probe() { nslookup -timeout=3 -retry=1 -port=${'$'}1 $UPSTREAM_PROBE ${'$'}2 >/dev/null 2>&1; }
        |servers() {
        |  old=${'$'}(uci -q get $s.server); uci -q delete $s.server
        |  for x in ${'$'}old; do case "${'$'}x" in /*) uci add_list $s.server="${'$'}x";; esac; done
        |  for x in ${'$'}1; do uci add_list $s.server="${'$'}x"; done
        |}
        |n=${'$'}(cat ${'$'}STATE 2>/dev/null); n=${'$'}{n:-0}
        |if [ "${'$'}(uci -q get $s.$DNS_FALLBACK)" = 1 ]; then
        |  if probe $port 127.0.0.1; then n=${'$'}((n+1)); else n=0; fi
        |  if [ ${'$'}n -ge $DNS_WATCH_MINUTES ]; then
        |    servers "127.0.0.1#$port"; uci set $s.noresolv=1; uci -q delete $s.$DNS_FALLBACK
        |    uci commit dhcp; /etc/init.d/dnsmasq restart; n=0
        |    logger -t wrtcontrol "DNS cifrado: vuelve a contestar, se usa otra vez"
        |  fi
        |else
        |  if probe $port 127.0.0.1 || ! probe 53 $checkIp; then n=0; else n=${'$'}((n+1)); fi
        |  if [ ${'$'}n -ge $DNS_WATCH_MINUTES ]; then
        |    servers "${'$'}(uci -q get $s.$DNS_BACKUP_SERVER)"
        |    nr=${'$'}(uci -q get $s.$DNS_BACKUP_NORESOLV)
        |    if [ -n "${'$'}nr" ]; then uci set $s.noresolv="${'$'}nr"; else uci -q delete $s.noresolv; fi
        |    uci set $s.$DNS_FALLBACK=1; uci commit dhcp; /etc/init.d/dnsmasq restart; n=0
        |    logger -t wrtcontrol "DNS cifrado: no contesta, se usa el DNS de antes hasta que vuelva"
        |  fi
        |fi
        |echo ${'$'}n > ${'$'}STATE
        |
    """.trimMargin()
}

/** [crontab] con la línea del vigilante (una sola vez, con [on]) o sin ella; lo demás, como estaba. */
internal fun withDnsWatch(crontab: String, on: Boolean): String {
    val lines = crontab.lines().filter { it.isNotBlank() && DNS_WATCH_MARK !in it } + listOfNotNull(DNS_WATCH_LINE.takeIf { on })
    return if (lines.isEmpty()) "" else lines.joinToString("\n") + "\n"
}

/** ¿Hay en [crontab] alguna tarea aparte del vigilante? */
internal fun hasOtherCronJobs(crontab: String): Boolean =
    crontab.lines().any { it.isNotBlank() && !it.trimStart().startsWith("#") && DNS_WATCH_MARK !in it }
