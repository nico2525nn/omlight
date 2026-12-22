package com.omlight.ui.gallery

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.omlight.opc.CamEntry
import com.omlight.opc.OpcCamera
import com.omlight.opc.UnsupportedException
import com.omlight.session.CameraSession
import com.omlight.session.SessionState
import com.omlight.transfer.DlItem
import com.omlight.transfer.Transfers
import com.omlight.ui.common.Messages
import com.omlight.ui.common.cameraActions
import com.omlight.ui.common.startOfDay
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** Photos of one day, newest first. */
data class DaySection(val dayStart: Long, val items: List<CamEntry>)

/**
 * The photo library: listing, saved state, viewer position and file
 * actions. Thumbnails live in [thumbnails], the viewer's data in [files].
 */
class GalleryViewModel(app: Application) : AndroidViewModel(app) {

    var entries by mutableStateOf<List<CamEntry>>(emptyList())
        private set
    var sections by mutableStateOf<List<DaySection>>(emptyList())
        private set
    var loaded by mutableStateOf(false)
        private set
    var refreshing by mutableStateOf(false)
        private set
    var saved by mutableStateOf<Set<String>>(emptySet())
        private set
    var oneTime by mutableStateOf(false)
        private set
    var canDelete by mutableStateOf(false)
        private set
    var canClearReservations by mutableStateOf(false)
        private set

    /** Grid row-height level (pinch). Persisted. */
    var zoom by mutableIntStateOf(prefs().getInt(KEY_ZOOM, ZOOM_DEFAULT))
        private set

    /** Fullscreen viewer position (index into [entries]), null when closed. */
    var viewerIndex by mutableStateOf<Int?>(null)
        private set

    private var camera: OpcCamera? = null
    private var refreshJob: Job? = null
    private val actions = cameraActions(viewModelScope)

    val thumbnails = GalleryThumbnails(ThumbStore(app), viewModelScope) { camera }
    val files = FileDetailsLoader(camera = { camera }, thumb = { thumbnails[it] })

    init {
        viewModelScope.launch {
            CameraSession.state.collect { s ->
                val cam = (s as? SessionState.Ready)?.camera
                if (cam != null && cam !== camera) {
                    val first = camera == null || camera?.profile?.model != cam.profile.model
                    camera = cam
                    oneTime = cam.profile.isOneTime
                    canDelete = cam.profile.canErase
                    canClearReservations = cam.profile.canClearReservations
                    if (first) clear()
                    // A refresh still running against the old camera would
                    // swallow this one (and then fail): restart it.
                    refreshJob?.cancel()
                    refresh()
                } else if (s is SessionState.Idle) {
                    refreshJob?.cancel()
                    camera = null
                    clear()
                }
            }
        }
        viewModelScope.launch {
            CameraSession.libraryChanged.debounce(700).collect { refresh() }
        }
        viewModelScope.launch {
            Transfers.state.map { it.done to it.phase }.distinctUntilChanged().collect { reconcileSaved() }
        }
    }

    private fun clear() {
        entries = emptyList()
        sections = emptyList()
        loaded = false
        thumbnails.clear()
        viewerIndex = null
        files.clear()
    }

    // -- library -----------------------------------------------------------------

    fun refresh() {
        val cam = camera ?: return
        if (refreshJob?.isActive == true) return
        refreshJob = viewModelScope.launch {
            refreshing = true
            try {
                val list = cam.library()
                // Keep the viewer on the same file when indices shift
                // (delete, new shots); close it if the file is gone.
                val open = viewerIndex?.let { entries.getOrNull(it)?.path }
                entries = list
                if (open != null) viewerIndex = list.indexOfFirst { it.path == open }.takeIf { it >= 0 }
                sections = list.groupBy { startOfDay(it.takenAtMillis) }
                    .map { (day, items) -> DaySection(day, items) }
                    .sortedWith(compareByDescending<DaySection> { it.dayStart > 0 }.thenByDescending { it.dayStart })
                thumbnails.retainOnly(list.mapTo(HashSet()) { it.path })
                loaded = true
                reconcileSaved()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                CameraSession.report(cam, e)
                Messages.show("一覧を取得できませんでした")
            } finally {
                refreshing = false
            }
        }
    }

    private fun reconcileSaved() {
        viewModelScope.launch(Dispatchers.IO) { saved = Transfers.savedPaths() }
    }

    fun stepZoom(dir: Int) {
        val v = (zoom + dir).coerceIn(0, ROW_HEIGHTS_DP.size - 1)
        if (v == zoom) return
        zoom = v
        prefs().edit { putInt(KEY_ZOOM, v) }
    }

    private fun prefs() = getApplication<Application>().getSharedPreferences("ui", 0)

    // -- viewer ------------------------------------------------------------------------

    fun openViewer(path: String) {
        viewerIndex = entries.indexOfFirst { it.path == path }.takeIf { it >= 0 }
    }

    /** Open the newest file, after a refresh so a just-taken shot is included. */
    fun openNewest() {
        viewModelScope.launch {
            refreshJob?.join()
            refresh()
            refreshJob?.join()
            entries.firstOrNull()?.let { openViewer(it.path) }
        }
    }

    fun closeViewer() {
        viewerIndex = null
    }

    // -- actions -------------------------------------------------------------------------

    fun download(paths: Collection<String>) {
        val set = paths.toHashSet()
        // The camera can't send movies over 4 GB (X-Exceed-4GB); the stock app skips them too.
        val (tooBig, ok) = entries.filter { it.path in set }.partition { thumbnails[it.path]?.exceeds4GB == true }
        if (tooBig.isNotEmpty()) Messages.show("4GBを超える動画${tooBig.size}件はWi-Fiで転送できません")
        val items = ok.map { DlItem(it.path, it.sizeBytes, it.takenAtMillis) }
        if (items.isNotEmpty()) Transfers.enqueue(getApplication(), items)
    }

    fun unsaved(paths: Collection<CamEntry> = entries): List<CamEntry> =
        paths.filter { it.path !in saved }

    fun delete(entry: CamEntry, onDone: () -> Unit) {
        val cam = camera ?: return
        val failure = { e: Exception ->
            if (e is UnsupportedException) "このカメラは削除に対応していません" else "削除できませんでした"
        }
        actions.launch(cam, failure) {
            cam.delete(entry.path)
            Messages.show("削除しました")
            onDone()
            refresh()
        }
    }

    fun clearReservations() {
        val cam = camera ?: return
        actions.launch(cam, "解除できませんでした") {
            cam.clearReservations()
            refresh()
        }
    }

    companion object {
        /** Target row heights (dp) per zoom level. */
        val ROW_HEIGHTS_DP = floatArrayOf(96f, 132f, 180f, 260f)
        private const val ZOOM_DEFAULT = 2
        private const val KEY_ZOOM = "grid_zoom"
    }
}
