package dev.zerotermux.server.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The interface-name gate of [LanAddresses]: Wi-Fi, hotspot/AP, USB/BT tethering and
 * Ethernet names count as LAN; cellular, VPN, tunnel and virtual interfaces never do.
 * The ConnectivityManager half needs a device and is covered by on-device verification.
 */
class LanAddressesTest {

    @Test
    fun lanInterfaceNamesPass() {
        listOf(
            "wlan0", "wlan1", "swlan0", "ap0", "p2p0", "p2p-dev-wlan0",
            "rndis0", "usb0", "bt-pan", "eth0", "enx00e04c123456",
        ).forEach { name ->
            assertTrue("$name should be a LAN interface", LanAddresses.isLanInterface(name))
        }
    }

    @Test
    fun nonLanInterfaceNamesFail() {
        listOf(
            "rmnet0", "rmnet_data0", "ccmni0", "ppp0", "wwan0",
            "tun0", "tun1", "ipsec0", "ipsec1",
            "lo", "lo0", "veth0", "veth1", "dummy0", "ifb0", "sit0", "ip6tnl0",
        ).forEach { name ->
            assertFalse("$name should not be a LAN interface", LanAddresses.isLanInterface(name))
        }
    }

    @Test
    fun vpnNetworksAreRejected() {
        // A VPN tunnel over Wi-Fi reports TRANSPORT_WIFI on Android 10+, so the
        // transport alone cannot clear it — the VPN transport and the missing
        // NOT_VPN capability each disqualify on their own.
        assertFalse(
            "vpn transport over wifi",
            LanAddresses.isLanNetwork(wifi = true, ethernet = false, vpn = true, notVpn = true),
        )
        assertFalse(
            "wifi transport without the not-vpn capability",
            LanAddresses.isLanNetwork(wifi = true, ethernet = false, vpn = false, notVpn = false),
        )
        assertTrue(
            "plain wifi",
            LanAddresses.isLanNetwork(wifi = true, ethernet = false, vpn = false, notVpn = true),
        )
        assertTrue(
            "plain ethernet",
            LanAddresses.isLanNetwork(wifi = false, ethernet = true, vpn = false, notVpn = true),
        )
        assertFalse(
            "neither lan transport",
            LanAddresses.isLanNetwork(wifi = false, ethernet = false, vpn = false, notVpn = true),
        )
    }
}
