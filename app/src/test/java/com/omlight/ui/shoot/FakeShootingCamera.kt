package com.omlight.ui.shoot

import com.omlight.opc.CamProp
import com.omlight.opc.CameraInfo
import com.omlight.opc.CameraProfile
import com.omlight.opc.Capabilities
import com.omlight.opc.ConnectMode
import com.omlight.opc.ShootingCamera
import com.omlight.opc.ZoomDir
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext

/** Records what the shoot tab asks for; [fail] makes a command throw once per entry. */
class FakeShootingCamera(shutterMode: Boolean = true) : ShootingCamera {

    val log = ArrayList<String>()
    val fail = HashMap<String, ArrayDeque<Exception>>()

    fun failNext(cmd: String, vararg e: Exception) {
        fail.getOrPut(cmd) { ArrayDeque() }.addAll(e)
    }

    private fun did(cmd: String, detail: Any = "") {
        log += "$cmd$detail"
        fail[cmd]?.removeFirstOrNull()?.let { throw it }
    }

    override val profile = CameraProfile.resolve(ConnectMode.PRIVATE, CameraInfo("Fake"), Capabilities())
        .copy(shutterMode = shutterMode, remote = true)
    override val liveViewActive = MutableStateFlow(false)
    override val liveViewDims = 640 to 480

    override suspend fun liveView(onFrame: suspend (ByteArray) -> Unit) {
        did("live+")
        liveViewActive.value = true
        try {
            onFrame(byteArrayOf(1))
            awaitCancellation()
        } finally {
            // Like the real one: `stopliveview` still goes out after a cancel.
            withContext(NonCancellable) { delay(500) }
            liveViewActive.value = false
            log += "live-"
        }
    }

    override suspend fun takePicture(point: Pair<Int, Int>?) = did("take", point ?: "")
    override suspend fun lastShot() = byteArrayOf(7).also { did("last") }
    override suspend fun movie(start: Boolean) = did("movie", start)
    override suspend fun afLock(x: Int, y: Int) = did("af", x to y)
    override suspend fun afRelease() = did("afoff")
    override suspend fun zoom(dir: ZoomDir, start: Boolean) {
        // The press takes longer than the release: order must still hold.
        delay(if (start) 200 else 10)
        did("zoom", start)
    }
    override suspend fun selfTimer(on: Boolean) = did("timer", on)
    override suspend fun props(): List<CamProp> = listOf(CamProp("wbvalue", "0", true, listOf("0", "18"))).also { did("props") }
    override suspend fun setProp(name: String, value: String) = did("set", "$name=$value")
}
