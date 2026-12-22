package com.omlight.opc

import kotlinx.coroutines.flow.StateFlow

enum class ZoomDir { TELE, WIDE }

/** What the shoot tab does with a camera ([OpcCamera] in the app, a fake in tests). */
interface ShootingCamera {
    val profile: CameraProfile

    /** True while [liveView] streams. */
    val liveViewActive: StateFlow<Boolean>

    /** Liveview frame size in pixels (AF points use these coordinates). */
    val liveViewDims: Pair<Int, Int>

    /** Stream liveview JPEGs until cancelled; throws when the stream dies. */
    suspend fun liveView(onFrame: suspend (ByteArray) -> Unit)

    suspend fun takePicture(point: Pair<Int, Int>? = null)
    suspend fun lastShot(): ByteArray
    suspend fun movie(start: Boolean)
    suspend fun afLock(x: Int, y: Int)
    suspend fun afRelease()
    suspend fun zoom(dir: ZoomDir, start: Boolean)
    suspend fun selfTimer(on: Boolean)
    suspend fun props(): List<CamProp>
    suspend fun setProp(name: String, value: String)
}
