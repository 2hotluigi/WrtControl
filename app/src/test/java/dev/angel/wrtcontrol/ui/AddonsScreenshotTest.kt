package dev.angel.wrtcontrol.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import dev.angel.wrtcontrol.R
import dev.angel.wrtcontrol.data.RelayConfig
import dev.angel.wrtcontrol.data.RelayLink
import dev.angel.wrtcontrol.openwrt.DnsChoice
import dev.angel.wrtcontrol.openwrt.DnsProtocol
import dev.angel.wrtcontrol.openwrt.DnsProvider
import dev.angel.wrtcontrol.openwrt.Interception
import dev.angel.wrtcontrol.openwrt.InternetDns
import dev.angel.wrtcontrol.openwrt.ThreatCounters
import dev.angel.wrtcontrol.openwrt.ThreatGuard
import dev.angel.wrtcontrol.txt
import dev.angel.wrtcontrol.ui.addons.DnsCardContent
import dev.angel.wrtcontrol.ui.addons.InterceptionCheck
import dev.angel.wrtcontrol.ui.addons.RelayCardContent
import dev.angel.wrtcontrol.ui.addons.RelayCheck
import dev.angel.wrtcontrol.ui.addons.ThreatsCardContent
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Capturas de las tarjetas de Funciones del router, como las de [ScreenshotTest]. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "es-w360dp-h800dp-xhdpi")
class AddonsScreenshotTest {

    private fun capture(name: String, dark: Boolean, content: @Composable () -> Unit) {
        captureRoboImage("src/test/screenshots/$name-${if (dark) "oscuro" else "claro"}.png", roborazziOptions = options) {
            WrtTheme(dark = dark) { Surface(color = MaterialTheme.colorScheme.background) { content() } }
        }
    }

    /** Windows y Linux no suavizan las letras exactamente igual: se tolera hasta un 1 % de la imagen. */
    private val options = RoborazziOptions(compareOptions = RoborazziOptions.CompareOptions(changeThreshold = 0.01f))

    private fun both(name: String, content: @Composable () -> Unit) {
        capture(name, dark = false, content)
        capture(name, dark = true, content)
    }

    @Test
    fun `servidor intermedio`() = both("servidor-intermedio") {
        val config = RelayConfig("Router|aa", "relay.example.org", 443, "ssh-ed25519 AAAA", "abcde12345", "", 443, "00")
        val offer = RelayLink("relay.example.org", 443, "ZS89-NS4T-TKTB", "SHA256:" + "a".repeat(43))
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            RelayCardContent(null, offer, viaRelay = false, available = true, busy = false, check = null, onEnable = {}, onDismiss = {}, onCheck = {}, onRemove = {})
            RelayCardContent(config, null, viaRelay = false, available = true, busy = false, check = RelayCheck.Ok, onEnable = {}, onDismiss = {}, onCheck = {}, onRemove = {})
        }
    }

    @Test
    fun `dns de internet`() = both("dns-internet") {
        Column(Modifier.padding(16.dp)) {
            DnsCardContent(
                InternetDns(DnsChoice.Provider(DnsProvider.Cloudflare, DnsProtocol.Https), dohInstalled = true),
                progress = null,
                check = InterceptionCheck.Done(Interception.NotIntercepted),
                enabled = true,
                canInstall = true,
                onChange = {},
                onInstallDoh = {},
                onCheck = {},
            )
        }
    }

    @Test
    fun `proteccion contra amenazas`() = both("proteccion-amenazas") {
        val counters = ThreatCounters(setOf("feodo", "hagezi"), outgoing = 12, incoming = 3480)
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            for (guard in listOf(ThreatGuard.Missing(fits = true), ThreatGuard.Ready(on = true, counters))) {
                ThreatsCardContent(guard, progress = null, enabled = true, canInstall = true, onChange = {}, onInstall = {})
            }
        }
    }

    @Test
    fun `proteccion contra amenazas, otros casos`() = both("proteccion-amenazas-casos") {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            for (guard in listOf(ThreatGuard.Ready(on = true, counters = null), ThreatGuard.Foreign(on = true, null), ThreatGuard.LowMemory)) {
                ThreatsCardContent(guard, progress = null, enabled = true, canInstall = true, onChange = {}, onInstall = {})
            }
        }
    }

    @Test
    fun `servidor intermedio fuera de casa`() = both("servidor-intermedio-fuera") {
        val config = RelayConfig("Router|aa", "relay.example.org", 443, "ssh-ed25519 AAAA", "abcde12345", "", 443, "00")
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            RelayCardContent(
                config, null, viaRelay = true, available = true, busy = false,
                check = RelayCheck.Failed(txt(R.string.relay_error_router_offline)), onEnable = {}, onDismiss = {}, onCheck = {}, onRemove = {},
            )
            RelayCardContent(null, null, viaRelay = false, available = true, busy = false, check = null, onEnable = {}, onDismiss = {}, onCheck = {}, onRemove = {})
        }
    }
}
