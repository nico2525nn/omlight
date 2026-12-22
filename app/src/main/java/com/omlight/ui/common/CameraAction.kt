package com.omlight.ui.common

import com.omlight.opc.OpcCamera
import com.omlight.session.CameraSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Run a camera command for the UI. A failure is reported to the session
 * (logged; a dropped link starts recovery) and [failure] picks the message
 * to show for it (null: say nothing). Cancellation passes through.
 */
fun CoroutineScope.launchCameraAction(
    cam: OpcCamera,
    failure: (Exception) -> String?,
    block: suspend () -> Unit,
): Job = launch {
    try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        CameraSession.report(cam, e)
        failure(e)?.let(Messages::show)
    }
}

/** [launchCameraAction] with one message for any failure. */
fun CoroutineScope.launchCameraAction(cam: OpcCamera, failure: String?, block: suspend () -> Unit): Job =
    launchCameraAction(cam, { failure }, block)
