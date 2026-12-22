package com.omlight.ui.shoot

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.omlight.opc.CameraProfile
import com.omlight.opc.OpcCamera
import com.omlight.opc.ZoomDir
import com.omlight.session.CameraSession
import com.omlight.session.SessionState
import com.omlight.ui.common.cameraActions
import kotlinx.coroutines.launch

/**
 * The shoot tab: follows the session's camera and hands it to [live],
 * [stills] and [controls], which hold the actual state and rules.
 */
class ShootViewModel : ViewModel() {

    var profile by mutableStateOf<CameraProfile?>(null)
        private set

    private var camera: OpcCamera? = null
    private var lastModel: String? = null

    /** Shoot tab on screen (independent of whether the camera is known yet). */
    private var tabVisible = false

    private val actions = cameraActions(viewModelScope)
    val live = LiveviewController<OpcCamera>(viewModelScope, CameraSession::report)
    val stills = StillShooter(actions, live, ::startLive, CameraSession::notifyLibraryChanged)
    val controls = CameraControls(actions, CameraSession::notifyLibraryChanged)

    init {
        viewModelScope.launch {
            CameraSession.state.collect { s ->
                val cam = (s as? SessionState.Ready)?.camera
                if (cam === camera) return@collect
                live.stop()
                controls.reset(newBody = cam != null && cam.profile.model != lastModel)
                camera = cam
                profile = cam?.profile
                cam?.let { lastModel = it.profile.model }
                onShown()
            }
        }
    }

    fun setVisible(v: Boolean) {
        tabVisible = v
        if (v) onShown() else live.stop()
    }

    private fun onShown() {
        startLive()
        if (remoteCamera() != null && controls.props.isEmpty()) loadProps()
    }

    fun loadProps() = withCamera(controls::loadProps)

    /** Liveview runs exactly while the shoot tab is on screen. */
    private fun startLive() {
        remoteCamera()?.let(live::start)
    }

    /** The camera, when the tab is showing and the body can shoot remotely. */
    private fun remoteCamera(): OpcCamera? = camera?.takeIf { tabVisible && it.profile.remote }

    fun retryLive() = startLive()

    fun shoot() = withCamera { stills.shoot(it) }

    fun startInterval(count: Int, seconds: Int) = withCamera { stills.startInterval(it, count, seconds) }

    fun stopInterval() = stills.stopInterval()

    /** Tap on liveview: AF lock there, or a touch shutter on bodies without AF-point commands. */
    fun tapLiveview(fx: Float, fy: Float) = withCamera { cam ->
        if (cam.profile.afLock == CameraProfile.AfLock.NONE) stills.shoot(cam, fx to fy)
        else controls.toggleAfLock(cam, fx, fy)
    }

    fun toggleMovie() = withCamera(controls::toggleMovie)

    fun zoom(dir: ZoomDir, start: Boolean) = withCamera { controls.zoom(it, dir, start) }

    fun toggleSelfTimer() = withCamera(controls::toggleSelfTimer)

    fun setProp(name: String, value: String) = withCamera { controls.setProp(it, name, value) }

    private inline fun withCamera(block: (OpcCamera) -> Unit) {
        camera?.let(block)
    }
}
