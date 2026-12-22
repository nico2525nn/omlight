package com.omlight.ui.shoot

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.omlight.opc.CamProp
import com.omlight.opc.CameraErrorException
import com.omlight.opc.CameraProfile
import com.omlight.opc.HttpStatusException
import com.omlight.opc.OpcCamera
import com.omlight.opc.TakeFailedException
import com.omlight.opc.UnsupportedException
import com.omlight.opc.isLinkFailure
import com.omlight.opc.tolerate
import com.omlight.session.CameraSession
import com.omlight.session.SessionState
import com.omlight.ui.common.Messages
import com.omlight.ui.common.launchCameraAction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class ShootViewModel(app: Application) : AndroidViewModel(app) {

    /** Latest liveview JPEG. */
    var frame by mutableStateOf<ByteArray?>(null)
        private set
    var liveOn by mutableStateOf(false)
        private set
    /** Liveview could not be received (tap to retry). */
    var liveFailed by mutableStateOf(false)
        private set
    var busy by mutableStateOf(false)
        private set
    var recording by mutableStateOf(false)
        private set
    /** AF lock point (0..1 fractions of the frame), null when none. */
    var afPoint by mutableStateOf<Pair<Float, Float>?>(null)
        private set
    var lastShot by mutableStateOf<ByteArray?>(null)
        private set
    var selfTimer by mutableStateOf(false)
        private set
    /** Interval shooting: shots left, 0 when idle. */
    var intervalLeft by mutableIntStateOf(0)
        private set
    var props by mutableStateOf<List<CamProp>>(emptyList())
        private set
    var profile by mutableStateOf<CameraProfile?>(null)
        private set

    /** Shoot tab on screen (independent of whether the camera is known yet). */
    private var tabVisible = false
    private val visible: Boolean get() = tabVisible && profile?.remote == true
    private var liveJob: Job? = null
    private var intervalJob: Job? = null
    private var camera: OpcCamera? = null
    private val zoomLock = Mutex()

    init {
        viewModelScope.launch {
            CameraSession.state.collect { s ->
                val cam = (s as? SessionState.Ready)?.camera
                if (cam === camera) return@collect
                stopLive()
                camera = cam
                profile = cam?.profile
                props = emptyList()
                afPoint = null
                recording = false
                if (cam != null && visible) {
                    startLive()
                    loadProps()
                }
            }
        }
    }

    /** Liveview runs exactly while the shoot tab is on screen. */
    fun setVisible(v: Boolean) {
        tabVisible = v
        if (visible) {
            startLive()
            if (props.isEmpty()) loadProps()
        } else {
            stopLive()
        }
    }

    private fun startLive() {
        val cam = camera ?: return
        val prev = liveJob
        if (prev != null && prev.isActive && !prev.isCancelled) return
        liveJob = viewModelScope.launch {
            // A stopping stream still sends `stopliveview`: let it finish
            // first so it can't kill the stream we're about to start.
            prev?.cancelAndJoin()
            val me = coroutineContext[Job]
            liveOn = true
            liveFailed = false
            try {
                cam.liveView { frame = it }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                CameraSession.report(cam, e)
                liveFailed = true
            } finally {
                if (liveJob === me) {
                    liveOn = false
                    frame = null
                }
            }
        }
    }

    fun retryLive() {
        if (visible) startLive()
    }

    private suspend fun stopLiveAndWait() {
        liveJob?.let {
            it.cancel()
            it.join()
        }
        liveJob = null
    }

    /** Cancel; the job stays referenced so a restart waits for its cleanup. */
    private fun stopLive() {
        liveJob?.cancel()
    }

    fun shoot(at: Pair<Float, Float>? = null) {
        val cam = camera ?: return
        if (busy) return
        busy = true
        viewModelScope.launchCameraAction(cam, ::shootError) {
            try {
                takeOne(cam, at)
                lastShot = tolerate("last shot preview") { cam.lastShot() } ?: lastShot
                CameraSession.notifyLibraryChanged()
            } finally {
                busy = false
            }
        }
    }

    /**
     * One shot. During liveview the take joins the stream (REC); bodies that
     * refuse a take there but have remote release get liveview paused for
     * the two-stage shutter.
     */
    private suspend fun takeOne(cam: OpcCamera, at: Pair<Float, Float>?) {
        val point = at?.let { (fx, fy) ->
            val (w, h) = cam.liveViewDims
            (fx * (w - 1)).toInt() to (fy * (h - 1)).toInt()
        }
        try {
            cam.takePicture(point)
        } catch (e: HttpStatusException) {
            // Busy (503) is transient: report it, don't tear down liveview.
            if (e.isBusy || !(cam.liveViewActive.value && cam.profile.shutterMode)) throw e
            stopLiveAndWait()
            try {
                cam.takePicture()
            } finally {
                if (visible) startLive()
            }
        }
    }

    fun toggleMovie() {
        val cam = camera ?: return
        val start = !recording
        viewModelScope.launchCameraAction(cam, if (start) "録画を開始できませんでした" else "録画を停止できませんでした") {
            cam.movie(start)
            recording = start
            if (!start) CameraSession.notifyLibraryChanged()
        }
    }

    /** Tap on liveview: lock AF there; tap again to release. */
    fun tapLiveview(fx: Float, fy: Float) {
        val cam = camera ?: return
        // No AF-point commands: the tap is a touch shutter (focus there + shoot).
        if (cam.profile.afLock == CameraProfile.AfLock.NONE) return shoot(fx to fy)
        val failure = { e: Exception ->
            afPoint = null
            if (e is TakeFailedException) "ピントが合いませんでした" else null
        }
        viewModelScope.launchCameraAction(cam, failure) {
            if (afPoint != null) {
                cam.afRelease()
                afPoint = null
            } else {
                val (w, h) = cam.liveViewDims
                cam.afLock((fx * (w - 1)).toInt(), (fy * (h - 1)).toInt())
                afPoint = fx to fy
            }
        }
    }

    fun zoom(dir: OpcCamera.ZoomDir, start: Boolean) {
        val cam = camera ?: return
        // Main.immediate + a FIFO mutex: start/stop reach the camera in
        // press order, so a quick tap can never leave the lens moving.
        // Only a refusal means "this lens can't"; a dropped link is reported as such.
        val failure = { e: Exception ->
            if (start && (e is UnsupportedException || e is CameraErrorException)) "このレンズはズーム操作に対応していません" else null
        }
        viewModelScope.launchCameraAction(cam, failure) {
            zoomLock.withLock { cam.zoom(dir, start) }
        }
    }

    fun toggleSelfTimer() {
        val cam = camera ?: return
        viewModelScope.launchCameraAction(cam, "セルフタイマーを切り替えられませんでした") {
            cam.selfTimer(!selfTimer)
            selfTimer = !selfTimer
        }
    }

    fun startInterval(count: Int, seconds: Int) {
        val cam = camera ?: return
        if (intervalJob?.isActive == true) return
        intervalJob = viewModelScope.launchCameraAction(cam, { e -> "インターバル撮影を中断しました: ${shootError(e)}" }) {
            try {
                for (i in 0 until count) {
                    intervalLeft = count - i
                    busy = true
                    try {
                        takeOne(cam, null)
                    } finally {
                        busy = false
                    }
                    if (i + 1 < count) delay(seconds * 1000L)
                }
                Messages.show("インターバル撮影が終わりました ($count 枚)")
            } finally {
                intervalLeft = 0
                CameraSession.notifyLibraryChanged()
            }
        }
    }

    fun stopInterval() {
        intervalJob?.cancel()
        intervalJob = null
    }

    fun loadProps() {
        val cam = camera ?: return
        viewModelScope.launch {
            props = tolerate("camera properties") { cam.props() } ?: emptyList()
        }
    }

    fun setProp(name: String, value: String) {
        val cam = camera ?: return
        viewModelScope.launchCameraAction(cam, "設定を変更できませんでした") {
            cam.setProp(name, value)
            props = props.map { if (it.name == name) it.copy(value = value) else it }
        }
    }

    private fun shootError(e: Exception): String = when {
        e is TakeFailedException && e.focusFailed -> "ピントが合いませんでした"
        e is TakeFailedException -> "撮影できませんでした"
        e is HttpStatusException && e.isBusy -> "カメラが書き込み中です"
        e.isLinkFailure() -> "カメラが応答しません"
        else -> "撮影できませんでした"
    }
}
