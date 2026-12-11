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
 * The gate is a mode-keyed shared lock: any number of holders of the
 * SAME mode run concurrently; a different mode waits until every holder
 * has left, then switches once. Same-mode arrivals always join, so a
 * shot taken during liveview (both REC) never waits on the liveview.
 */
class ModeGate(private val switcher: suspend (CamMode) -> Unit) {

    private val lock = Mutex()
    private var current: CamMode? = null
    private var holders = 0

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
        while (true) {
            val seen = tick.value
            val got = lock.withLock {
                when {
                    current == want -> true
                    holders == 0 -> {
                        switcher(want)
                        current = want
                        _mode.value = want
                        true
                    }
                    else -> false
                }.also { if (it) holders++ }
            }
            if (got) return
            tick.first { it != seen }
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

    /**
     * Forget the believed mode (a raw command moved the body). The next
     * acquirer switches explicitly. No-op while held.
     */
    suspend fun invalidate() {
        lock.withLock {
            if (holders == 0) {
                current = null
                _mode.value = null
            }
        }
    }
}
