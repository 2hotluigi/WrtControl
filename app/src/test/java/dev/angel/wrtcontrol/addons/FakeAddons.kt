package dev.angel.wrtcontrol.addons

import dev.angel.wrtcontrol.openwrt.PackageTool
import dev.angel.wrtcontrol.parental.FakeOpenWrt
import dev.angel.wrtcontrol.ubus.RecordedCall
import dev.angel.wrtcontrol.ubus.Reply
import dev.angel.wrtcontrol.ubus.accessDenied
import dev.angel.wrtcontrol.ubus.ok
import dev.angel.wrtcontrol.ubus.status
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * Lo que añaden los paquetes opcionales al [FakeOpenWrt]: el gestor de paquetes por cgi-exec
 * (con los ACL de luci-app-package-manager o de luci-app-opkg), netifd cargando protocolos solo
 * al reiniciar la red, los permisos que trae cada luci-app y miniupnpd arrancando según su
 * configuración.
 */
class FakeAddons(val fake: FakeOpenWrt = FakeOpenWrt()) {
    /** Con qué se gestionan los paquetes; null: ni luci-app-package-manager ni luci-app-opkg. */
    var tool: PackageTool? = PackageTool.PackageManager

    /** El listado sale como el fichero de estado de opkg en vez de JSON de apk. */
    var opkgStatusFormat = false

    /** Como un router con `apk` borrado: `package-manager-call` lee el fichero de opkg, que no existe, y no da nada. */
    var brokenListing = false

    val installed = linkedMapOf("base-files" to "1", "luci-base" to "26.1")

    /** stderr de un `install` que falla (null: funciona). */
    var installFailure: String? = null

    /** miniupnpd no llega a arrancar aunque esté activado. */
    var upnpWontStart = false

    /**
     * miniupnpd se paró a mano (`/etc/init.d/miniupnpd stop`): procd olvida el servicio y su
     * disparador, así que un `uci apply` no lo arranca. `luci.setInitAction start` sí.
     */
    var upnpStopped = false

    /** Lo que contesta el router al llamar a un objeto de un paquete sin instalar. */
    var missingObject: Reply = accessDenied

    val protos = mutableSetOf("dhcp", "dhcpv6", "static", "ppp")

    /**
     * Veces que el router no contesta al preguntar por los protocolos: instalar un `luci-*` recarga
     * rpcd y, si la llamada lo pilla a medias, uhttpd se queda hasta 30 s sin atender a nadie.
     */
    var unresponsiveCalls = 0

    /** Acciones de luci.setInitAction o de rc init: "network restart", "sqm enable"... */
    val initActions = mutableListOf<String>()

    /** Como desde 25.12.6: el ACL de LuCI ya no deja luci.setInitAction, solo `rc init`. */
    var noSetInitAction = false

    /** Comandos de cgi-exec, ya sin escapar. */
    val commands = mutableListOf<String>()

    var upnpRules = mutableListOf<Map<String, Any>>()
    val deletedRules = mutableListOf<String>()

    /** Último saludo de cada par por interfaz: clave pública → hora (0: nunca). */
    var wgHandshakes = mapOf<String, Map<String, Long>>()

    /** netifd no levanta las interfaces WireGuard (p. ej. una clave mal escrita). */
    var wgFails = false

    /** Registro de ddns-scripts de los servicios de WrtControl (/var/log/ddns/<sección>.log). */
    var ddnsLog: String? = null

    /**
     * Como hasta 24.10: el ACL de LuCI no deja `service list`, y ddns no es un servicio de procd
     * (aplicar no lo recarga: solo arranca o para con su init).
     */
    var oldRouter = false

    /** Actualizadores de ddns en marcha cuando [oldRouter] (los que arrancó el último restart). */
    private var ddnsStarted = setOf<String>()

    /**
     * Pares de cada interfaz WireGuard en el kernel. Como netifd: se toman de la configuración al
     * levantar la interfaz (al aparecer o con /sbin/ifup), no cuando cambian solo sus pares.
     */
    val wgKernel = mutableMapOf<String, Set<String>>()

    /** Llamadas a /sbin/ifup. */
    val ifups = mutableListOf<String>()

    /** Cuándo (ms del reloj del falso) se levantó por última vez cada interfaz WireGuard. */
    private val wgUpAt = mutableMapOf<String, Long>()

    /** Direcciones de cada interfaz en `network.interface dump`. */
    var ipv4 = mapOf<String, String>()
    var ipv6 = mapOf<String, List<String>>()

    /** Dirección del router dentro del prefijo delegado a cada interfaz (sin dirección propia en la wan6). */
    var prefixLocal = mapOf<String, String>()

    val router get() = fake.router

    /** https-dns-proxy en marcha (como el real, arranca solo al instalarse). */
    var dohRunning = false

    /** Los servidores de DNS sobre HTTPS no contestan (el proveedor corta el 443). */
    var dohBlocked = false

    /** Lo que había en cada instancia de dnsmasq antes de que https-dns-proxy la cambiara (sus doh_backup_*). */
    private val dohBackup = mutableMapOf<String, Pair<JsonElement?, JsonElement?>>()

    /** Las listas que tiene cargadas banIP; null: no está en marcha (sin su tabla de nftables). */
    var banipLists: List<String>? = null

    /** banIP no consigue bajar ninguna lista. */
    var banipOffline = false

    /** Listas que no se pueden bajar. */
    var banipFailing = emptySet<String>()

    /** banIP está a medias de cargar: rechaza `restart` y `start` hasta que se para, como el de verdad. */
    var banipBusy = false

    /** El script de sitios peligrosos no consigue bajar la lista. */
    var sitesOffline = false

    /** Memoria del router: total y disponible, en bytes. Con 0, como si no lo dijera. */
    var memory = 0L to 0L

    /** dnsmasq no contesta por el nombre de prueba. */
    var sitesSilent = false

    /** Lo que responde el nombre de prueba cuando cron ya ha lanzado el script y la lista está cargada. */
    private fun sitesAnswer(): String {
        val on = fake.committed.values.any { it["wrtc_threat_sites"]?.jsonPrimitive?.content == "1" }
        val scheduled = "sh /etc/luci-uploads/wrtc-threat-sites.sh" in fake.files["/etc/crontabs/root"].orEmpty()
        val ready = on && scheduled && !sitesOffline && "/etc/luci-uploads/wrtc-threat-sites.sh" in fake.files
        val answer = if (ready) "Name:\twrtc-threat-sites.test\nAddress: 10.1.233.4\n" else "** server can't find wrtc-threat-sites.test: NXDOMAIN\n"
        if (sitesSilent) return """{"code":1,"stdout":";; connection timed out; no servers could be reached\\n"}"""
        return buildJsonObject { put("code", 0); put("stdout", "Server:\t\t127.0.0.1\nAddress:\t127.0.0.1:53\n\n$answer") }.toString()
    }

    /** banIP recibe `reload` pero no llega a terminar. */
    var banipStuck = false

    /** Cuántas órdenes de recargar pasa por alto sin decirlo, como tras una carga. */
    var banipDeaf = 0

    /** Cómo acaba cada recarga. */
    var banipEndsAs = "active"

    /** `banip.allowlist` tal como la cargó banIP la última vez. */
    var banipAllowed = ""
    private var banipRuns = 0

    /** Mensajes del registro del router, con su hora. */
    val log = mutableListOf<Pair<String, Long>>()

    /** Los puertos que dejan pasar las reglas cargadas (no los de la configuración). */
    var banipOpenPorts: List<String> = emptyList()

    /** Órdenes a banIP que se cumplen, pero cuya primera respuesta se pierde por el camino. */
    val lostReplies = mutableSetOf<String>()

    /** Lo que contesta a las próximas lecturas de configuración, como rpcd recargándose tras instalar un paquete. */
    val settling = ArrayDeque<Reply>()

    /** Paquetes que llevan cortados las reglas de cada lista, en cada sentido. */
    var banipPackets = 0L

    init {
        fake.intercept = ::handle
        fake.otherDnsPort = { port -> if (dohRunning && port in dohPorts()) !dohBlocked else null }
        fake.mainDnsWorks = {
            val servers = (fake.committed.values.firstOrNull { it[".type"]?.jsonPrimitive?.content == "dnsmasq" }?.get("server") as? JsonArray)
                ?.map { it.jsonPrimitive.content }.orEmpty()
            val local = servers.filter { it.startsWith("127.0.0.1#") }.map { it.substringAfter('#').toInt() }
            local.isEmpty() || local.any { dohRunning && it in dohPorts() && !dohBlocked }
        }
    }

    /** Puertos de las instancias de https-dns-proxy (las de serie van en 5053, 5054...). */
    private fun dohPorts(): Set<Int> = fake.committed.values
        .filter { it[".type"]?.jsonPrimitive?.content == "https-dns-proxy" }
        .mapIndexed { i, s -> s["listen_port"]?.jsonPrimitive?.content?.toInt() ?: (5053 + i) }.toSet()

    /** Arranca https-dns-proxy: con `dnsmasq_config_update '*'`, todas las instancias de dnsmasq pasan a él. */
    private fun startDoh() {
        dohRunning = true
        if (fake.option("config", "dnsmasq_config_update") != "*") return
        val servers = dohPorts().sorted().map { "127.0.0.1#$it" }
        fake.committed.filter { (_, s) -> s[".type"]?.jsonPrimitive?.content == "dnsmasq" }.forEach { (name, s) ->
            dohBackup.getOrPut(name) { s["server"] to s["noresolv"] }
            s["server"] = JsonArray(servers.map { JsonPrimitive(it) })
            s["noresolv"] = JsonPrimitive("1")
        }
    }

    private fun stopDoh() {
        dohRunning = false
        dohBackup.forEach { (name, backup) ->
            val s = fake.committed[name] ?: return@forEach
            backup.first?.let { s["server"] = it } ?: s.remove("server")
            backup.second?.let { s["noresolv"] = it } ?: s.remove("noresolv")
        }
        dohBackup.clear()
    }

    /** Como `nft --terse --json list ruleset` con la tabla de banIP: sus reglas, sin las direcciones. */
    private fun banipRuleset(lists: List<String>) = buildJsonObject {
        putJsonArray("nftables") {
            addJsonObject { putJsonObject("table") { put("family", "inet"); put("name", "banIP") } }
            for (chain in listOf("_inbound", "_outbound")) {
                for (set in listOf("allowlist.v4") + lists.map { "$it.v4" } + "blocklist.v4") {
                    addJsonObject {
                        putJsonObject("rule") {
                            put("family", "inet"); put("table", "banIP"); put("chain", chain)
                            putJsonArray("expr") {
                                addJsonObject { putJsonObject("match") { put("op", "=="); put("right", "@$set") } }
                                addJsonObject { putJsonObject("counter") { put("packets", if (set == "blocklist.v4") 0 else banipPackets) } }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun banip(action: String?) {
        when (action) {
            "start", "restart" -> if (!banipBusy) {
                banipOpenPorts = fake.list("global", "ban_allowflag")
                banipLists = (fake.list("global", "ban_feed") - banipFailing).takeIf { fake.option("global", "ban_enabled") == "1" && !banipOffline }
            }
            "reload" -> if (banipDeaf > 0) banipDeaf-- else if (banipLists != null && !banipBusy && !banipStuck) {
                banipAllowed = fake.files["/etc/banip/banip.allowlist"].orEmpty()
                banipRuns++
                fake.files["/var/run/banIP/banIP.runtime.json"] = """{ "status": "$banipEndsAs", "last_run": "$banipRuns" }"""
            }
            "stop" -> {
                banipLists = null
                banipBusy = false
            }
        }
    }

    private val deps = mapOf(
        "luci-proto-wireguard" to listOf("wireguard-tools", "kmod-wireguard"),
        "luci-app-sqm" to listOf("sqm-scripts"),
        "luci-app-upnp" to listOf("miniupnpd-nftables"),
        "luci-app-ddns" to listOf("ddns-scripts"),
        "luci-app-https-dns-proxy" to listOf("https-dns-proxy"),
        "luci-app-banip" to listOf("banip", "gawk"),
    )

    /** De qué paquete sale el permiso de LuCI para cada configuración u objeto ubus. */
    private val aclFrom = mapOf(
        "sqm" to "luci-app-sqm", "upnpd" to "luci-app-upnp", "ddns" to "luci-app-ddns", "https-dns-proxy" to "luci-app-https-dns-proxy",
        "banip" to "luci-app-banip",
    )

    fun install(vararg names: String) {
        for (name in names) {
            (listOf(name) + deps[name].orEmpty()).forEach { installed[it] = "1.0" }
            defaults(name)
        }
    }

    /** Lo que deja cada paquete en /etc/config al instalarse, como los reales. */
    private fun defaults(name: String) {
        val pkgs = listOf(name) + deps[name].orEmpty()
        if ("sqm-scripts" in pkgs && fake.committed["eth1"] == null) {
            fake.section(
                "eth1", "queue", "enabled" to "0", "interface" to "eth1", "download" to "85000", "upload" to "10000",
                "qdisc" to "cake", "script" to "piece_of_cake.qos",
            )
        }
        if ("miniupnpd-nftables" in pkgs && fake.committed["config"] == null) {
            fake.section("config", "upnpd", "enabled" to "0", "enable_upnp" to "1", "enable_natpmp" to "1", "secure_mode" to "1")
        }
        if ("https-dns-proxy" in pkgs && fake.committed["cfg01doh"] == null) {
            val doh = "https-dns-proxy"
            fake.section("config", "main", "force_dns" to "1", "dnsmasq_config_update" to "*", config = doh)
            fake.section("cfg01doh", doh, "resolver_url" to "https://cloudflare-dns.com/dns-query", "listen_port" to "5053", config = doh)
            fake.section("cfg02doh", doh, "resolver_url" to "https://dns.google/dns-query", "listen_port" to "5054", config = doh)
            startDoh()
        }
        if ("banip" in pkgs && fake.committed["global"] == null) {
            fake.section(
                "global", "banip", "ban_enabled" to "0", "ban_autodetect" to "1",
                "ban_logterm" to listOf("Exit before auth from", "luci: failed login"), config = "banip",
            )
            val feeds = listOf("cinsscore", "country", "dshield", "feodo", "hagezi", "spamhaus", "threat", "tor")
            fake.files["/etc/banip/banip.feeds"] = feeds.joinToString(",", "{", "}") { "\"$it\":{\"rule\":\"feed 1\"}" }
        }
        if ("ddns-scripts" in pkgs && fake.committed["myddns_ipv4"] == null) {
            fake.section("global", "ddns", "upd_privateip" to "0", config = "ddns")
            fake.section("myddns_ipv4", "service", "enabled" to "0", "lookup_host" to "yourhost.example.com", "domain" to "yourhost.example.com")
        }
    }

    private fun ddnsEnabled(): List<String> =
        if ("ddns-scripts" !in installed) emptyList() else fake.committed
            .filter { (_, v) -> v[".type"]?.jsonPrimitive?.content == "service" && v["enabled"]?.jsonPrimitive?.content == "1" }
            .keys.toList()

    private fun ddnsRunning(): List<String> = if (oldRouter) ddnsStarted.toList() else ddnsEnabled()

    private fun wgInterfaces() = fake.committed.filter { (_, v) ->
        v[".type"]?.jsonPrimitive?.content == "interface" && v["proto"]?.jsonPrimitive?.content == "wireguard"
    }.keys

    private fun committedPeers(iface: String) = fake.committed.values
        .filter { it[".type"]?.jsonPrimitive?.content == "wireguard_$iface" }
        .map { it["public_key"]?.jsonPrimitive?.content.orEmpty() }.toSet()

    /** netifd levanta las interfaces nuevas (con los pares de ese momento) y quita las borradas. */
    private fun syncKernel() {
        if ("wireguard" !in protos || wgFails) {
            wgKernel.clear()
            return
        }
        val configured = wgInterfaces()
        wgKernel.keys.retainAll(configured)
        configured.filter { it !in wgKernel }.forEach {
            wgKernel[it] = committedPeers(it)
            wgUpAt[it] = fake.clock()
        }
    }

    private fun upnpRunning(): Boolean =
        "miniupnpd-nftables" in installed && fake.option("config", "enabled") == "1" && !upnpWontStart && !upnpStopped

    private fun handle(call: RecordedCall): Reply? {
        syncKernel()
        val a = call.args
        fun arg(key: String) = a[key]?.jsonPrimitive?.content
        return when (call.name) {
            "uci.get" -> settling.removeFirstOrNull() ?: aclFrom[arg("config")]?.let { pkg -> if (pkg in installed) null else accessDenied }
            "system.info" -> ok(
                """{"localtime":${fake.localTime},"uptime":100,"memory":{"total":${memory.first},"available":${memory.second}},""" +
                    """"root":{"total":102400,"free":71680,"used":30720,"avail":71680}}""",
            )
            "network.interface.dump" -> ok(buildJsonObject {
                putJsonArray("interface") {
                    fake.interfaces.forEach { (name, dev) ->
                        addJsonObject {
                            put("interface", name); put("up", true); put("device", dev); put("l3_device", dev)
                            putJsonArray("route") {
                                if (name.startsWith("wan")) addJsonObject { put("target", "0.0.0.0"); put("mask", 0) }
                            }
                            putJsonArray("ipv4-address") {
                                ipv4[name]?.let { addJsonObject { put("address", it); put("mask", 24) } }
                            }
                            putJsonArray("ipv6-address") {
                                ipv6[name].orEmpty().forEach { addJsonObject { put("address", it); put("mask", 64) } }
                            }
                            putJsonArray("ipv6-prefix-assignment") {
                                prefixLocal[name]?.let { local ->
                                    addJsonObject {
                                        put("address", local.substringBeforeLast(':') + ":"); put("mask", 64)
                                        putJsonObject("local-address") { put("address", local); put("mask", 64) }
                                    }
                                }
                            }
                        }
                    }
                    // Las interfaces WireGuard que netifd tiene levantadas, con su tiempo desde el último arranque.
                    wgKernel.keys.forEach { name ->
                        addJsonObject {
                            put("interface", name); put("up", true); put("l3_device", name)
                            put("uptime", (fake.clock() - (wgUpAt[name] ?: 0L)) / 1000)
                        }
                    }
                }
            }.toString())
            "network.get_proto_handlers" -> if (unresponsiveCalls > 0) {
                unresponsiveCalls--
                Reply.NetworkError
            } else {
                ok(buildJsonObject { protos.forEach { putJsonObject(it) {} } }.toString())
            }
            "log.read" -> if (log.isEmpty()) null else ok(
                buildJsonObject {
                    putJsonArray("log") { log.forEach { (msg, time) -> addJsonObject { put("msg", msg); put("time", time) } } }
                }.toString(),
            )
            "file.exec" -> if (arg("command") == "/usr/sbin/nft") {
                banipLists?.let { ok(buildJsonObject { put("code", 0); put("stdout", banipRuleset(it).toString()) }.toString()) }
            } else if (arg("command") == "/usr/bin/nslookup" && "wrtc-threat-sites.test" in a["params"].toString()) {
                ok(sitesAnswer())
            } else if (arg("command") != "/sbin/ifup") null else {
                val iface = a["params"]!!.jsonArray.first().jsonPrimitive.content
                ifups += iface
                if (iface in wgInterfaces() && "wireguard" in protos && !wgFails) {
                    wgKernel[iface] = committedPeers(iface)
                    wgUpAt[iface] = fake.clock()
                }
                ok("""{"code":0}""")
            }
            "luci.setInitAction", "rc.init" -> if (noSetInitAction && call.name == "luci.setInitAction") accessDenied else {
                initActions += "${arg("name")} ${arg("action")}"
                if (arg("name") == "ddns" && arg("action") in setOf("start", "restart")) ddnsStarted = ddnsEnabled().toSet()
                if (arg("name") == "ddns" && arg("action") == "stop") ddnsStarted = emptySet()
                if (arg("name") == "network" && arg("action") == "restart" && "wireguard-tools" in installed) protos += "wireguard"
                if (arg("name") == "banip") {
                    // Con setInitAction, su script le pregunta a rpcd, que está parado ejecutándolo: ubus corta a los 30 s.
                    if (call.name == "luci.setInitAction") return status(UBUS_TIMEOUT)
                    banip(arg("action"))
                }
                if (arg("name") == "https-dns-proxy") when (arg("action")) {
                    "start", "restart" -> startDoh()
                    "stop" -> stopDoh()
                }
                if (arg("name") == "miniupnpd") when (arg("action")) {
                    "start", "restart" -> upnpStopped = false
                    "stop" -> upnpStopped = true
                }
                if (arg("name") == "banip" && lostReplies.remove(arg("action"))) Reply.NetworkError else if (call.name == "rc.init") ok() else ok("""{"result":true}""")
            }
            "service.list" -> if (oldRouter) accessDenied else when (arg("name")) {
                "miniupnpd" -> ok(buildJsonObject {
                    if ("miniupnpd-nftables" in installed) putJsonObject("miniupnpd") {
                        putJsonObject("instances") { if (upnpRunning()) putJsonObject("instance1") { put("running", true) } }
                    }
                }.toString())
                // ddns: una instancia de procd por servicio activado, con el nombre de su sección.
                "ddns" -> ok(buildJsonObject {
                    if ("ddns-scripts" in installed) putJsonObject("ddns") {
                        putJsonObject("instances") { ddnsRunning().forEach { putJsonObject(it) { put("running", true) } } }
                    }
                }.toString())
                else -> null
            }
            "luci.ddns.get_services_status" -> if ("luci-app-ddns" !in installed) missingObject else ok(buildJsonObject {
                val running = ddnsRunning()
                fake.committed.filter { (_, v) -> v[".type"]?.jsonPrimitive?.content == "service" }.keys.forEach { name ->
                    putJsonObject(name) {
                        if (name in running) { put("pid", 1234); put("last_update", "2026-11-05 18:08") }
                        put("next_update", if (name in running) "Verify" else "Disabled")
                    }
                }
            }.toString())
            "luci.ddns.get_services_log" -> if ("luci-app-ddns" !in installed) missingObject else
                ok(buildJsonObject { put("result", ddnsLog ?: "File not found or empty") }.toString())
            "luci.upnp.get_status" -> if ("luci-app-upnp" !in installed) missingObject else ok(buildJsonObject {
                putJsonArray("rules") {
                    upnpRules.forEach { r ->
                        addJsonObject {
                            r.forEach { (k, v) -> if (v is Number) put(k, v) else put(k, v.toString()) }
                        }
                    }
                }
            }.toString())
            "luci.upnp.delete_rule" -> if ("luci-app-upnp" !in installed) missingObject else {
                val token = arg("token")!!
                deletedRules += token
                upnpRules.removeAll { it["num"].toString() == token }
                ok("""{"result":"OK"}""")
            }
            // Como `wg show all dump`: las interfaces WireGuard que netifd levantó con su configuración.
            "luci.wireguard.getWgInstances" -> if ("luci-proto-wireguard" !in installed) missingObject else ok(buildJsonObject {
                wgKernel.forEach { (dev, keys) ->
                    putJsonObject(dev) {
                        put("name", dev)
                        put("listen_port", fake.option(dev, "listen_port") ?: "0")
                        putJsonArray("peers") {
                            keys.forEach { key ->
                                addJsonObject {
                                    put("public_key", key)
                                    put("latest_handshake", "${wgHandshakes[dev]?.get(key) ?: 0}")
                                    put("transfer_rx", "1000"); put("transfer_tx", "2000")
                                }
                            }
                        }
                    }
                }
            }.toString())
            "luci.wireguard.generateKeyPair" -> if ("luci-proto-wireguard" !in installed) missingObject else {
                val priv = X25519.generatePrivateKey()
                ok("""{"keys":{"priv":"$priv","pub":"${X25519.publicKey(priv)}"}}""")
            }
            else -> if (call.target == "cgi-exec") cgi(call.method) else null
        }
    }

    /** Los dos scripts de LuCI con sus ACL: lo que no encaja da 403, lo que no existe 404. */
    private fun cgi(line: String): Reply {
        commands += line
        val parts = line.split(' ')
        val script = parts.first()
        val args = parts.drop(1)
        val wanted = tool ?: return Reply.Raw(403, "Access to command denied by ACL")
        if (script != wanted.script) {
            return if (script in PackageTool.entries.map { it.script }) Reply.Raw(404, "Executable not found")
            else Reply.Raw(403, "Access to command denied by ACL")
        }
        val action = args.firstOrNull()
        // ACL de 22.03/23.05: "update *" (con algún argumento); 24.10+: "update" a secas.
        val allowed = when (action) {
            "list-installed" -> args.size == 1
            "update" -> if (wanted == PackageTool.Opkg) args.size >= 2 else args.size == 1
            "install" -> args.size >= 2
            else -> false
        }
        if (!allowed) return Reply.Raw(403, "Access to command denied by ACL")
        return when (action) {
            "list-installed" -> Reply.Raw(200, if (brokenListing) "" else if (opkgStatusFormat) opkgStatus() else apkJson())
            "update" -> Reply.Raw(200, """{ "code": 0, "stdout": "OK: 11212 distinct packages available" }""")
            else -> {
                val pkgs = args.drop(1).filter { !it.startsWith("-") }
                installFailure?.let { return Reply.Raw(200, """{ "code": 1, "stderr": ${kotlinx.serialization.json.JsonPrimitive(it)} }""") }
                install(*pkgs.toTypedArray())
                Reply.Raw(200, """{ "code": 0, "stdout": "OK" }""")
            }
        }
    }

    private fun apkJson() = installed.entries.joinToString(",\n", "[\n", "\n]") { (n, v) ->
        """  { "package": "$n-$v", "name": "$n", "version": "$v", "description": "x" }"""
    }

    private fun opkgStatus() = installed.entries.joinToString("\n\n") { (n, v) ->
        "Package: $n\nVersion: $v\nDepends: libc\nStatus: install user installed\nArchitecture: x86_64\nInstalled-Time: 1"
    } + "\n\nPackage: old-thing\nVersion: 1\nStatus: deinstall ok not-installed\n"
}

/** UBUS_STATUS_TIMEOUT */
private const val UBUS_TIMEOUT = 7
