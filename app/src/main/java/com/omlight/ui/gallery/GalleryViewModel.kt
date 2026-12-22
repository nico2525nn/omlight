package com.omlight.ui.gallery

import android.app.Application
import android.graphics.BitmapFactory
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.omlight.media.Histogram
import com.omlight.media.PhotoInfo
import com.omlight.opc.CamEntry
import com.omlight.opc.MovieMeta
import com.omlight.opc.OpcCamera
import com.omlight.opc.Thumb
import com.omlight.opc.UnsupportedException
import com.omlight.opc.tolerate
import com.omlight.session.CameraSession
import com.omlight.session.SessionState
import com.omlight.transfer.DlItem
import com.omlight.transfer.Transfers
import com.omlight.ui.common.Messages
import com.omlight.ui.common.startOfDay
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/** Photos of one day, newest first. */
data class DaySection(val dayStart: Long, val items: List<CamEntry>)

/** Everything the info sheet shows for one file. */
data class FileDetails(
    val info: PhotoInfo = PhotoInfo(),
    val histogram: Histogram.Rgb? = null,
    val movie: MovieMeta? = null,
    val loading: Boolean = true,
)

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

    val thumbs = mutableStateMapOf<String, Thumb>()
    private val aspects = HashMap<String, Float>()

    /**
     * Bumped (coalesced) when a thumbnail reveals a non-default aspect, so
     * the grid re-packs a few times per burst instead of per thumbnail.
     */
    var aspectVersion by mutableIntStateOf(0)
        private set
    private var aspectBump: Job? = null

    /** Fullscreen viewer position (index into [entries]), null when closed. */
    var viewerIndex by mutableStateOf<Int?>(null)
        private set

    private val thumbStore = ThumbStore(app)
    /** Thumbnail fetches in progress (touched on Main only). */
    private val inFlight = HashMap<String, Job>()
    private val thumbPermits = Semaphore(3)
    private val previews = object : LinkedHashMap<String, ByteArray>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ByteArray>?) = size > 10
    }
    private var refreshJob: Job? = null
    private var camera: OpcCamera? = null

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
            Transfers.state.map { it.done }.distinctUntilChanged().collect { reconcileSaved() }
        }
    }

    private fun clear() {
        entries = emptyList()
        sections = emptyList()
        loaded = false
        thumbs.clear()
        synchronized(aspects) { aspects.clear() }
        viewerIndex = null
        synchronized(previews) { previews.clear() }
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
                val keep = list.mapTo(HashSet()) { it.path }
                thumbs.keys.retainAll(keep)
                synchronized(aspects) { aspects.keys.retainAll(keep) }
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

    // -- thumbnails ------------------------------------------------------------------

    fun aspect(path: String): Float = synchronized(aspects) { aspects[path] } ?: DEFAULT_ASPECT

    private fun learnAspect(path: String, a: Float) {
        val changed = synchronized(aspects) {
            val before = aspects.put(path, a) ?: DEFAULT_ASPECT
            kotlin.math.abs(before - a) > 0.01f
        }
        if (!changed) return
        viewModelScope.launch {
            if (aspectBump?.isActive == true) return@launch
            aspectBump = launch {
                kotlinx.coroutines.delay(150)
                aspectVersion++
            }
        }
    }

    /**
     * Memory -> disk -> camera, deduplicated, at most 3 camera requests at
     * once. Runs in the cell's scope (call from the main thread): a cell
     * scrolled away cancels its request, so the visible ones aren't stuck
     * behind hundreds that a fast fling queued.
     */
    suspend fun loadThumb(e: CamEntry) {
        // A fetch already running (maybe for a cell that was just disposed
        // and is finishing its last read): wait for it, then look again.
        while (true) {
            if (thumbs.containsKey(e.path)) return
            val running = inFlight[e.path] ?: break
            running.join()
        }
        val done = Job()
        inFlight[e.path] = done
        val cam = camera
        try {
            val (t, aspect) = withContext(Dispatchers.IO) {
                val t = thumbStore.get(e.path, e.sizeBytes)
                    ?: cam?.let { c -> thumbPermits.withPermit { c.thumbnail(e.path) } }
                        ?.also { thumbStore.put(e.path, e.sizeBytes, it) }
                t?.let { it to aspectOf(it) }
            } ?: return
            // Snapshot state is mutated on Main only (refresh prunes it there).
            learnAspect(e.path, aspect)
            thumbs[e.path] = t
        } catch (ex: CancellationException) {
            throw ex
        } catch (ex: Exception) {
            cam?.let { CameraSession.report(it, ex) }
        } finally {
            inFlight.remove(e.path)
            done.complete()
        }
    }

    private fun aspectOf(t: Thumb): Float = tolerate("thumbnail bounds") {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(t.jpeg, 0, t.jpeg.size, o)
        if (o.outWidth <= 0 || o.outHeight <= 0) return 4f / 3f
        val a = o.outWidth.toFloat() / o.outHeight
        (if (t.degrees == 90 || t.degrees == 270) 1f / a else a).coerceIn(0.25f, 4f)
    } ?: DEFAULT_ASPECT

    fun stepZoom(dir: Int) {
        val v = (zoom + dir).coerceIn(0, ROW_HEIGHTS_DP.size - 1)
        if (v == zoom) return
        zoom = v
        prefs().edit().putInt(KEY_ZOOM, v).apply()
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

    /** Display JPEG for the viewer (cached). */
    suspend fun preview(path: String): ByteArray? {
        synchronized(previews) { previews[path] }?.let { return it }
        val cam = camera ?: return null
        return try {
            cam.preview(path).also { synchronized(previews) { previews[path] = it } }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            CameraSession.report(cam, e)
            null
        }
    }

    /** Shooting info + histogram + movie facts for the info sheet. */
    suspend fun details(entry: CamEntry): FileDetails {
        val cam = camera ?: return FileDetails(loading = false)
        val jpeg = preview(entry.path)
        return withContext(Dispatchers.IO) {
            val movie = if (entry.isMovie) cam.movieMeta(entry.path, thumbs[entry.path]) else null
            val info = tolerate("photo info") { cam.photoInfo(entry.path, jpeg) } ?: PhotoInfo()
            val hist = jpeg?.let { Histogram.of(it) }
            FileDetails(info, hist, movie, loading = false)
        }
    }

    // -- actions -------------------------------------------------------------------------

    fun download(paths: Collection<String>) {
        val set = paths.toHashSet()
        // The camera can't send movies over 4 GB (X-Exceed-4GB); the stock app skips them too.
        val (tooBig, ok) = entries.filter { it.path in set }.partition { thumbs[it.path]?.exceeds4GB == true }
        if (tooBig.isNotEmpty()) Messages.show("4GBを超える動画${tooBig.size}件はWi-Fiで転送できません")
        val items = ok.map { DlItem(it.path, it.sizeBytes, it.takenAtMillis) }
        if (items.isNotEmpty()) Transfers.enqueue(getApplication(), items)
    }

    fun unsaved(paths: Collection<CamEntry> = entries): List<CamEntry> =
        paths.filter { it.path !in saved }

    fun delete(entry: CamEntry, onDone: () -> Unit) {
        val cam = camera ?: return
        viewModelScope.launch {
            try {
                cam.delete(entry.path)
                Messages.show("削除しました")
                onDone()
                refresh()
            } catch (e: UnsupportedException) {
                Messages.show("このカメラは削除に対応していません")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                CameraSession.report(cam, e)
                Messages.show("削除できませんでした")
            }
        }
    }

    fun clearReservations() {
        val cam = camera ?: return
        viewModelScope.launch {
            try {
                cam.clearReservations()
                refresh()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                CameraSession.report(cam, e)
                Messages.show("解除できませんでした")
            }
        }
    }

    companion object {
        /** Target row heights (dp) per zoom level. */
        val ROW_HEIGHTS_DP = floatArrayOf(96f, 132f, 180f, 260f)
        private const val ZOOM_DEFAULT = 2
        private const val DEFAULT_ASPECT = 4f / 3f
        private const val KEY_ZOOM = "grid_zoom"
    }
}
