package com.omlight.session

import android.content.Context
import com.omlight.BuildConfig
import com.omlight.net.CameraNetwork
import com.omlight.net.NetworkLink
import com.omlight.opc.Opc
import com.omlight.opc.OpcCamera
import com.omlight.opc.OpcHttp
import com.omlight.opc.tolerate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext

/**
 * The process-wide camera session: a [SessionCore] wired to the phone's
 * Wi-Fi ([CameraNetwork]) and the OPC handshake. The session rules live in
 * the core; this is the Android side.
 */
object CameraSession {

    private lateinit var core: SessionCore

    fun init(context: Context) {
        core = SessionCore(
            connector = WifiConnector(context.applicationContext),
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        )
    }

    val state: StateFlow<SessionState> get() = core.state
    val libraryChanged: SharedFlow<Unit> get() = core.libraryChanged
    val camera: OpcCamera? get() = core.camera

    suspend fun connect(ap: ApCredentials? = null) = core.connect(ap)
    fun connectInBackground(ap: ApCredentials? = null) = core.connectInBackground(ap)
    suspend fun await(connectIfIdle: Boolean = true) = core.await(connectIfIdle = connectIfIdle)
    fun report(cam: OpcCamera, error: Throwable) = core.report(cam, error)
    fun notifyLibraryChanged() = core.notifyLibraryChanged()
    fun retain(owner: String) = core.retain(owner)
    fun release(owner: String) = core.release(owner)
    suspend fun disconnect(graceful: Boolean = true) = core.disconnect(graceful)

    /**
     * Finds (or joins) the camera AP, binds the transport to it and runs
     * the handshake. Nothing system-wide changes: only camera sockets use
     * the AP.
     */
    private class WifiConnector(private val app: Context) : SessionConnector {

        override suspend fun open(ap: ApCredentials?): SessionLink = withContext(Dispatchers.IO) {
            val net = CameraNetwork(app)
            try {
                val http = reach(net, ap)
                val cam = try {
                    OpcCamera.connect(http).also { it.liveViewPort = BuildConfig.LIVEVIEW_PORT }
                } catch (e: CancellationException) {
                    http.close()
                    throw e
                } catch (e: Exception) {
                    http.close()
                    throw ConnectFailure(Problem.NO_ANSWER, e.message, e)
                }
                WifiLink(cam, net)
            } catch (e: Throwable) {
                net.close()
                throw e
            }
        }

        private suspend fun reach(net: CameraNetwork, ap: ApCredentials?): OpcHttp {
            if (!net.localNetworkGranted()) throw ConnectFailure(Problem.LOCAL_NETWORK_DENIED)
            val host = BuildConfig.CAM_HOST
            val port = BuildConfig.CAM_PORT
            if (ap != null) {
                if (!net.hasJoinPermission()) throw ConnectFailure(Problem.JOIN_DECLINED)
                return net.join(ap.ssid, ap.passphrase, ap.wpa3, host, port)
                    ?: throw ConnectFailure(Problem.JOIN_DECLINED)
            }
            if (host == Opc.HOST && !net.wifiUp()) throw ConnectFailure(Problem.WIFI_OFF)
            return net.find(host, port) ?: throw ConnectFailure(Problem.NOT_FOUND, net.currentSsid())
        }
    }

    private class WifiLink(override val camera: OpcCamera, private val net: CameraNetwork) : SessionLink {

        override fun watch(onLost: () -> Unit) {
            (camera.http.link as? NetworkLink)?.let { net.watch(it.network, onLost) }
        }

        override suspend fun stillAnswers(): Boolean = camera.http.probe(timeoutMs = 1_500, attempts = 2)

        override suspend fun close(graceful: Boolean) {
            if (graceful) {
                // A liveview holds REC: stop it first, or idle() just waits
                // out its timeout and the body stays in REC.
                camera.shutdownLiveView()
                camera.idle()
            }
            tolerate("close camera") { camera.close() }
            net.close()
        }
    }
}
