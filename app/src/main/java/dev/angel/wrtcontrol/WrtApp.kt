package dev.angel.wrtcontrol

import android.app.Application
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.SystemClock
import dev.angel.wrtcontrol.data.AppSettings
import dev.angel.wrtcontrol.data.Connection
import dev.angel.wrtcontrol.data.OkHttpDdns
import dev.angel.wrtcontrol.data.PinnedTrust
import dev.angel.wrtcontrol.data.RouterRepository
import dev.angel.wrtcontrol.data.RouterStore
import dev.angel.wrtcontrol.data.RouterTransport
import dev.angel.wrtcontrol.data.SecretBox
import dev.angel.wrtcontrol.data.outsideNetwork
import dev.angel.wrtcontrol.data.relayClient
import dev.angel.wrtcontrol.data.tunnelEngine
import dev.angel.wrtcontrol.openwrt.VendorTable
import dev.angel.wrtcontrol.ui.userMessage
import dev.angel.wrtcontrol.ui.widget.forgetWidgets
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

class WrtApp : Application() {

    /** Ámbito de la app: vive mientras viva el proceso. */
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    lateinit var repository: RouterRepository
        private set

    lateinit var settings: AppSettings
        private set

    /** De qué fabricante es cada prefijo de MAC; va dentro de la app y se lee al usarla. */
    val vendors = VendorTable { assets.open("oui.txt") }

    override fun onCreate() {
        super.onCreate()
        val connectivity = getSystemService(ConnectivityManager::class.java)
        val relayClient = relayClient()
        val transport = RouterTransport(
            tunnelEngine(),
            // En Wi-Fi o cable el router puede estar en esta red: primero se prueba su IP de casa.
            onLocalNetwork = {
                val caps = connectivity?.getNetworkCapabilities(connectivity.activeNetwork)
                caps == null || caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
            },
            relayEngine = relayClient,
        )
        // Con el acceso por el relay, HTTPS con el certificado del router fijado (ver PinnedTls.kt).
        val trust = PinnedTrust { transport.relay.config?.certSha256 }
        val http = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(30, TimeUnit.SECONDS)
            .connectionPool(transport.pool)
            .socketFactory(transport.socketFactory)
            .dns(transport.dns)
            .addInterceptor(transport.interceptor)
            .sslSocketFactory(trust.socketFactory, trust)
            .hostnameVerifier(trust.hostnameVerifier)
            .build()
        // Directo a internet, sin el túnel: para el proveedor del DNS dinámico.
        val direct = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .build()
        repository = RouterRepository(
            appScope,
            RouterStore(this, SecretBox()),
            http,
            transport,
            OkHttpDdns(direct),
            outsideNetwork(connectivity),
            describe = { it.userMessage() },
            // Cuenta también el tiempo con el teléfono dormido: al volver, lo leído se sabe viejo.
            clock = SystemClock::elapsedRealtime,
        )
        // Con el túnel puesto: quitarlo si lleva un rato sin usarse o si ya no contesta el router.
        appScope.launch(Dispatchers.IO) {
            while (true) {
                delay(15_000)
                transport.stopIfIdle()
                transport.checkAlive()
            }
        }
        settings = AppSettings(this)
        // Al salir, nada de esa casa se queda en los widgets, aunque se entre enseguida en otro router.
        appScope.launch { repository.state.collect { if (it is Connection.SignedOut) forgetWidgets(this@WrtApp) } }
        appScope.launch { repository.restore() }
    }
}
