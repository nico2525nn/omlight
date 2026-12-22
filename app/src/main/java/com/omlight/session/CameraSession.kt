package com.omlight.session

import android.annotation.SuppressLint
import android.content.Context
import com.omlight.BuildConfig
import com.omlight.net.CameraNetwork
import com.omlight.net.NetworkLink
import com.omlight.opc.Diag
import com.omlight.opc.Opc
import com.omlight.opc.OpcCamera
import com.omlight.opc.isLinkFailure
import com.omlight.opc.tolerate
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Credentials for the in-app AP join. */
data class ApCredentials(val ssid: String, val passphrase: String, val wpa3: Boolean = false)

sealed interface SessionState {
    data object Idle : SessionState

    /** [model] is set while re-establishing a lost link (keep showing content). */
    data class Connecting(val model: String? = null) : SessionState {
        val isReconnect: Boolean get() = model != null
    }

    data class Ready(val camera: OpcCamera) : SessionState

    data class Failed(val problem: Problem, val detail: String? = null) : SessionState
}

enum class Problem { WIFI_OFF, LOCAL_NETWORK_DENIED, NOT_FOUND, NO_ANSWER, JOIN_DECLINED, LINK_LOST }

private class ConnectFailure(val problem: Problem, detail: String? = null, cause: Throwable? = null) :
    IOException(detail, cause)

/**
 * The one camera connection of the process, shared by the UI and the
 * download service. Owns the Wi-Fi binding, the handshake, push events and
 * automatic recovery: when a link error is reported and the camera stops
 * answering, it re-handshakes (re-finding the Wi-Fi) a few times before
 * giving up. Consumers always ask for the current camera instead of
 * caching one across a reconnect.
 */
@SuppressLint("StaticFieldLeak") // application context only
object CameraSession {

    private lateinit var app: Context
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val connectLock = Mutex()

    private val _state = MutableStateFlow<SessionState>(SessionState.Idle)
    val state: StateFlow<SessionState> = _state.asStateFlow()

    private val _libraryChanged = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    /** Fires when the card contents changed (shot taken, movie stopped). */
    val libraryChanged: SharedFlow<Unit> = _libraryChanged.asSharedFlow()

    private var network: CameraNetwork? = null
    private var creds: ApCredentials? = null
    private var keepAliveJob: Job? = null
    private var recoverJob: Job? = null
    private var pendingRelease: Job? = null
    private val owners = HashSet<String>()

    fun init(context: Context) {
        app = context.applicationContext
    }

    val camera: OpcCamera? get() = (state.value as? SessionState.Ready)?.camera

    /** Connect (or join [ap] first). Concurrent callers share one attempt. */
    suspend fun connect(ap: ApCredentials? = null): OpcCamera? = connectLock.withLock {
        camera?.let { return it }
        _state.value = SessionState.Connecting()
        try {
            open(ap).also { install(it, ap) }
        } catch (e: CancellationException) {
            _state.value = SessionState.Idle
            throw e
        } catch (e: ConnectFailure) {
            Diag.warn("connect failed: ${e.problem}", e)
            _state.value = SessionState.Failed(e.problem, e.message)
            null
        } catch (e: Exception) {
            Diag.warn("connect failed", e)
            _state.value = SessionState.Failed(Problem.NO_ANSWER, e.message)
            null
        }
    }

    fun connectInBackground(ap: ApCredentials? = null) {
        scope.launch { connect(ap) }
    }

    /**
     * Current camera, waiting through a reconnect in progress. Connects
     * when idle and [connectIfIdle]. Null when no camera is reachable.
     */
    suspend fun await(timeoutMs: Long = 45_000, connectIfIdle: Boolean = true): OpcCamera? {
        val s = state.value
        if (s is SessionState.Ready) return s.camera
        if (connectIfIdle && (s is SessionState.Idle || s is SessionState.Failed)) return connect(creds)
        return withTimeoutOrNull(timeoutMs) {
            state.first { it !is SessionState.Connecting }
        }.let { (it as? SessionState.Ready)?.camera }
    }

    /**
     * Report an error from [cam] (always logged). Link failures trigger a liveness probe;
     * a camera that no longer answers is reconnected in the background.
     */
    fun report(cam: OpcCamera, error: Throwable) {
        Diag.warn("camera operation failed", error)
        if (!error.isLinkFailure()) return
        scope.launch {
            if (camera !== cam) return@launch
            if (cam.http.probe(timeoutMs = 1_500, attempts = 2)) return@launch
            startRecover(cam)
        }
    }

    /** One recovery at a time; cancellable by [disconnect]. */
    @Synchronized
    private fun startRecover(lost: OpcCamera) {
        if (recoverJob?.isActive == true) return
        recoverJob = scope.launch { recover(lost) }
    }

    fun notifyLibraryChanged() {
        _libraryChanged.tryEmit(Unit)
    }

    /** Keep the session while any owner holds it. */
    fun retain(owner: String) = synchronized(owners) {
        owners += owner
        pendingRelease?.cancel()
        pendingRelease = null
    }

    /**
     * Disconnects when the last owner leaves, after a short grace period so
     * a hand-over (UI closing while the transfer service starts) never
     * drops the link in between.
     */
    fun release(owner: String) = synchronized(owners) {
        if (owners.remove(owner) && owners.isEmpty()) {
            pendingRelease?.cancel()
            pendingRelease = scope.launch {
                delay(RELEASE_GRACE_MS)
                if (synchronized(owners) { owners.isEmpty() }) disconnect()
            }
        }
    }

    /**
     * Drop the camera now (user pressed disconnect, or nobody needs it).
     * Not [graceful] after a power-off: nobody is left to answer.
     */
    suspend fun disconnect(graceful: Boolean = true) {
        // A reconnect in progress must not outlive the user's "disconnect".
        recoverJob?.cancel()
        connectLock.withLock {
            teardown(camera, graceful)
            creds = null
            _state.value = SessionState.Idle
        }
    }

    // -- internals --------------------------------------------------------------

    private suspend fun open(ap: ApCredentials?): OpcCamera = withContext(Dispatchers.IO) {
        val net = CameraNetwork(app)
        try {
            if (!net.localNetworkGranted()) throw ConnectFailure(Problem.LOCAL_NETWORK_DENIED)
            val host = BuildConfig.CAM_HOST
            val port = BuildConfig.CAM_PORT
            val http = if (ap != null) {
                if (!net.hasJoinPermission()) throw ConnectFailure(Problem.JOIN_DECLINED)
                net.join(ap.ssid, ap.passphrase, ap.wpa3, host, port) ?: throw ConnectFailure(Problem.JOIN_DECLINED)
            } else {
                if (host == Opc.HOST && !net.wifiUp()) throw ConnectFailure(Problem.WIFI_OFF)
                net.find(host, port) ?: throw ConnectFailure(Problem.NOT_FOUND, net.currentSsid())
            }
            val cam = try {
                OpcCamera.connect(http).also { it.liveViewPort = BuildConfig.LIVEVIEW_PORT }
            } catch (e: CancellationException) {
                http.close()
                throw e
            } catch (e: Exception) {
                http.close()
                throw ConnectFailure(Problem.NO_ANSWER, e.message, e)
            }
            network?.close()
            network = net
            (http.link as? NetworkLink)?.let { link ->
                net.watch(link.network) {
                    (state.value as? SessionState.Ready)?.camera?.let(::startRecover)
                }
            }
            cam
        } catch (e: Throwable) {
            if (network !== net) net.close()
            throw e
        }
    }

    private fun install(cam: OpcCamera, ap: ApCredentials?) {
        creds = ap
        _state.value = SessionState.Ready(cam)
        keepAliveJob?.cancel()
        if (cam.profile.keepAlive) {
            // Stock: set_timeout every ~300 s on play-only private links.
            keepAliveJob = scope.launch {
                while (true) {
                    delay(KEEP_ALIVE_MS)
                    cam.keepAlive()
                }
            }
        }
    }

    private suspend fun recover(lost: OpcCamera) = connectLock.withLock {
        if (camera !== lost) return@withLock
        _state.value = SessionState.Connecting(lost.profile.model)
        teardown(lost, graceful = false)
        for (wait in RECOVERY_BACKOFF_MS) {
            delay(wait)
            try {
                val cam = open(creds)
                install(cam, creds)
                return@withLock
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Diag.warn("reconnect attempt failed", e)
            }
        }
        _state.value = SessionState.Failed(Problem.LINK_LOST)
    }

    private suspend fun teardown(cam: OpcCamera?, graceful: Boolean) {
        keepAliveJob?.cancel()
        keepAliveJob = null
        withContext(NonCancellable) {
            if (cam != null) {
                // A liveview holds REC: stop it first, or idle() just waits
                // out its timeout and the body stays in REC.
                if (graceful) cam.shutdownLiveView()
                if (graceful) cam.idle()
                tolerate("close camera") { cam.close() }
            }
            network?.close()
            network = null
        }
    }

    private val RECOVERY_BACKOFF_MS = longArrayOf(1_000, 2_000, 4_000, 8_000)
    private const val RELEASE_GRACE_MS = 3_000L
    private const val KEEP_ALIVE_MS = 300_000L
}
