package com.omlight.transfer

import android.content.Context
import com.omlight.opc.CamMode
import com.omlight.opc.Diag
import com.omlight.opc.isLinkFailure
import com.omlight.opc.tolerate
import com.omlight.session.CameraSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** What the transfer queue is doing. */
enum class TransferPhase {
    IDLE,
    RUNNING,
    PAUSED,
    /** Waiting for the camera (shooting mode or reconnecting). */
    WAITING,
    /** Stopped with work left; resumes on request (survives restarts). */
    PARKED,
}

data class TransferState(
    val phase: TransferPhase = TransferPhase.IDLE,
    val queue: List<DlItem> = emptyList(),
    val active: DlItem? = null,
    val activeBytes: Long = 0,
    val activeTotal: Long = 0,
    val speedBps: Long = 0,
    val done: Int = 0,
    val failed: List<DlItem> = emptyList(),
    /** Why the queue parked, for the strip. */
    val parkReason: ParkReason? = null,
) {
    val pending: Int get() = queue.size + (if (active != null) 1 else 0)
    val total: Int get() = done + pending + failed.size
    val pendingPaths: Set<String> by lazy { queue.mapTo(HashSet()) { it.path } }
    val activeProgress: Float
        get() = if (activeTotal > 0) (activeBytes.toFloat() / activeTotal).coerceIn(0f, 1f) else 0f
    val isWorking: Boolean get() = phase == TransferPhase.RUNNING || phase == TransferPhase.WAITING
    val hasSomething: Boolean get() = pending > 0 || failed.isNotEmpty()
}

enum class ParkReason { USER, LINK_LOST }

/**
 * The download queue: single source of truth for the UI, the notification
 * and the worker. The queue (active item first) is journaled on every
 * change; [DownloadService] hosts [run] while there is work.
 */
object Transfers {

    private lateinit var store: TransferStore
    private lateinit var media: MediaLibrary
    private lateinit var downloader: Downloader

    /**
     * One worker at a time: a cancelled worker may still be publishing its
     * file (NonCancellable); a new one must wait or it saves it twice.
     */
    private val workerLock = Mutex()

    private val parkStrikes = ParkStrikes(MAX_PARK_STRIKES)

    /** Bumped by [discard] so a worker still finishing can't touch the new state. */
    @Volatile
    private var generation = 0

    private val _state = MutableStateFlow(TransferState())
    val state: StateFlow<TransferState> = _state.asStateFlow()

    fun init(ctx: Context) {
        store = TransferStore(ctx)
        media = MediaLibrary(ctx)
        downloader = Downloader(ctx.cacheDir, media)
        val leftover = store.loadQueue().filterNot(store::isDone)
        if (leftover.isNotEmpty()) {
            _state.value = TransferState(phase = TransferPhase.PARKED, queue = leftover, parkReason = ParkReason.USER)
        }
        downloader.pruneStaging()
    }

    // -- commands (UI) ------------------------------------------------------------

    /** Queue files that aren't saved or queued yet, and start. */
    fun enqueue(ctx: Context, items: List<DlItem>) {
        _state.update { s ->
            val known = s.pendingPaths + listOfNotNull(s.active?.path)
            val fresh = items.filter { it.path !in known && !store.isDone(it) }
            val next = s.copy(
                queue = s.queue + fresh,
                failed = s.failed.filterNot { f -> items.any { it.path == f.path } },
                parkReason = null,
            )
            next.copy(
                phase = when {
                    s.phase == TransferPhase.PAUSED -> s.phase
                    next.pending > 0 -> TransferPhase.RUNNING
                    next.failed.isNotEmpty() -> TransferPhase.PARKED
                    else -> TransferPhase.IDLE
                },
            )
        }
        journal()
        if (_state.value.pending > 0) DownloadService.start(ctx)
    }

    /** Continue a parked queue (and failed items). */
    fun resume(ctx: Context) {
        _state.update {
            val queue = it.queue + it.failed
            it.copy(
                queue = queue,
                failed = emptyList(),
                phase = if (queue.isNotEmpty() || it.active != null) TransferPhase.RUNNING else TransferPhase.IDLE,
                parkReason = null,
            )
        }
        journal()
        if (_state.value.pending > 0) DownloadService.start(ctx)
    }

    fun pause() = _state.update { if (it.pending > 0) it.copy(phase = TransferPhase.PAUSED) else it }

    fun unpause() = _state.update { if (it.phase == TransferPhase.PAUSED) it.copy(phase = TransferPhase.RUNNING) else it }

    /** Stop for now; the queue stays on disk for [resume]. */
    fun park(ctx: Context) {
        _state.update { it.copy(phase = TransferPhase.PARKED, parkReason = ParkReason.USER) }
        DownloadService.stop(ctx)
    }

    /** Before a user disconnect / power-off: park instead of reconnecting. */
    fun parkIfPending(ctx: Context) {
        if (_state.value.pending > 0) park(ctx)
    }

    /** Work the worker should keep draining (vs. stop the service). */
    val hasRunnableWork: Boolean
        get() = _state.value.let { it.pending > 0 && it.phase != TransferPhase.PARKED }

    /** Forget queued and failed work. */
    fun discard(ctx: Context) {
        generation++
        parkStrikes.clearAll()
        DownloadService.stop(ctx)
        _state.value = TransferState(done = _state.value.done)
        store.saveQueue(emptyList())
        downloader.pruneStaging(all = true)
    }

    fun clearHistory() = store.clearHistory()

    /** Camera paths saved on this phone and still present. */
    fun savedPaths(): Set<String> = tolerate("saved-state check") {
        val history = store.history()
        val present = media.stillSaved(history)
        // Deleted on the phone: forget it, so saving it again works.
        store.forget(history.filter { it.path !in present })
        present
    } ?: emptySet()

    // -- worker (DownloadService) -----------------------------------------------------

    /** Drain the queue. Returns when empty, parked, or cancelled. */
    suspend fun run(): Unit = workerLock.withLock { drain() }

    private suspend fun drain(): Unit = withContext(Dispatchers.IO) {
        val gen = generation
        while (true) {
            // Pause gate: hold here until unpaused or parked. A long pause
            // parks, so the foreground service doesn't idle for hours.
            val s = withTimeoutOrNull(MAX_PAUSE_MS) { _state.first { it.phase != TransferPhase.PAUSED } }
            if (s == null) {
                _state.update { it.copy(phase = TransferPhase.PARKED, parkReason = ParkReason.USER) }
                return@withContext
            }
            if (s.phase == TransferPhase.PARKED) return@withContext
            val item = takeNext() ?: break
            val outcome = attempt(item)
            // Discarded meanwhile: the queue was reset, don't write into it.
            if (gen != generation) return@withContext
            when (outcome) {
                Outcome.Done -> {
                    parkStrikes.clear(item.key)
                    finish(item, ok = true)
                }
                Outcome.Failed -> {
                    parkStrikes.clear(item.key)
                    finish(item, ok = false)
                }
                Outcome.Requeue -> requeueActive()
                Outcome.LinkLost, Outcome.NoCamera -> {
                    // The same file losing the link mid-transfer again and
                    // again (e.g. one the camera can't send) must not block
                    // the queue. "No camera at all" says nothing about the file.
                    if (outcome == Outcome.LinkLost && parkStrikes.strike(item.key)) {
                        _state.update { it.copy(failed = it.failed + item) }
                        finish(item, ok = false)
                        continue
                    }
                    requeueActive()
                    _state.update { it.copy(phase = TransferPhase.PARKED, parkReason = ParkReason.LINK_LOST) }
                    return@withContext
                }
            }
        }
        _state.update { it.copy(phase = if (it.failed.isEmpty()) TransferPhase.IDLE else TransferPhase.PARKED) }
        journal()
    }

    private enum class Outcome { Done, Failed, Requeue, LinkLost, NoCamera }

    /**
     * Download with recovery: link failures wait for the session to
     * reconnect and resume from the staged bytes; camera refusals fail the
     * item; pause/park requeue it.
     */
    private suspend fun attempt(item: DlItem): Outcome {
        var linkErrors = 0
        while (true) {
            val cam = CameraSession.camera ?: run {
                setPhase(TransferPhase.WAITING)
                // Never connect on our own: an idle session means the user
                // disconnected (or nothing is reachable) -> park.
                CameraSession.await(connectIfIdle = false)
            } ?: return Outcome.NoCamera
            // A camera in REC/SHUTTER (shooting) holds the mode: say so.
            if (cam.gate.mode.value.let { it != null && it != CamMode.PLAY }) setPhase(TransferPhase.WAITING)
            try {
                coroutineScope {
                    val watcher = launch {
                        _state.first { it.phase == TransferPhase.PAUSED || it.phase == TransferPhase.PARKED }
                        throw PausedSignal()
                    }
                    var lastBytes = 0L
                    var lastAt = System.currentTimeMillis()
                    downloader.download(cam, item, onSaved = { store.markDone(item) }) { p ->
                        val now = System.currentTimeMillis()
                        val dt = now - lastAt
                        val bps = if (dt >= 500 && p.bytes >= lastBytes) (p.bytes - lastBytes) * 1000 / dt else -1
                        if (bps >= 0) {
                            lastBytes = p.bytes
                            lastAt = now
                        }
                        _state.update {
                            it.copy(
                                phase = if (it.phase == TransferPhase.WAITING) TransferPhase.RUNNING else it.phase,
                                activeBytes = p.bytes,
                                activeTotal = p.total,
                                speedBps = if (bps >= 0) bps else it.speedBps,
                            )
                        }
                    }
                    watcher.cancel()
                }
                cam.keepAlive()
                return Outcome.Done
            } catch (_: PausedSignal) {
                return Outcome.Requeue
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Diag.warn("${item.name}: transfer attempt failed", e)
                if (e is LocalSaveException || !e.isLinkFailure()) {
                    _state.update { it.copy(failed = it.failed + item) }
                    return Outcome.Failed
                }
                CameraSession.report(cam, e)
                if (++linkErrors > MAX_LINK_RETRIES) return Outcome.LinkLost
                setPhase(TransferPhase.WAITING)
                kotlinx.coroutines.delay(1_000L * linkErrors)
            }
        }
    }

    private class PausedSignal : Exception()

    private fun takeNext(): DlItem? {
        var next: DlItem? = null
        _state.update { s ->
            next = s.queue.firstOrNull { !store.isDone(it) }
            val rest = s.queue.dropWhile { it !== next }.drop(1)
            s.copy(
                queue = rest,
                active = next,
                activeBytes = 0,
                activeTotal = next?.sizeBytes ?: 0,
                speedBps = 0,
                phase = if (next != null && s.phase != TransferPhase.PAUSED) TransferPhase.RUNNING else s.phase,
            )
        }
        journal()
        return next
    }

    private fun finish(item: DlItem, ok: Boolean) {
        _state.update { it.copy(active = null, speedBps = 0, done = it.done + if (ok) 1 else 0) }
        journal()
    }

    private fun requeueActive() {
        _state.update { s ->
            s.copy(queue = listOfNotNull(s.active) + s.queue, active = null, speedBps = 0)
        }
        journal()
    }

    /** Called by the service when it dies with work in flight. */
    fun onWorkerStopped() {
        requeueActive()
        _state.update {
            if (it.pending > 0 && it.phase != TransferPhase.PAUSED) {
                it.copy(phase = TransferPhase.PARKED, parkReason = it.parkReason ?: ParkReason.USER)
            } else if (it.pending == 0 && it.failed.isEmpty()) {
                it.copy(phase = TransferPhase.IDLE)
            } else {
                it
            }
        }
    }

    private fun setPhase(p: TransferPhase) = _state.update {
        if (it.phase == TransferPhase.PAUSED || it.phase == TransferPhase.PARKED) it else it.copy(phase = p)
    }

    private fun journal() {
        val s = _state.value
        store.saveQueue(listOfNotNull(s.active) + s.queue + s.failed)
    }

    private const val MAX_LINK_RETRIES = 3
    private const val MAX_PARK_STRIKES = 3
    private const val MAX_PAUSE_MS = 10 * 60_000L
}
