package com.omlight.ui.common

import com.omlight.opc.OpcCamera
import com.omlight.session.CameraSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Runs camera commands for the UI. A failure is reported (logged; a dropped
 * link starts recovery) and turned into a message for the user, or silence
 * when there is nothing useful to say. Cancellation passes through.
 */
class CameraActions<C>(
    private val scope: CoroutineScope,
    private val report: (C, Throwable) -> Unit,
    val show: (String) -> Unit,
) {
    fun launch(cam: C, failure: (Exception) -> String?, block: suspend () -> Unit): Job = scope.launch {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            report(cam, e)
            failure(e)?.let(show)
        }
    }

    fun launch(cam: C, failure: String, block: suspend () -> Unit): Job = launch(cam, { failure }, block)
}

/** [CameraActions] on the app's session and snackbar. */
fun cameraActions(scope: CoroutineScope): CameraActions<OpcCamera> =
    CameraActions(scope, CameraSession::report, Messages::show)
