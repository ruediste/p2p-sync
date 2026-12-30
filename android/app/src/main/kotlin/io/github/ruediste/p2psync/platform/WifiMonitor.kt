package io.github.ruediste.p2psync.platform

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import io.github.ruediste.p2psync.P2pSyncApp
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Finds out whether this phone is in a network in which other devices can be found. */
class WifiMonitor(private val app: P2pSyncApp, private val onAddressesChanged: () -> Unit) {
    enum class Status {
        AVAILABLE,

        /** Neither a Wi-Fi nor an Ethernet connection. */
        NOT_CONNECTED,

        /** The user does not want to use networks with limited data. */
        METERED,

        /** The user has not allowed the access to the local network. */
        NOT_PERMITTED
    }

    private class Connection(var unmetered: Boolean, var addresses: Set<String>)

    private val connections = HashMap<Network, Connection>()
    private val mutableStatus = MutableStateFlow(Status.NOT_CONNECTED)
    val status: StateFlow<Status> = mutableStatus

    init {
        val manager = app.getSystemService(ConnectivityManager::class.java)
        // known immediately, as the callback could arrive after a sync window was started
        @Suppress("DEPRECATION")
        for (network in manager.allNetworks) {
            val capabilities = manager.getNetworkCapabilities(network) ?: continue
            if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                || capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
            )
                connections[network] = Connection(isUnmetered(capabilities),
                    addresses(manager.getLinkProperties(network)))
        }
        update()
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
            // a network without access to the internet is sufficient
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build()
        manager.registerNetworkCallback(request, object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                synchronized(connections) {
                    connections.getOrPut(network) { Connection(false, emptySet()) }.unmetered =
                        isUnmetered(capabilities)
                }
                update()
            }

            override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) {
                val changed = synchronized(connections) {
                    val connection = connections.getOrPut(network) { Connection(false, emptySet()) }
                    val addresses = addresses(properties)
                    (connection.addresses != addresses).also { connection.addresses = addresses }
                }
                update()
                if (changed)
                    onAddressesChanged()
            }

            override fun onLost(network: Network) {
                synchronized(connections) { connections.remove(network) }
                update()
            }
        })
    }

    private fun isUnmetered(capabilities: NetworkCapabilities) =
        capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)

    /** Without temporary IPv6 addresses, which change all the time. */
    private fun addresses(properties: LinkProperties?): Set<String> =
        properties?.linkAddresses.orEmpty().map { it.address }.filterIsInstance<java.net.Inet4Address>()
            .mapNotNull { it.hostAddress }.toSet()

    /** Has to be called after a permission or setting was changed. */
    fun update() {
        mutableStatus.value = synchronized(connections) {
            when {
                !hasPermission(app) -> Status.NOT_PERMITTED
                connections.isEmpty() -> Status.NOT_CONNECTED
                !app.settings.useMeteredNetworks && connections.values.none { it.unmetered } -> Status.METERED
                else -> Status.AVAILABLE
            }
        }
    }

    companion object {
        /** The permission to use the local network, which exists since Android 17. */
        val PERMISSION: String? = if (Build.VERSION.SDK_INT >= 37) Manifest.permission.ACCESS_LOCAL_NETWORK else null

        fun hasPermission(context: Context) =
            PERMISSION == null || context.checkSelfPermission(PERMISSION) == PackageManager.PERMISSION_GRANTED
    }
}
