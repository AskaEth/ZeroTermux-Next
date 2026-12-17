package dev.zerotermux.download.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import dev.zerotermux.download.NetworkState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Feeds [NetworkState] to the downloader from `ConnectivityManager`: unavailable while the
 * device has no default network, and a fresh [NetworkState.networkId] whenever the network
 * itself changes so in-flight connections get rebuilt. The callback lives as long as the
 * process that created the monitor; downloads only run while the app is in use anyway.
 */
internal class NetworkMonitor(context: Context) {

    private val manager = context.applicationContext
        .getSystemService(ConnectivityManager::class.java)
    private val _state = MutableStateFlow(initialState())
    val state: StateFlow<NetworkState> = _state

    /** The default network the callbacks last reported; null once it is lost. */
    private var current: Network? = null

    // The callbacks carry the network and its capabilities themselves. Reading
    // activeNetwork from inside one can still return the old network, or none, while the
    // default switches; a stale "unavailable" then held every download paused at 0 B.
    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            current = network
            _state.value = stateOf(network, capabilities)
        }

        override fun onLost(network: Network) {
            if (network != current) return
            current = null
            _state.value = NetworkState(available = false, networkId = "")
        }
    }

    init {
        manager.registerDefaultNetworkCallback(callback)
    }

    private fun initialState(): NetworkState {
        val network = manager.activeNetwork ?: return NetworkState(available = false, networkId = "")
        val capabilities = manager.getNetworkCapabilities(network)
            ?: return NetworkState(available = false, networkId = "")
        return stateOf(network, capabilities)
    }

    private fun stateOf(network: Network, capabilities: NetworkCapabilities): NetworkState {
        val available = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        return NetworkState(
            available = available,
            // Network.hashCode() derives from the stable netId; ConnectivityManager may
            // hand out a fresh Network wrapper per callback, so identityHashCode would
            // report a network change on every capabilities update and needlessly
            // rebuild every download connection.
            networkId = if (available) network.hashCode().toString() else "",
        )
    }
}
