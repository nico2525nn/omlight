package com.omlight.ui.gallery

import android.graphics.BitmapFactory
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.setValue
import com.omlight.opc.CamEntry
import com.omlight.opc.OpcCamera
import com.omlight.opc.Thumb
import com.omlight.opc.tolerate
import com.omlight.session.CameraSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/**
 * Grid thumbnails and the aspect ratios they reveal. Memory -> disk
 * ([ThumbStore]) -> camera, deduplicated, at most 3 camera requests at
 * once. Snapshot state is touched on the main thread only.
 */
class GalleryThumbnails(
    private val store: ThumbStore,
    private val scope: CoroutineScope,
    private val camera: () -> OpcCamera?,
) {
    private val thumbs = mutableStateMapOf<String, Thumb>()
    private val aspects = HashMap<String, Float>()
    private val inFlight = HashMap<String, Job>()
    private val permits = Semaphore(3)
    private var aspectBump: Job? = null

    /**
     * Bumped (coalesced) when a thumbnail reveals a non-default aspect, so
     * the grid re-packs a few times per burst instead of per thumbnail.
     */
    var aspectVersion by mutableIntStateOf(0)
        private set

    operator fun get(path: String): Thumb? = thumbs[path]

    fun aspect(path: String): Float = aspects[path] ?: DEFAULT_ASPECT

    /**
     * Load [e]'s thumbnail. Runs in the cell's scope: a cell scrolled away
     * cancels its request, so the visible ones aren't stuck behind
     * hundreds that a fast fling queued.
     */
    suspend fun load(e: CamEntry) {
        // A fetch already running (maybe for a cell that was just disposed
        // and is finishing its last read): wait for it, then look again.
        while (true) {
            if (thumbs.containsKey(e.path)) return
            val running = inFlight[e.path] ?: break
            running.join()
        }
        val done = Job()
        inFlight[e.path] = done
        val cam = camera()
        try {
            val (t, aspect) = withContext(Dispatchers.IO) {
                val t = store.get(e.path, e.sizeBytes)
                    ?: cam?.let { c -> permits.withPermit { c.thumbnail(e.path) } }
                        ?.also { store.put(e.path, e.sizeBytes, it) }
                t?.let { it to aspectOf(it) }
            } ?: return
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

    /** Drop everything not in [paths] (after a refresh). */
    fun retainOnly(paths: Set<String>) {
        thumbs.keys.retainAll(paths)
        aspects.keys.retainAll(paths)
    }

    fun clear() {
        thumbs.clear()
        aspects.clear()
    }

    private fun learnAspect(path: String, a: Float) {
        val before = aspects.put(path, a) ?: DEFAULT_ASPECT
        if (kotlin.math.abs(before - a) <= 0.01f || aspectBump?.isActive == true) return
        aspectBump = scope.launch {
            delay(150)
            aspectVersion++
        }
    }

    private fun aspectOf(t: Thumb): Float = tolerate("thumbnail bounds") {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(t.jpeg, 0, t.jpeg.size, o)
        if (o.outWidth <= 0 || o.outHeight <= 0) return DEFAULT_ASPECT
        val a = o.outWidth.toFloat() / o.outHeight
        (if (t.degrees == 90 || t.degrees == 270) 1f / a else a).coerceIn(0.25f, 4f)
    } ?: DEFAULT_ASPECT

    private companion object {
        const val DEFAULT_ASPECT = 4f / 3f
    }
}
