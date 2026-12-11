package com.omlight.opc

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * The camera is a single-mode device: thumbnails/downloads need PLAY,
 * liveview/shooting need REC, remote release needs SHUTTER. Switching
 * mode under someone else's feet kills their work (a PLAY switch drops
 * the RTP liveview mid-frame).
 *
 * The gate is a mode-keyed shared lock:
 * - holders of the SAME mode run concurrently;
 * - a different mode waits until every holder has left, then switches once;
 * - interactive modes (REC, SHUTTER) win: while one waits, new PLAY
 *   arrivals queue behind it, so a grid full of thumbnails or a transfer
 *   queue can't starve the liveview. Interactive arrivals always join their
 *   own mode, so a shot during liveview never waits on the liveview.
 *
 * The believed mode is cleared before every switch and set only on
 * success: a switch cut short (cancelled, timed out) forces the next
 * holder to switch explicitly instead of trusting a stale mode.
 */
class ModeGate(private val switcher: suspend (CamMode) -> Unit) {

    private val lock = Mutex()
    private var current: CamMode? = null
    private var holders = 0
    private var interactiveWaiting = 0

    /** Bumps on every release; waiters re-check on change. */
    private val tick = MutableStateFlow(0L)

    private val _mode = MutableStateFlow<CamMode?>(null)
    /** Mode the camera is believed to be in. */
    val mode: StateFlow<CamMode?> = _mode.asStateFlow()

    /** Run [block] with the camera in [want]. */
    suspend fun <T> with(want: CamMode, block: suspend () -> T): T {
        acquire(want)
        try {
            return block()
        } finally {
            withContext(NonCancellable) {
                lock.withLock { holders-- }
                tick.value++
            }
        }
    }

    /** Run [block] in whatever mode is current (PLAY when unknown). */
    suspend fun <T> withAny(block: suspend () -> T): T =
        with(lock.withLock { current } ?: CamMode.PLAY, block)

    private suspend fun acquire(want: CamMode) {
        val interactive = want != CamMode.PLAY
        var registered = false
        try {
            while (true) {
                val seen = tick.value
                val got = lock.withLock {
                    val yieldToInteractive = !interactive && interactiveWaiting > 0
                    val ok = when {
                        current == want && !yieldToInteractive -> true
                        holders == 0 && !yieldToInteractive -> {
                            current = null
                            _mode.value = null
                            switcher(want)
                            current = want
                            _mode.value = want
                            true
                        }
                        else -> false
                    }
                    if (ok) {
                        holders++
                        if (registered) interactiveWaiting--
                        registered = false
                    } else if (interactive && !registered) {
                        interactiveWaiting++
                        registered = true
                    }
                    ok
                }
                if (got) return
                tick.first { it != seen }
            }
        } finally {
            if (registered) {
                withContext(NonCancellable) {
                    lock.withLock { interactiveWaiting-- }
                    tick.value++
                }
            }
        }
    }

    /** Record the mode the body is already in, without sending a switch. */
    suspend fun assume(m: CamMode) {
        lock.withLock {
            if (holders == 0) {
                current = m
                _mode.value = m
            }
        }
    }
}
