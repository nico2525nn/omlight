package com.omlight.transfer

import com.omlight.opc.Diag
import com.omlight.opc.isLinkFailure
import com.omlight.opc.tolerate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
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

enum class ParkReason { USER, LINK_LOST, STORAGE_FULL }

/** Where the engine gets its camera ([C]: the app's camera handle). */
interface TransferCameras<C> {
    /** Connected camera now, or null. */
    val current: C?

    /** Wait through a reconnect in progress. Never connects on its own: null = no camera. */
    suspend fun awaitReconnect(): C?

    /** Whether the camera is held in a shooting mode (downloads wait for it). */
    fun shooting(cam: C): Flow<Boolean>

    /** A failure while talking to [cam] (link failures start recovery). */
    fun report(cam: C, error: Throwable)

    suspend fun keepAlive(cam: C)
}

/** Fetch one item and save it on the phone; [onSaved] runs once it is saved. */
fun interface TransferFetcher<C> {
    suspend fun fetch(cam: C, item: DlItem, onSaved: () -> Unit, onProgress: (bytes: Long, total: Long) -> Unit)
}

/**
 * The download queue: single source of truth for the UI, the notification
 * and the worker. Android-free: the camera, the fetch and the persistence
 * are injected, so the queue rules are unit-tested. The queue (active item
 * first) is journaled on every change.
 */
class TransferEngine<C>(
    private val journal: TransferJournal,
    private val cameras: TransferCameras<C>,
    private val fetcher: TransferFetcher<C>,
    private val now: () -> Long = System::currentTimeMillis,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {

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

    /** Pick up a queue left by an earlier process, parked. */
    fun restore() {
        val leftover = journal.loadQueue().filterNot(journal::isDone)
        if (leftover.isNotEmpty()) {
            _state.value = TransferState(phase = TransferPhase.PARKED, queue = leftover, parkReason = ParkReason.USER)
        }
    }

    // -- commands (UI) ------------------------------------------------------------

    /** Queue files that aren't saved or queued yet. True when there is work to run. */
    fun enqueue(items: List<DlItem>): Boolean {
        _state.update { s ->
            val known = s.pendingPaths + listOfNotNull(s.active?.path)
            val fresh = items.distinctBy { it.path }.filter { it.path !in known && !journal.isDone(it) }
            val next = s.copy(
                queue = s.queue + fresh,
                // A new batch counts from zero ("1/3", not "14/16").
                done = if (s.phase == TransferPhase.IDLE && fresh.isNotEmpty()) 0 else s.done,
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
        return _state.value.pending > 0
    }

    /** Continue a parked queue (and failed items). True when there is work to run. */
    fun resume(): Boolean {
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
        return _state.value.pending > 0
    }

    fun pause() = _state.update { if (it.pending > 0) it.copy(phase = TransferPhase.PAUSED) else it }

    fun unpause() = _state.update { if (it.phase == TransferPhase.PAUSED) it.copy(phase = TransferPhase.RUNNING) else it }

    /** Stop for now; the queue stays journaled for [resume]. */
    fun park() = _state.update { it.copy(phase = TransferPhase.PARKED, parkReason = ParkReason.USER) }

    /** Park when there is work (before a user disconnect). True when it parked. */
    fun parkIfPending(): Boolean {
        if (_state.value.pending == 0) return false
        park()
        return true
    }

    /** Work the worker should keep draining (vs. stop). */
    val hasRunnableWork: Boolean
        get() = _state.value.let { it.pending > 0 && it.phase != TransferPhase.PARKED }

    /** Forget queued and failed work. */
    fun discard() {
        generation++
        parkStrikes.clearAll()
        _state.value = TransferState(done = _state.value.done)
        journal()
    }

    fun clearHistory() = journal.clearHistory()

    /**
     * Camera paths saved on this phone and still present ([stillSaved]
     * answers that). Files deleted on the phone are forgotten, so saving
     * them again works.
     */
    fun savedPaths(stillSaved: (List<DlItem>) -> Set<String>): Set<String> = tolerate("saved-state check") {
        val history = journal.history()
        val present = stillSaved(history)
        journal.forget(history.filter { it.path !in present })
        present
    } ?: emptySet()

    // -- worker -------------------------------------------------------------------

    /** Drain the queue. Returns when empty, parked, or cancelled. */
    suspend fun run(): Unit = workerLock.withLock { drain() }

    /** Called when the worker died with work in flight. */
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

    private suspend fun drain(): Unit = withContext(io) {
        val gen = generation
        while (true) {
            // Pause gate: hold here until unpaused or parked. A long pause
            // parks, so the foreground service doesn't idle for hours.
            val s = withTimeoutOrNull(MAX_PAUSE_MS) { _state.first { it.phase != TransferPhase.PAUSED } }
            if (s == null) park()
            if (_state.value.phase == TransferPhase.PARKED) break
            val item = takeNext() ?: if (hasRunnableWork) continue else break
            val outcome = attempt(item)
            // Discarded meanwhile: the queue was reset, don't write into it.
            if (gen != generation) return@withContext
            when (outcome) {
                Outcome.Done -> {
                    parkStrikes.clear(item.key)
                    finish(ok = true)
                }
                Outcome.Failed -> {
                    parkStrikes.clear(item.key)
                    _state.update { it.copy(failed = it.failed + item) }
                    finish(ok = false)
                }
                Outcome.Requeue -> requeueActive()
                Outcome.LinkLost, Outcome.NoCamera -> {
                    // The same file losing the link mid-transfer again and
                    // again (e.g. one the camera can't send) must not block
                    // the queue. "No camera at all" says nothing about the file.
                    if (outcome == Outcome.LinkLost && parkStrikes.strike(item.key)) {
                        _state.update { it.copy(failed = it.failed + item) }
                        finish(ok = false)
                        continue
                    }
                    requeueActive(park = ParkReason.LINK_LOST)
                }
                // Every other file would fail the same way: wait for the user.
                Outcome.StorageFull -> requeueActive(park = ParkReason.STORAGE_FULL)
            }
        }
        // Work added since the last look stays runnable: the caller goes on.
        _state.update {
            when {
                it.pending > 0 -> it
                it.failed.isEmpty() -> it.copy(phase = TransferPhase.IDLE, parkReason = null)
                else -> it.copy(phase = TransferPhase.PARKED)
            }
        }
        journal()
    }

    private enum class Outcome { Done, Failed, Requeue, LinkLost, NoCamera, StorageFull }

    /** One item, dropped the moment the user pauses, parks or discards. */
    private suspend fun attempt(item: DlItem): Outcome = try {
        coroutineScope {
            val watcher = launch {
                _state.first { !it.isWorking }
                throw StopSignal()
            }
            transfer(item).also { watcher.cancel() }
        }
    } catch (_: StopSignal) {
        // Too late to stop a file that was already being saved: it counts.
        if (journal.isDone(item)) Outcome.Done else Outcome.Requeue
    }

    private class StopSignal : Exception()

    /**
     * Download with recovery: link failures wait for the session to
     * reconnect and resume from the staged bytes; camera refusals and
     * phone-side save failures fail the item.
     */
    private suspend fun transfer(item: DlItem): Outcome {
        var linkErrors = 0
        while (true) {
            val cam = cameras.current ?: run {
                setPhase(TransferPhase.WAITING)
                cameras.awaitReconnect()
            } ?: return Outcome.NoCamera
            try {
                fetch(cam, item)
                cameras.keepAlive(cam)
                return Outcome.Done
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Diag.warn("${item.name}: transfer attempt failed", e)
                if (e is LocalSaveException) return if (e.storageFull) Outcome.StorageFull else Outcome.Failed
                if (!e.isLinkFailure()) return Outcome.Failed
                cameras.report(cam, e)
                if (++linkErrors > MAX_LINK_RETRIES) return Outcome.LinkLost
                setPhase(TransferPhase.WAITING)
                delay(1_000L * linkErrors)
            }
        }
    }

    /** One fetch; shows [TransferPhase.WAITING] while shooting holds the camera. */
    private suspend fun fetch(cam: C, item: DlItem) = coroutineScope {
        val shooting = launch {
            cameras.shooting(cam).collect { if (it) setPhase(TransferPhase.WAITING) }
        }
        val speed = SpeedMeter(now)
        fetcher.fetch(cam, item, onSaved = { journal.markDone(item) }) { bytes, total ->
            val bps = speed.sample(bytes)
            _state.update {
                it.copy(
                    phase = if (it.phase == TransferPhase.WAITING) TransferPhase.RUNNING else it.phase,
                    activeBytes = bytes,
                    activeTotal = total,
                    speedBps = bps ?: it.speedBps,
                )
            }
        }
        shooting.cancel()
    }

    /** Bytes/s over windows of at least 500 ms; null between samples. */
    private class SpeedMeter(private val now: () -> Long) {
        private var lastBytes = 0L
        private var lastAt = now()

        fun sample(bytes: Long): Long? {
            val t = now()
            val dt = t - lastAt
            if (dt < 500 || bytes < lastBytes) return null
            return ((bytes - lastBytes) * 1000 / dt).also {
                lastBytes = bytes
                lastAt = t
            }
        }
    }

    /** Activate the next unsaved item; null when there is none or the user just stopped us. */
    private fun takeNext(): DlItem? {
        val s = _state.updateAndGet { s ->
            if (!s.isWorking) return@updateAndGet s
            val next = s.queue.firstOrNull { !journal.isDone(it) }
            s.copy(
                queue = s.queue.dropWhile { it !== next }.drop(1),
                active = next,
                activeBytes = 0,
                activeTotal = next?.sizeBytes ?: 0,
                speedBps = 0,
                phase = TransferPhase.RUNNING,
            )
        }
        journal()
        return s.active
    }

    private fun finish(ok: Boolean) {
        _state.update {
            it.copy(
                active = null,
                speedBps = 0,
                done = it.done + if (ok) 1 else 0,
                // Paused while the last file was being written: nothing left to pause.
                phase = if (it.queue.isEmpty() && it.phase == TransferPhase.PAUSED) TransferPhase.RUNNING else it.phase,
            )
        }
        journal()
    }

    private fun requeueActive(park: ParkReason? = null) {
        _state.update { s ->
            s.copy(
                queue = listOfNotNull(s.active) + s.queue,
                active = null,
                speedBps = 0,
                phase = if (park != null) TransferPhase.PARKED else s.phase,
                parkReason = park ?: s.parkReason,
            )
        }
        journal()
    }

    private fun setPhase(p: TransferPhase) = _state.update {
        if (it.phase == TransferPhase.PAUSED || it.phase == TransferPhase.PARKED) it else it.copy(phase = p)
    }

    /** Reading the state and writing it are one step: a stale write could drop work the UI just added. */
    private fun journal() = synchronized(journalLock) {
        val s = _state.value
        journal.saveQueue(listOfNotNull(s.active) + s.queue + s.failed)
    }

    private val journalLock = Any()

    companion object {
        private const val MAX_LINK_RETRIES = 3
        private const val MAX_PARK_STRIKES = 3
        const val MAX_PAUSE_MS = 10 * 60_000L
    }
}
