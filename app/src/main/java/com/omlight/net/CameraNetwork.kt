package com.omlight.net

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import androidx.core.content.ContextCompat
import com.omlight.opc.CameraLink
import com.omlight.opc.Diag
import com.omlight.opc.OpcHttp
import com.omlight.opc.tolerate
import java.io.Closeable
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.Socket
import javax.net.SocketFactory
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/** [CameraLink] over one Android [Network]: every socket is bound to it. */
class NetworkLink(val network: Network) : CameraLink {

    override val socketFactory: SocketFactory = object : SocketFactory() {
        private val base = network.socketFactory

        // Factory sockets usually inherit the binding; the explicit
        // bindSocket() survives OEMs where they don't (traffic would
        // silently leave via mobile data and time out).
        private fun bound(s: Socket) = s.also { tolerate("bindSocket") { network.bindSocket(it) } }

        override fun createSocket(): Socket = bound(base.createSocket())
        override fun createSocket(host: String, port: Int): Socket = bound(base.createSocket(host, port))
        override fun createSocket(host: String, port: Int, lh: InetAddress, lp: Int): Socket =
            bound(base.createSocket(host, port, lh, lp))
        override fun createSocket(host: InetAddress, port: Int): Socket = bound(base.createSocket(host, port))
        override fun createSocket(a: InetAddress, port: Int, la: InetAddress, lp: Int): Socket =
            bound(base.createSocket(a, port, la, lp))
    }

    override fun bindDatagram(socket: DatagramSocket) = network.bindSocket(socket)

    override val id: Long get() = network.networkHandle
}

/** Why a connection attempt failed, for the connect screen. */
sealed interface LinkProblem {
    data object WifiOff : LinkProblem
    data object NoLocalNetworkPermission : LinkProblem
    data object NoCamera : LinkProblem
    data object JoinDeclined : LinkProblem
}

/**
 * Finds or joins the camera's Wi-Fi.
 *
 * The camera is an internet-less AP. Nothing system-wide is changed (no
 * bindProcessToNetwork): only camera sockets go to the AP, everything else
 * keeps using mobile data.
 */
class CameraNetwork(context: Context) : Closeable {

    private val ctx = context.applicationContext
    private val cm = ctx.getSystemService(ConnectivityManager::class.java)
    private var request: ConnectivityManager.NetworkCallback? = null
    private var watcher: ConnectivityManager.NetworkCallback? = null

    fun wifiUp(): Boolean = wifiNetworks().isNotEmpty()

    fun vpnActive(): Boolean = allNetworks().any { caps(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true }

    fun localNetworkGranted(): Boolean =
        Build.VERSION.SDK_INT < 37 ||
            ContextCompat.checkSelfPermission(ctx, PERM_LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED

    /** Current Wi-Fi SSID, null when hidden by permissions. */
    fun currentSsid(): String? = tolerate("current SSID") {
        @Suppress("DEPRECATION")
        ctx.getSystemService(WifiManager::class.java)?.connectionInfo?.ssid
            ?.trim('"')?.takeIf { it.isNotEmpty() && it != "<unknown ssid>" }
    }

    /**
     * Probe every Wi-Fi network for the camera; returns a bound transport.
     * Falls back to the default route (emulator NAT, or a phone where the
     * camera AP already is the default network).
     */
    suspend fun find(host: String, port: Int): OpcHttp? {
        for (n in wifiNetworks()) {
            val http = OpcHttp(host, port, NetworkLink(n))
            if (http.probe()) return http
            http.close()
        }
        val http = OpcHttp(host, port)
        if (http.probe()) return http
        http.close()
        return null
    }

    /**
     * Android 10+: join the camera AP for this app only (system dialog;
     * system Wi-Fi settings untouched). The request stays registered
     * until [close]: releasing it drops the AP.
     */
    suspend fun join(ssid: String, passphrase: String, wpa3: Boolean, host: String, port: Int): OpcHttp? {
        if (Build.VERSION.SDK_INT < 29) return null
        val done = CompletableDeferred<Network?>()
        // WPA3-SAE only when the QR says so AND the phone can (stock rule).
        val sae = wpa3 && ctx.getSystemService(WifiManager::class.java)?.isWpa3SaeSupported == true
        val spec = WifiNetworkSpecifier.Builder().setSsid(ssid).apply {
            when {
                passphrase.isEmpty() -> Unit
                sae -> setWpa3Passphrase(passphrase)
                else -> setWpa2Passphrase(passphrase)
            }
        }.build()
        val req = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(spec)
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                done.complete(network)
            }

            override fun onUnavailable() {
                done.complete(null)
            }
        }
        request?.let { tolerate("unregister join request") { cm.unregisterNetworkCallback(it) } }
        request = cb
        cm.requestNetwork(req, cb)
        val net = withTimeoutOrNull(30_000) { done.await() } ?: return null
        val http = OpcHttp(host, port, NetworkLink(net))
        if (http.probe(attempts = 5)) return http
        http.close()
        return null
    }

    /** Invoke [onLost] once when [network] goes away. Replaces any earlier watch. */
    fun watch(network: Network, onLost: () -> Unit) {
        unwatch()
        val cb = object : ConnectivityManager.NetworkCallback() {
            private var fired = false
            override fun onLost(lost: Network) {
                if (lost == network && !fired) {
                    fired = true
                    onLost()
                }
            }
        }
        watcher = cb
        // Without this callback a lost AP is only noticed on the next failed
        // request; say so if the system refuses it.
        tolerate("watch camera network") {
            cm.registerNetworkCallback(
                // Camera APs have no internet: without removing the default
                // INTERNET requirement an app-joined AP is never watched.
                NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build(),
                cb,
            )
        }
    }

    private fun unwatch() {
        watcher?.let { tolerate("unregister watcher") { cm.unregisterNetworkCallback(it) } }
        watcher = null
    }

    fun hasJoinPermission(): Boolean =
        ContextCompat.checkSelfPermission(ctx, joinPermission()) == PackageManager.PERMISSION_GRANTED

    override fun close() {
        unwatch()
        request?.let { tolerate("unregister join request") { cm.unregisterNetworkCallback(it) } }
        request = null
    }

    private fun allNetworks(): List<Network> = tolerate("list networks") {
        @Suppress("DEPRECATION")
        cm.allNetworks.toList()
    } ?: emptyList()

    private fun wifiNetworks() = allNetworks().filter { caps(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true }

    private fun caps(n: Network) = tolerate("network capabilities") { cm.getNetworkCapabilities(n) }

    companion object {
        const val PERM_LOCAL_NETWORK = "android.permission.ACCESS_LOCAL_NETWORK"

        /** Permission the in-app AP join needs on this release. */
        fun joinPermission(): String =
            if (Build.VERSION.SDK_INT >= 33) Manifest.permission.NEARBY_WIFI_DEVICES
            else Manifest.permission.ACCESS_FINE_LOCATION
    }
}
