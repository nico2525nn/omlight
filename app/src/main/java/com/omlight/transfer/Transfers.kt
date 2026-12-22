package com.omlight.transfer

import android.content.Context
import androidx.annotation.VisibleForTesting
import com.omlight.opc.CamMode
import com.omlight.opc.OpcCamera
import com.omlight.session.CameraSession
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map

/**
 * The app's transfer queue: a [TransferEngine] wired to the camera
 * session, the downloader, SQLite and [DownloadService]. Only the Android
 * side effects (starting the service, staging files) live here;
 * the queue rules are in the engine.
 */
object Transfers {

    private lateinit var engine: TransferEngine<*>
    private lateinit var media: MediaLibrary
    private lateinit var downloader: Downloader

    val state: StateFlow<TransferState> get() = engine.state

    fun init(ctx: Context) {
        media = MediaLibrary(ctx)
        downloader = Downloader(ctx.cacheDir, media)
        engine = TransferEngine(
            journal = SqliteTransferJournal.open(ctx),
            cameras = SessionCameras,
            fetcher = { cam, item, onSaved, onProgress ->
                downloader.download(cam, item, onSaved) { p -> onProgress(p.bytes, p.total) }
            },
        )
        engine.restore()
        downloader.pruneStaging()
    }

    /** Swap the engine (returns the old one), so tests can host [DownloadService] without a camera. */
    @VisibleForTesting
    internal fun swap(other: TransferEngine<*>): TransferEngine<*> = engine.also { engine = other }

    /** Queue files that aren't saved or queued yet, and start. */
    fun enqueue(ctx: Context, items: List<DlItem>) {
        if (engine.enqueue(items)) DownloadService.start(ctx)
    }

    /** Continue a parked queue (and failed items). */
    fun resume(ctx: Context) {
        if (engine.resume()) DownloadService.start(ctx)
    }

    fun pause() = engine.pause()

    fun unpause() = engine.unpause()

    /** Stop for now; the queue stays on disk for [resume]. The service ends itself. */
    fun park() = engine.park()

    /** Before a user disconnect / power-off: park instead of reconnecting. */
    fun parkIfPending() {
        engine.parkIfPending()
    }

    /** Work the worker should keep draining (vs. stop the service). */
    val hasRunnableWork: Boolean get() = engine.hasRunnableWork

    /** Forget queued and failed work. */
    fun discard() {
        // Staging first: with the storage full this makes room for the rest.
        downloader.pruneStaging(all = true)
        engine.discard()
    }

    fun clearHistory() = engine.clearHistory()

    /** Camera paths saved on this phone and still present. */
    fun savedPaths(): Set<String> = engine.savedPaths(media::stillSaved)

    /** Drain the queue ([DownloadService] hosts this). */
    suspend fun run() = engine.run()

    /** Called by the service when it dies with work in flight. */
    fun onWorkerStopped() = engine.onWorkerStopped()

    /** The engine's view of [CameraSession]. */
    private object SessionCameras : TransferCameras<OpcCamera> {
        override val current: OpcCamera? get() = CameraSession.camera

        // Never connect on our own: an idle session means the user
        // disconnected (or nothing is reachable).
        override suspend fun awaitReconnect(): OpcCamera? = CameraSession.await(connectIfIdle = false)

        // A camera in REC/SHUTTER (shooting) holds the mode.
        override fun shooting(cam: OpcCamera): Flow<Boolean> =
            cam.gate.mode.map { it != null && it != CamMode.PLAY }

        override fun report(cam: OpcCamera, error: Throwable) = CameraSession.report(cam, error)

        override suspend fun keepAlive(cam: OpcCamera) = cam.keepAlive()
    }
}
