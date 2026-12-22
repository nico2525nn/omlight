package com.omlight.ui.shoot

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.omlight.opc.ShootingCamera
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The liveview stream: at most one, restarts wait for the old one's cleanup. */
class LiveviewController<C : ShootingCamera>(
    private val scope: CoroutineScope,
    private val report: (C, Throwable) -> Unit,
) {
    /** Latest JPEG, null while nothing is received. */
    var frame by mutableStateOf<ByteArray?>(null)
        private set
    var on by mutableStateOf(false)
        private set
    /** The stream died (tap to retry). */
    var failed by mutableStateOf(false)
        private set

    private var job: Job? = null

    fun start(cam: C) {
        val prev = job
        if (prev != null && prev.isActive) return
        job = scope.launch {
            // A stopping stream still sends `stopliveview`: let it finish
            // first so it can't kill the stream we're about to start. Even
            // when we are cancelled meanwhile: the next start waits for us only.
            withContext(NonCancellable) { prev?.join() }
            ensureActive()
            on = true
            failed = false
            try {
                cam.liveView { frame = it }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                report(cam, e)
                failed = true
            } finally {
                on = false
                frame = null
            }
        }
    }

    /** The job stays referenced so [start] can wait for its cleanup. */
    fun stop() {
        job?.cancel()
    }

    suspend fun stopAndWait() {
        job?.cancelAndJoin()
    }
}
