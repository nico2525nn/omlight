package com.omlight.ui.shoot

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.omlight.opc.CamProp
import com.omlight.opc.CameraErrorException
import com.omlight.opc.ShootingCamera
import com.omlight.opc.TakeFailedException
import com.omlight.opc.UnsupportedException
import com.omlight.opc.ZoomDir
import com.omlight.ui.common.CameraActions
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Everything around the shutter: movie, AF lock, zoom, self-timer, exposure settings. */
class CameraControls<C : ShootingCamera>(
    private val actions: CameraActions<C>,
    private val onLibraryChanged: () -> Unit,
) {
    var recording by mutableStateOf(false)
        private set
    /** AF lock point (0..1 fractions of the frame), null when none. */
    var afPoint by mutableStateOf<Pair<Float, Float>?>(null)
        private set
    var selfTimer by mutableStateOf(false)
        private set
    var props by mutableStateOf<List<CamProp>>(emptyList())
        private set

    private val zoomLock = Mutex()

    /**
     * New connection: movie, AF lock and settings are unknown again. The
     * self-timer is a setting of the body, so it only resets for a [newBody].
     */
    fun reset(newBody: Boolean) {
        recording = false
        afPoint = null
        props = emptyList()
        if (newBody) selfTimer = false
    }

    fun toggleMovie(cam: C) {
        val start = !recording
        actions.launch(cam, if (start) "録画を開始できませんでした" else "録画を停止できませんでした") {
            cam.movie(start)
            recording = start
            if (!start) onLibraryChanged()
        }
    }

    /** Lock AF at the point; with a lock held, release it. */
    fun toggleAfLock(cam: C, fx: Float, fy: Float) {
        val failure = { e: Exception ->
            afPoint = null
            if (e is TakeFailedException) "ピントが合いませんでした" else null
        }
        actions.launch(cam, failure) {
            if (afPoint != null) {
                cam.afRelease()
                afPoint = null
            } else {
                val (x, y) = cam.framePoint(fx, fy)
                cam.afLock(x, y)
                afPoint = fx to fy
            }
        }
    }

    /**
     * Press ([start]) / release of a zoom button. The mutex is FIFO: both
     * reach the camera in press order, so a quick tap can never leave the
     * lens moving.
     */
    fun zoom(cam: C, dir: ZoomDir, start: Boolean) {
        // Only a refusal means "this lens can't".
        val failure = { e: Exception ->
            if (start && (e is UnsupportedException || e is CameraErrorException)) {
                "このレンズはズーム操作に対応していません"
            } else {
                null
            }
        }
        actions.launch(cam, failure) { zoomLock.withLock { cam.zoom(dir, start) } }
    }

    fun toggleSelfTimer(cam: C) {
        actions.launch(cam, "セルフタイマーを切り替えられませんでした") {
            cam.selfTimer(!selfTimer)
            selfTimer = !selfTimer
        }
    }

    /** Reload the settings. A failure only hides them: shooting still works. */
    fun loadProps(cam: C) {
        actions.launch(cam, { null }) { props = cam.props() }
    }

    fun setProp(cam: C, name: String, value: String) {
        actions.launch(cam, "設定を変更できませんでした") {
            cam.setProp(name, value)
            props = props.map { if (it.name == name) it.copy(value = value) else it }
        }
    }
}
