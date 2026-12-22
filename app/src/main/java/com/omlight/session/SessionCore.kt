package com.omlight.session

import com.omlight.opc.Diag
import com.omlight.opc.OpcCamera
import com.omlight.opc.isLinkFailure
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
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

/** A connect attempt failed for a reason the connect screen can explain. */
class ConnectFailure(val problem: Problem, detail: String? = null, cause: Throwable? = null) :
    IOException(detail, cause)

/** One live connection: the camera plus whatever keeps it reachable. */
interface SessionLink {
    val camera: OpcCamera

    /** Call [onLost] once when the underlying network goes away. */
    fun watch(onLost: () -> Unit)

    /** Quick liveness probe after an error. */
    suspend fun stillAnswers(): Boolean

    /** Release everything; [graceful] says goodbye to the camera first. */
    suspend fun close(graceful: Boolean)
}

/** Opens a [SessionLink] (joining [ap] first when given); throws [ConnectFailure]. */
fun interface SessionConnector {
    suspend fun open(ap: ApCredentials?): SessionLink
}

/**
 * The one camera connection of the process, shared by the UI and the
 * download service: connect, automatic recovery (re-open a few times with
 * backoff when the camera stops answering), owner-counted lifetime and
 * keep-alive. Android-free: the network side is a [SessionConnector], so
 * the rules are unit-tested. Consumers ask for the current camera instead
 * of caching one across a reconnect.
 */
class SessionCore(
    private val connector: SessionConnector,
    private val scope: CoroutineScope,
    private val timing: Timing = Timing(),
) {

    data class Timing(
        val recoveryBackoffMs: List<Long> = listOf(1_000, 2_000, 4_000, 8_000),
        val releaseGraceMs: Long = 3_000,
        val keepAliveMs: Long = 300_000,
        val awaitTimeoutMs: Long = 45_000,
    )

    private val connectLock = Mutex()

    private val _state = MutableStateFlow<SessionState>(SessionState.Idle)
    val state: StateFlow<SessionState> = _state.asStateFlow()

    private val _libraryChanged = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    /** Fires when the card contents changed (shot taken, movie stopped). */
    val libraryChanged: SharedFlow<Unit> = _libraryChanged.asSharedFlow()

    private var link: SessionLink? = null
    private var creds: ApCredentials? = null
    private var keepAliveJob: Job? = null
    private var recoverJob: Job? = null
    private var pendingRelease: Job? = null
    private val owners = HashSet<String>()

    val camera: OpcCamera? get() = (state.value as? SessionState.Ready)?.camera

    /** Connect (or join [ap] first). Concurrent callers share one attempt. */
    suspend fun connect(ap: ApCredentials? = null): OpcCamera? = connectLock.withLock {
        camera?.let { return it }
        _state.value = SessionState.Connecting()
        try {
            install(connector.open(ap), ap)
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
    suspend fun await(timeoutMs: Long = timing.awaitTimeoutMs, connectIfIdle: Boolean = true): OpcCamera? {
        val s = state.value
        if (s is SessionState.Ready) return s.camera
        if (connectIfIdle && (s is SessionState.Idle || s is SessionState.Failed)) return connect(creds)
        return withTimeoutOrNull(timeoutMs) {
            state.first { it !is SessionState.Connecting }
        }.let { (it as? SessionState.Ready)?.camera }
    }

    /**
     * Report an error from [cam] (always logged). Link failures trigger a
     * liveness probe; a camera that no longer answers is reconnected in
     * the background.
     */
    fun report(cam: OpcCamera, error: Throwable) {
        Diag.warn("camera operation failed", error)
        if (!error.isLinkFailure()) return
        scope.launch {
            val l = currentLink(cam) ?: return@launch
            if (l.stillAnswers()) return@launch
            startRecover(cam)
        }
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
                delay(timing.releaseGraceMs)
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
            teardown(graceful)
            creds = null
            _state.value = SessionState.Idle
        }
    }

    // -- internals --------------------------------------------------------------

    @Synchronized
    private fun currentLink(cam: OpcCamera): SessionLink? = link?.takeIf { it.camera === cam && camera === cam }

    /** One recovery at a time; cancellable by [disconnect]. */
    @Synchronized
    private fun startRecover(lost: OpcCamera) {
        if (recoverJob?.isActive == true) return
        recoverJob = scope.launch { recover(lost) }
    }

    private fun install(l: SessionLink, ap: ApCredentials?): OpcCamera {
        val cam = l.camera
        synchronized(this) { link = l }
        creds = ap
        l.watch { (state.value as? SessionState.Ready)?.camera?.takeIf { it === cam }?.let(::startRecover) }
        _state.value = SessionState.Ready(cam)
        keepAliveJob?.cancel()
        if (cam.profile.keepAlive) {
            // Stock: set_timeout every ~300 s on play-only private links.
            keepAliveJob = scope.launch {
                while (true) {
                    delay(timing.keepAliveMs)
                    cam.keepAlive()
                }
            }
        }
        return cam
    }

    private suspend fun recover(lost: OpcCamera) = connectLock.withLock {
        if (camera !== lost) return@withLock
        _state.value = SessionState.Connecting(lost.profile.model)
        teardown(graceful = false)
        for (wait in timing.recoveryBackoffMs) {
            delay(wait)
            try {
                install(connector.open(creds), creds)
                return@withLock
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Diag.warn("reconnect attempt failed", e)
            }
        }
        _state.value = SessionState.Failed(Problem.LINK_LOST)
    }

    private suspend fun teardown(graceful: Boolean) {
        keepAliveJob?.cancel()
        keepAliveJob = null
        val l = synchronized(this) { link.also { link = null } } ?: return
        withContext(NonCancellable) { l.close(graceful) }
    }
}
