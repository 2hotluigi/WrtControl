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
import dev.angel.wrtcontrol.addons.Addon
import dev.angel.wrtcontrol.addons.AddonStatus
import dev.angel.wrtcontrol.data.RelayConfig
import dev.angel.wrtcontrol.data.RelayLink
import dev.angel.wrtcontrol.openwrt.DnsChoice
import dev.angel.wrtcontrol.openwrt.DnsProtocol
import dev.angel.wrtcontrol.openwrt.DnsProvider
import dev.angel.wrtcontrol.openwrt.Interception
import dev.angel.wrtcontrol.openwrt.InternetDns
import dev.angel.wrtcontrol.openwrt.Outage
import dev.angel.wrtcontrol.openwrt.Recovery
import dev.angel.wrtcontrol.openwrt.ThreatActivity
import dev.angel.wrtcontrol.openwrt.ThreatBlock
import dev.angel.wrtcontrol.openwrt.ThreatCounters
import dev.angel.wrtcontrol.openwrt.ThreatGuard
import dev.angel.wrtcontrol.openwrt.ThreatList
import dev.angel.wrtcontrol.openwrt.ThreatPermit
import dev.angel.wrtcontrol.openwrt.ThreatSites
import dev.angel.wrtcontrol.txt
import dev.angel.wrtcontrol.ui.addons.AddonCard
import dev.angel.wrtcontrol.ui.addons.DnsCardContent
import dev.angel.wrtcontrol.ui.addons.InterceptionCheck
import dev.angel.wrtcontrol.ui.addons.RecoveryCardContent
import dev.angel.wrtcontrol.ui.addons.RelayCardContent
import dev.angel.wrtcontrol.ui.addons.RelayCheck
import dev.angel.wrtcontrol.ui.addons.SitesNoticeDialog
import dev.angel.wrtcontrol.ui.addons.ThreatActivityCard
import dev.angel.wrtcontrol.ui.addons.ThreatSitesCardContent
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
    fun `amenazas bloqueadas y permitidas`() = both("amenazas-bloqueadas") {
        val tablet = "02:00:00:00:00:01"
        val blocks = listOf(
            ThreatBlock(tablet, "192.168.1.20", "203.0.113.7", ThreatList.Hagezi, setOf(443), times = 12, last = 3),
            ThreatBlock("02:00:00:00:00:02", "192.168.1.31", "198.51.100.24", ThreatList.Feodo, setOf(8443), times = 2, last = 2),
            ThreatBlock(null, "10.99.0.2", "198.51.100.80", ThreatList.Spamhaus, setOf(53), times = 1, last = 1),
        )
        val permits = listOf(ThreatPermit("203.0.113.90", untilNight = true), ThreatPermit("203.0.113.91", untilNight = false))
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            ThreatActivityCard(ThreatActivity(true, blocks, permits), mapOf(tablet to "Tablet de Lucia"), enabled = true, onAllow = {}, onRevoke = {})
            ThreatActivityCard(ThreatActivity(true, emptyList(), emptyList()), emptyMap(), enabled = true, onAllow = {}, onRevoke = {})
        }
    }

    @Test
    fun `recuperar internet`() = both("recuperar-internet") {
        val outages = listOf(
            Outage(1_798_419_600, 1_798_420_020, restarts = 1, afterRestart = true),
            Outage(1_798_300_800, 1_798_309_500, restarts = 4, afterRestart = false),
            Outage(1_798_203_000, 1_798_203_240, restarts = 0, afterRestart = false),
        )
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            RecoveryCardContent(Recovery(on = true, outages), enabled = true, onChange = {})
            RecoveryCardContent(Recovery(on = false), enabled = true, onChange = {})
        }
    }

    @Test
    fun `recuperar internet, durante un corte`() = both("recuperar-internet-corte") {
        Column(Modifier.padding(16.dp)) {
            RecoveryCardContent(Recovery(on = true, downSince = 1_798_419_600), enabled = true, onChange = {})
        }
    }

    @Test
    fun `funciones por resultado`() = both("funciones-por-resultado") {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            for (addon in Addon.entries) {
                AddonCard(addon, AddonStatus.Missing, canInstall = true, busy = false, onInstall = {}, onFinish = {}) {}
            }
        }
    }

    @Test
    fun `sitios peligrosos`() = both("sitios-peligrosos") {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            for (sites in listOf(ThreatSites.Ready(true, sites = 125_188, listOf("ejemplo.com")), ThreatSites.Ready(false, null, emptyList()))) {
                ThreatSitesCardContent(sites, enabled = true, onChange = {}, onAdd = {}, onRevoke = {})
            }
        }
    }

    @Test
    fun `sitios peligrosos, aviso al encender`() = both("sitios-peligrosos-aviso") {
        SitesNoticeDialog(onDismiss = {}, onConfirm = {})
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
    fun `proteccion contra amenazas sin una lista`() = both("proteccion-amenazas-falta-lista") {
        val guard = ThreatGuard.Ready(on = true, ThreatCounters(setOf("spamhaus"), outgoing = 0, incoming = 52), missing = setOf("hagezi"))
        Column(Modifier.padding(16.dp)) {
            ThreatsCardContent(guard, progress = null, enabled = true, canInstall = true, onChange = {}, onInstall = {})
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
