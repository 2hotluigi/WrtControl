package dev.angel.wrtcontrol.openwrt

import dev.angel.wrtcontrol.data.RouterAddress
import dev.angel.wrtcontrol.ubus.Credentials
import dev.angel.wrtcontrol.ubus.UbusClient
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * Que el router recupere internet solo, contra un OpenWrt de verdad y solo en una VM de QEMU con
 * internet: lo enciende, deja la WAN colgada (sin dirección ni ruta) como si llevara 10 minutos así
 * y comprueba que cron reinicia la conexión, que vuelve y que el corte queda apuntado. Luego lo
 * apaga sin dejar rastro.
 *
 *   set WRTCONTROL_VM=192.168.56.2
 *   gradlew testDebugUnitTest --tests "*RecoveryVmTest*" --rerun
 */
class RecoveryVmTest {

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

    private fun online() = ssh("wget -q -T 15 -O /dev/null https://downloads.openwrt.org/ && echo bien") == "bien"

    @Test
    fun `reinicia la conexion colgada, apunta el corte y se apaga`(): Unit = runBlocking {
        assumeTrue("Define WRTCONTROL_VM para probar contra un router", vm != null)
        assumeTrue("Solo en una VM de QEMU", "QEMU" in ssh("cat /sys/class/dmi/id/sys_vendor 2>/dev/null"))
        // En la CI siempre hay internet: saltarse la prueba allí la daría por buena sin hacerla.
        val online = (1..ONLINE_TRIES).any { online() }
        if (System.getenv("CI") != null) assertTrue("la VM no tiene internet", online) else assumeTrue("La VM necesita internet", online)
        val http = OkHttpClient.Builder().callTimeout(2, TimeUnit.MINUTES).build()
        val api = RecoveryApi(UbusClient(RouterAddress.endpoint(vm!!), http, Credentials("root", password)))
        val before = ssh("cat /etc/config/system /etc/crontabs/root 2>/dev/null")
        // Igual: si el router no dejara leerlo, la prueba tiene que decirlo.
        val start = api.read()
        if (System.getenv("CI") != null) assertEquals(Recovery(on = false), start) else assumeTrue("Ya está encendido", start == Recovery(on = false))
        try {
            // Restos de otra vez: no son un corte.
            ssh("mkdir -p $DIR; echo 1 > $DIR/since")
            api.set(true)
            assertTrue("sabe que hay internet", ssh("sh $RECOVER_SCRIPT probe").startsWith("si"))
            assertEquals(Recovery(on = true), api.read())
            assertTrue("sabe por dónde se sale: ${ssh("cat $DIR/wan")}", ssh("cat $DIR/wan").startsWith("wan"))

            // Con su cerrojo, para no cruzarse con una vuelta de cron que ya haya visto internet.
            ssh(
                "until mkdir $DIR/lock 2>/dev/null; do sleep 1; done; D=\$(ubus call network.interface.wan status | jsonfilter -e @.l3_device);" +
                    "ip addr flush dev \$D; echo \$((\$(cut -d. -f1 /proc/uptime) - $HUNG_SECONDS)) > $DIR/since; rmdir $DIR/lock",
            )
            assertTrue("se quedó sin internet", ssh("ip -4 route show default").isEmpty())
            var outages = emptyList<Outage>()
            for (i in 1..WAIT_SECONDS) {
                outages = api.read()!!.outages
                if (outages.isNotEmpty()) break
                delay(1_000)
            }
            val outage = outages.singleOrNull() ?: throw AssertionError("sin apuntar. " + ssh("logread -e wrtcontrol; ls $DIR; ifstatus wan"))
            assertEquals(1, outage.restarts)
            assertTrue("$outage", outage.afterRestart && outage.end - outage.start in HUNG_SECONDS..HUNG_SECONDS + WAIT_SECONDS)
            assertTrue("vuelve a haber internet", online())

            api.set(false)
            assertEquals(Recovery(on = false), api.read())
            assertEquals(before, ssh("cat /etc/config/system /etc/crontabs/root 2>/dev/null"))
            // Lo de la memoria lo borra la próxima vuelta... que ya no llega: no hace nada.
            assertTrue("sin rastro", ssh("ls -d $RECOVER_SCRIPT 2>/dev/null").isEmpty())
        } finally {
            ssh(
                "uci -q delete system.$RECOVER_MARK; uci commit system; sed -i '/$RECOVER_MARK/d' /etc/crontabs/root;" +
                    "/etc/init.d/cron restart; rm -rf $RECOVER_SCRIPT $DIR; ubus call network.interface.wan up",
            )
        }
    }

    private companion object {
        const val DIR = "/tmp/wrtc-recover"
        const val ONLINE_TRIES = 3
        const val HUNG_SECONDS = 600
        const val WAIT_SECONDS = 180
    }
}
