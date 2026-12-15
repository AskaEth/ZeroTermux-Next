package dev.zerotermux.server.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.util.Log
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketException

/**
 * The IPv4 addresses the access servers may bind: "LAN only" per the access-server
 * design. Two sources are unioned because neither alone is complete:
 *
 * - `ConnectivityManager` link properties for Wi-Fi and Ethernet networks — the
 *   authoritative answer for ordinary client links, including Wi-Fi that has no
 *   internet.
 * - `NetworkInterface` enumeration restricted to LAN-looking interface names —
 *   covers the hotspot/tether case where the device *is* the access point and
 *   ConnectivityManager never lists the interface as a network. Those candidates
 *   must be site-local (RFC 1918): Android hotspots live in 192.168.x and this
 *   keeps cellular CGNAT space out even if a carrier interface ever matched.
 *
 * Cellular and VPN networks are excluded by the transport/capability check and tunnel
 * interfaces by the name list; loopback and link-local IPv6 never appear because only
 * `Inet4Address` non-loopback addresses are collected.
 */
internal object LanAddresses {

    private const val TAG = "LanAddresses"

    /**
     * The current LAN IPv4 addresses, deduplicated and sorted. Empty means "no usable
     * network": the servers must not start and the status flow reports it.
     */
    fun current(context: Context): List<InetAddress> {
        val found = linkedSetOf<InetAddress>()
        val manager = context.getSystemService(ConnectivityManager::class.java)
        manager?.allNetworks?.forEach { network ->
            val capabilities = manager.getNetworkCapabilities(network) ?: return@forEach
            if (!isLanNetwork(
                    wifi = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI),
                    ethernet = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET),
                    vpn = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN),
                    notVpn = Build.VERSION.SDK_INT < 31 ||
                        capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN),
                )
            ) {
                return@forEach
            }
            manager.getLinkProperties(network)?.linkAddresses?.forEach { link ->
                val address = link.address
                if (address is Inet4Address && !address.isLoopbackAddress) found += address
            }
        }
        try {
            NetworkInterface.getNetworkInterfaces()?.toList()?.forEach { interfaceInfo ->
                if (!interfaceInfo.isUp || !isLanInterface(interfaceInfo.name)) return@forEach
                interfaceInfo.inetAddresses.toList().forEach { address ->
                    if (address is Inet4Address && !address.isLoopbackAddress &&
                        address.isSiteLocalAddress
                    ) {
                        found += address
                    }
                }
            }
        } catch (_: SocketException) {
            // NetworkInterface enumeration is supplemental for hotspot/tether interfaces;
            // keep the ConnectivityManager addresses already collected if enumeration fails.
        }
        return found.sortedBy { it.hostAddress }
    }

    /**
     * Watches every network — not just the default — because a second Wi-Fi or an
     * Ethernet plug changes the bind set without necessarily switching the default.
     * [onChange] fires on any available/lost/capabilities/link-properties event; the
     * caller re-reads [current] and rebinds. The returned handle unregisters.
     */
    fun watch(context: Context, onChange: () -> Unit): AutoCloseable {
        val manager = context.getSystemService(ConnectivityManager::class.java)
            ?: return AutoCloseable {}
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = changed()
            override fun onLost(network: Network) = changed()
            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) = changed()
            override fun onLinkPropertiesChanged(network: Network, linkProperties: android.net.LinkProperties) = changed()
            private fun changed() = onChange()
        }
        var registered = false
        try {
            manager.registerNetworkCallback(NetworkRequest.Builder().build(), callback)
            registered = true
        } catch (e: SecurityException) {
            Log.w(TAG, "registerNetworkCallback refused; falling back to default network", e)
        }
        if (!registered) {
            try {
                manager.registerDefaultNetworkCallback(callback)
            } catch (e: SecurityException) {
                Log.w(TAG, "registerDefaultNetworkCallback refused", e)
            }
        }
        return AutoCloseable {
            try {
                manager.unregisterNetworkCallback(callback)
            } catch (_: IllegalArgumentException) {
                // Both registrations failed, so the callback was never registered.
            }
        }
    }

    /**
     * Whether a ConnectivityManager network may carry LAN binds: Wi-Fi or Ethernet
     * transport, never VPN. Split from [current] as plain booleans because
     * `NetworkCapabilities` cannot be built in unit tests. A VPN network on Android 10+
     * can report the underlying `TRANSPORT_WIFI`, so transport alone is not enough —
     * ordinary networks carry `NET_CAPABILITY_NOT_VPN`, which exists only on API 31+
     * (the caller passes true below it, where the capability does not exist).
     */
    internal fun isLanNetwork(wifi: Boolean, ethernet: Boolean, vpn: Boolean, notVpn: Boolean): Boolean =
        (wifi || ethernet) && !vpn && notVpn

    /**
     * Interface names that can carry a LAN the device serves or joins: Wi-Fi STA/AP
     * (`wlan`, `swlan`, `ap`, `p2p`), USB/BT tethering (`rndis`, `usb`, `bt-pan`) and
     * Ethernet (`eth`, `enx`). Deliberately a positive list — cellular (`rmnet`,
     * `ccmni`, `ppp`), VPN (`tun`, `ipsec`) and virtual (`veth`, `dummy`, `lo`)
     * interfaces never match.
     */
    internal fun isLanInterface(name: String): Boolean =
        LAN_INTERFACE_PREFIXES.any { name.startsWith(it) }

    private val LAN_INTERFACE_PREFIXES = listOf(
        "wlan", "swlan", "ap", "p2p", "rndis", "usb", "bt-pan", "eth", "enx",
    )
}

/**
 * Where [AccessServer] learns the bind set and its changes. The Android implementation
 * wraps [LanAddresses]; unit tests substitute a fixed list so reconcile and rebind run
 * without a device.
 */
internal interface LanAddressSource {
    /** The LAN IPv4 addresses to bind right now; empty means "no usable network". */
    fun current(): List<InetAddress>

    /**
     * Calls [onChange] whenever the address set may have changed; returns the unregister
     * handle. Implementations may coalesce bursts — callers always re-read [current].
     */
    fun watch(onChange: () -> Unit): AutoCloseable
}

/** [LanAddressSource] over the process [Context]'s ConnectivityManager and interfaces. */
internal class AndroidLanAddressSource(context: Context) : LanAddressSource {
    private val app = context.applicationContext

    override fun current(): List<InetAddress> = LanAddresses.current(app)

    override fun watch(onChange: () -> Unit): AutoCloseable = LanAddresses.watch(app, onChange)
}
