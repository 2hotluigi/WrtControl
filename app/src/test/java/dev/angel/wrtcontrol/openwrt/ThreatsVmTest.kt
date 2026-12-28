package dev.angel.wrtcontrol.openwrt

import dev.angel.wrtcontrol.data.RouterAddress
import dev.angel.wrtcontrol.ubus.Credentials
import dev.angel.wrtcontrol.ubus.UbusClient
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * La protección contra amenazas (banIP) contra un OpenWrt de verdad, solo en una VM de QEMU con
 * internet: la instala, la enciende con las listas públicas, comprueba con el cliente de pruebas que
 * corta una dirección de una lista y deja pasar lo demás, la apaga y lo deja todo como estaba.
 *
 *   set WRTCONTROL_VM=192.168.56.2
 *   gradlew testDebugUnitTest --tests "*ThreatsVmTest*" --rerun
 */
class ThreatsVmTest {

    private val vm: String? = System.getenv("WRTCONTROL_VM")
    private val sshOptions = System.getenv("WRTCONTROL_SSH_OPTS")?.split(' ')?.filter { it.isNotBlank() }.orEmpty()
    private val password: String = System.getenv("WRTCONTROL_PASSWORD").orEmpty()

    private fun ssh(command: String): String {
        val process = ProcessBuilder(listOf("ssh", "-o", "BatchMode=yes") + sshOptions + listOf("root@$vm", "sh", "-s"))
            .redirectErrorStream(true).start()
        process.outputStream.bufferedWriter().use { it.write(command) }
        val out = process.inputStream.bufferedReader().readText()
        process.waitFor(2, TimeUnit.MINUTES)
        return out.trim()
    }

    private fun client(): UbusClient {
        val http = OkHttpClient.Builder().callTimeout(10, TimeUnit.MINUTES).build()
        return UbusClient(RouterAddress.endpoint(vm!!), http, Credentials("root", password))
    }

    /** Pide http://[host] desde el cliente de pruebas de la LAN (tools/vm/netns-client.sh). */
    private fun clientOpens(host: String) =
        ssh("/usr/libexec/ip-full netns exec wrtc_client wget -T 15 -q -O /dev/null http://$host/ && echo bien").endsWith("bien")

    @Test
    fun `corta una direccion de las listas, deja pasar lo demas y se apaga`(): Unit = runBlocking {
        assumeTrue("Define WRTCONTROL_VM para probar contra un router", vm != null)
        assumeTrue("Solo en una VM de QEMU", "QEMU" in ssh("cat /sys/class/dmi/id/sys_vendor 2>/dev/null"))
        assumeTrue("Falta el cliente de pruebas", "wrtc_client" in ssh("/usr/libexec/ip-full netns list"))
        // El cliente comparte el resolv.conf del router (127.0.0.1): se le da el DNS de la LAN.
        ssh("mkdir -p $CLIENT_ETC; echo nameserver $(uci get network.lan.ipaddr | cut -d/ -f1) > $CLIENT_ETC/resolv.conf")
        // En la CI siempre hay internet: saltarse la prueba allí la daría por buena sin hacerla.
        val online = (1..ONLINE_TRIES).any { clientOpens(GOOD_SITE) }
        if (System.getenv("CI") != null) assertTrue("la VM no tiene internet", online) else assumeTrue("La VM necesita internet", online)
        val crontab = ssh("cat /etc/crontabs/root 2>/dev/null")
        val api = ThreatsApi(client())
        // Antes del try: lo que no puso la prueba no se borra al acabar.
        assumeTrue("banIP ya está instalado", api.read() is ThreatGuard.Missing)
        try {
            api.install()
            assertEquals(ThreatGuard.Ready(on = false, counters = null), api.read())

            try {
                api.set(true)
            } catch (e: Exception) {
                throw AssertionError("No se encendió. En el router:\n" + ssh(DIAGNOSE), e)
            }
            var guard = api.read() as ThreatGuard.Ready
            for (i in 1..LOAD_WAIT_SECONDS) {
                if ("hagezi" in guard.counters?.lists.orEmpty()) break
                delay(1_000)
                guard = api.read() as ThreatGuard.Ready
            }
            assertTrue("listas cargadas: $guard", guard.on && "hagezi" in guard.counters!!.lists)
            // En 24.10, sin la tarjeta de red apuntada, cada lista se cargaba dos veces a la vez y esta salía vacía.
            assertFalse("hagezi se carga una sola vez", "skip empty feed 'hagezi" in ssh("logread -e banIP-"))
            assertTrue(THREATS_CRON_MARK in ssh("cat /etc/crontabs/root"))

            val bad = ssh("nft list set inet banIP hagezi.v4 | tr -s ', \\t' '\\n' | grep -E '^[0-9]+(\\.[0-9]+){3}$' | sed -n 5p")
            assertTrue("una dirección de la lista: $bad", bad.count { it == '.' } == 3)
            assertFalse("la corta", clientOpens(bad))
            assertTrue("deja pasar lo demás", clientOpens(GOOD_SITE))
            assertTrue((api.read() as ThreatGuard.Ready).counters!!.outgoing > 0)
            if (ssh("uci get banip.global.ban_logoutbound") == "1") {
                assertTrue("queda apuntado quién fue", "DST=$bad" in ssh("logread | grep banIP/outbound"))
            }

            checkPermits(bad)

            // Un puerto de WireGuard nuevo queda abierto en las reglas, también con banIP recién encendido.
            ssh(
                "uci set network.wrtc_test=interface; uci set network.wrtc_test.proto=wireguard; " +
                    "uci set network.wrtc_test.disabled=1; uci set network.wrtc_test.listen_port=$VPN_PORT; uci commit network",
            )
            api.set(true)
            api.syncVpnPorts()
            assertTrue("$VPN_PORT" in ssh("nft list chain inet banIP wan-input"))
            assertFalse("no mira quién falla la contraseña", "log service (" in ssh("logread -e banIP-"))

            api.set(false)
            assertEquals(ThreatGuard.Ready(on = false, counters = null), api.read())
            assertFalse("banIP" in ssh("nft list tables"))
            assertFalse(THREATS_CRON_MARK in ssh("cat /etc/crontabs/root 2>/dev/null"))
            assertTrue(clientOpens(GOOD_SITE))
        } finally {
            ssh(
                "uci -q delete network.wrtc_test; uci commit network; rm -rf $CLIENT_ETC; /etc/init.d/banip stop; /etc/init.d/banip disable;" +
                    "(apk del luci-app-banip banip || opkg remove luci-app-banip banip) >/dev/null 2>&1;" +
                    "rm -rf /etc/config/banip* /etc/banip /tmp/banIP-*;" +
                    (if (crontab.isEmpty()) ": >" else "printf '%s\\n' '${crontab.replace("'", "'\\''")}' >") + " /etc/crontabs/root; /etc/init.d/cron restart",
            )
        }
    }

    /** Permitir [bad] la deja pasar (ya no se apunta ningún bloqueo), y quitarlo la vuelve a cortar. */
    private suspend fun checkPermits(bad: String) {
        val permits = ThreatPermitsApi(client())
        val activity = permits.read()!!
        if (!activity.recorded) return // 24.10: no se ofrece (ver ThreatPermitsApi)
        val block = activity.blocks.single { it.destination == bad }
        assertEquals(ThreatList.Hagezi, block.list)
        assertTrue("MAC del cliente: $block", block.mac != null && 80 in block.ports)
        permits.allow(ThreatPermit(bad, untilNight = true))
        assertEquals(listOf(ThreatPermit(bad, untilNight = true)), permits.read()!!.permits)
        assertTrue("permitida", "elements" in ssh("nft get element inet banIP allowlist.v4 '{ $bad }'"))
        // Lo que hace la tarea de la madrugada: quita el permiso y recarga.
        ssh("eval \"$(grep $THREATS_CRON_MARK /etc/crontabs/root | cut -d' ' -f6-)\"")
        assertTrue(permits.read()!!.permits.isEmpty())

        permits.allow(ThreatPermit(bad, untilNight = false))
        permits.revoke(bad)
        assertFalse("elements" in ssh("nft get element inet banIP allowlist.v4 '{ $bad }' 2>/dev/null"))
        assertFalse("la vuelve a cortar", clientOpens(bad))
    }

    private companion object {
        const val LOAD_WAIT_SECONDS = 60

        /** No openwrt.org: a las máquinas de la CI les tarda más de 5 s en contestar. */
        const val GOOD_SITE = "downloads.openwrt.org"
        const val ONLINE_TRIES = 3

        /** Cómo está banIP y cuánto tarda en contestar, para entender un fallo en la CI. */
        const val DIAGNOSE = "date; ls -la /var/run/banIP; cat /var/run/banIP/banIP.runtime.json; uci show banip; uci changes;" +
            "ps w | grep -v '\\[' | tail -40; time /etc/init.d/banip running; echo running=\$?; /etc/init.d/banip enabled; echo enabled=\$?;" +
            "time nft --terse --json list ruleset | wc -c; logread | grep -iv 'dnsmasq\\|dropbear' | tail -40"
        const val VPN_PORT = 51899
        const val CLIENT_ETC = "/etc/netns/wrtc_client"
    }
}
