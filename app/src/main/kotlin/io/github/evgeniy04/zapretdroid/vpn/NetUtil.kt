package io.github.evgeniy04.zapretdroid.vpn

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Process
import java.net.Inet6Address

object NetUtil {
    private fun cm(ctx: Context) = ctx.getSystemService(ConnectivityManager::class.java)!!

    /** True if a VPN network belongs to some other app. */
    fun isForeignVpn(caps: NetworkCapabilities?, ourVpnUp: Boolean): Boolean {
        if (caps == null || !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return false
        // NetworkCapabilities.getOwnerUid() exists only since API 30 (R).
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) return caps.ownerUid != Process.myUid()
        return !ourVpnUp
    }

    @Suppress("DEPRECATION")
    fun foreignVpnActive(ctx: Context, ourVpnUp: Boolean): Boolean {
        val cm = cm(ctx)
        return cm.allNetworks.any { isForeignVpn(cm.getNetworkCapabilities(it), ourVpnUp) }
    }

    /** True if this app's own traffic currently goes through another app's VPN. */
    fun activeNetworkIsForeignVpn(ctx: Context): Boolean {
        val cm = cm(ctx)
        val caps = cm.activeNetwork?.let { cm.getNetworkCapabilities(it) } ?: return false
        return isForeignVpn(caps, false)
    }

    /**
     * Whether the network this app's sockets actually use has global IPv6 connectivity.
     * (The app is excluded from its own VPN, so its default network is the underlying one.
     * Other networks that merely exist - e.g. mobile data kept alive behind Wi-Fi - do not count.)
     */
    @Suppress("DEPRECATION")
    fun hasGlobalIpv6(ctx: Context): Boolean {
        val cm = cm(ctx)
        fun usable(n: Network): Boolean? {
            val caps = cm.getNetworkCapabilities(n) ?: return null
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return null
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return null
            val lp = cm.getLinkProperties(n) ?: return null
            return lp.linkAddresses.any { la ->
                val a = la.address
                a is Inet6Address && !a.isLinkLocalAddress && !a.isLoopbackAddress &&
                    (a.address[0].toInt() and 0xFE) != 0xFC
            }
        }
        cm.activeNetwork?.let { n -> usable(n)?.let { return it } }
        // The default network is somebody's VPN or unknown: fall back to any real network.
        return cm.allNetworks.any { usable(it) == true }
    }

    /** True if Android's "Private DNS" is set to a specific server (strict mode) on the active network. */
    fun privateDnsStrict(ctx: Context): Boolean {
        if (Build.VERSION.SDK_INT < 28) return false
        val cm = cm(ctx)
        val lp = cm.activeNetwork?.let { cm.getLinkProperties(it) } ?: return false
        return lp.privateDnsServerName != null
    }

    // Only tunN: every VpnService-based app gets one. ipsecN is also used by Wi-Fi Calling and
    // would keep us paused forever; kernel WireGuard (wgN) needs root and is out of scope.
    private val vpnIfName = Regex("^tun\\d+$")

    /** True if some tunN interface is up. Call only while our own tunnel is down. */
    fun vpnInterfacePresent(): Boolean = try {
        java.net.NetworkInterface.getNetworkInterfaces()?.toList().orEmpty().any { ni ->
            vpnIfName.matches(ni.name.lowercase()) &&
                runCatching { ni.isUp }.getOrDefault(false)
        }
    } catch (e: Exception) { false }

    /** The network this app's own connections use (the app is excluded from its own VPN). */
    fun activeNetwork(ctx: Context): android.net.Network? = try { cm(ctx).activeNetwork } catch (e: Exception) { null }

    /** Coarse key of the current network kind, used to rate-limit automatic re-tests. */
    fun networkKey(ctx: Context): String {
        val cm = cm(ctx)
        val caps = cm.activeNetwork?.let { cm.getNetworkCapabilities(it) } ?: return "none"
        return when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cell"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "eth"
            else -> "other"
        }
    }

    /** True if the network in use wants the user to sign in on a web page first. */
    fun captivePortal(ctx: Context): Boolean {
        val cm = cm(ctx)
        val caps = cm.activeNetwork?.let { cm.getNetworkCapabilities(it) } ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)
    }

    fun hasInternet(ctx: Context): Boolean {
        val cm = cm(ctx)
        val caps = cm.activeNetwork?.let { cm.getNetworkCapabilities(it) } ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }
}
