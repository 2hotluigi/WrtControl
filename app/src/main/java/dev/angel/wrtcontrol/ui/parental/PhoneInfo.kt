package dev.angel.wrtcontrol.ui.parental

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.provider.Settings
import java.net.Inet4Address

/**
 * IPv4 de este teléfono en la red activa. Android no da su MAC (y la de la Wi-Fi suele ser
 * aleatoria), pero el router sí la conoce: coincidiendo la IP se marca "Este teléfono".
 */
fun phoneAddresses(context: Context): Set<String> {
    val cm = context.getSystemService(ConnectivityManager::class.java) ?: return emptySet()
    val network = cm.activeNetwork ?: return emptySet()
    val props = cm.getLinkProperties(network) ?: return emptySet()
    return props.linkAddresses.mapNotNull { (it.address as? Inet4Address)?.hostAddress }.toSet()
}

/**
 * La puerta de enlace de la red de casa en la que está el teléfono (por Wi-Fi o por cable): casi
 * siempre, el router. null con datos móviles o una VPN, donde la puerta de enlace no es ningún
 * router de casa.
 */
fun homeGateway(context: Context): String? = homeLink(context)?.second

/** ¿Está el teléfono en el Wi-Fi de la red cuya puerta de enlace es [router]? */
fun onWifiBehind(context: Context, router: String): Boolean {
    val (wifi, gateway) = homeLink(context) ?: return false
    return wifi && gateway == router
}

/**
 * El Wi-Fi al que está conectado el teléfono, mientras no se desconecte: Android da un número nuevo
 * a cada conexión, y con el de arranques no se repite al reiniciar. null si no está en un Wi-Fi.
 */
fun wifiNetwork(context: Context): String? {
    val cm = context.getSystemService(ConnectivityManager::class.java)
    val network = cm?.activeNetwork
    val capabilities = network?.let(cm::getNetworkCapabilities)
    val wifi = capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true &&
        !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
    val boots = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, 0)
    return if (wifi) "$boots:${network.networkHandle}" else null
}

/** Si el teléfono está en una red de casa: si es por Wi-Fi, y su puerta de enlace. */
private fun homeLink(context: Context): Pair<Boolean, String>? {
    val cm = context.getSystemService(ConnectivityManager::class.java)
    val network = cm?.activeNetwork
    val capabilities = network?.let(cm::getNetworkCapabilities)
    val home = capabilities != null && !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
        (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
    val routes = if (home) cm.getLinkProperties(network)?.routes.orEmpty() else emptyList()
    val gateway = routes.firstOrNull { it.isDefaultRoute && it.gateway is Inet4Address }?.gateway?.hostAddress
    return gateway?.let { (capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) to it }
}
