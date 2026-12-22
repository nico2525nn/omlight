package com.omlight.ui.shoot

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.omlight.opc.HttpStatusException
import com.omlight.opc.ShootingCamera
import com.omlight.opc.TakeFailedException
import com.omlight.opc.isLinkFailure
import com.omlight.opc.tolerate
import com.omlight.ui.common.CameraActions
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay

/** Still pictures: single shots and the interval timer. */
class StillShooter<C : ShootingCamera>(
    private val actions: CameraActions<C>,
    private val live: LiveviewController<C>,
    /** Start liveview again if the shoot tab still wants it. */
    private val resumeLive: () -> Unit,
    private val onLibraryChanged: () -> Unit,
) {
    var busy by mutableStateOf(false)
        private set
    var lastShot by mutableStateOf<ByteArray?>(null)
        private set
    /** Interval shooting: shots left, 0 when idle. */
    var intervalLeft by mutableIntStateOf(0)
        private set

    private var intervalJob: Job? = null

    /** One shot; [at] (0..1 fractions of the frame) focuses there first. */
    fun shoot(cam: C, at: Pair<Float, Float>? = null) {
        if (busy || intervalLeft > 0) return
        busy = true
        actions.launch(cam, ::describe) {
            try {
                take(cam, at)
                lastShot = tolerate("last shot preview") { cam.lastShot() } ?: lastShot
                onLibraryChanged()
            } finally {
                busy = false
            }
        }
    }

    fun startInterval(cam: C, count: Int, seconds: Int) {
        if (busy || intervalLeft > 0) return
        intervalLeft = count
        intervalJob = actions.launch(cam, { e -> "インターバル撮影を中断しました: ${describe(e)}" }) {
            try {
                for (i in 0 until count) {
                    intervalLeft = count - i
                    busy = true
                    try {
                        take(cam, null)
                    } finally {
                        busy = false
                    }
                    if (i + 1 < count) delay(seconds * 1000L)
                }
                actions.show("インターバル撮影が終わりました ($count 枚)")
            } finally {
                intervalLeft = 0
                onLibraryChanged()
            }
        }
    }

    fun stopInterval() {
        intervalJob?.cancel()
    }

    /**
     * During liveview the take joins the stream (REC); bodies that refuse
     * it there but have remote release get liveview paused for the
     * two-stage shutter.
     */
    private suspend fun take(cam: C, at: Pair<Float, Float>?) {
        try {
            cam.takePicture(at?.let { cam.framePoint(it.first, it.second) })
        } catch (e: HttpStatusException) {
            // Busy (503) is transient: report it, don't tear down liveview.
            if (e.isBusy || !(cam.liveViewActive.value && cam.profile.shutterMode)) throw e
            live.stopAndWait()
            try {
                cam.takePicture()
            } finally {
                resumeLive()
            }
        }
    }

    private fun describe(e: Exception): String = when {
        e is TakeFailedException && e.focusFailed -> "ピントが合いませんでした"
        e is HttpStatusException && e.isBusy -> "カメラが書き込み中です"
        e.isLinkFailure() -> "カメラが応答しません"
        else -> "撮影できませんでした"
    }
}

/** Liveview pixel for a tap given as 0..1 fractions of the frame. */
internal fun ShootingCamera.framePoint(fx: Float, fy: Float): Pair<Int, Int> {
    val (w, h) = liveViewDims
    return (fx * (w - 1)).toInt() to (fy * (h - 1)).toInt()
}
