package com.omlight.ui.gallery

import com.omlight.media.Histogram
import com.omlight.media.PhotoInfo
import com.omlight.opc.CamEntry
import com.omlight.opc.MovieMeta
import com.omlight.opc.OpcCamera
import com.omlight.opc.Thumb
import com.omlight.opc.tolerate
import com.omlight.session.CameraSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Everything the info sheet shows for one file. */
data class FileDetails(
    val info: PhotoInfo = PhotoInfo(),
    val histogram: Histogram.Rgb? = null,
    val movie: MovieMeta? = null,
    val loading: Boolean = true,
)

/** The viewer's data: display JPEGs (small LRU) and the info sheet. */
class FileDetailsLoader(
    private val camera: () -> OpcCamera?,
    private val thumb: (String) -> Thumb?,
) {
    private val previews = object : LinkedHashMap<String, ByteArray>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ByteArray>?) = size > 10
    }

    /** Display JPEG for the viewer (cached); null when the camera can't give one. */
    suspend fun preview(path: String): ByteArray? {
        synchronized(previews) { previews[path] }?.let { return it }
        val cam = camera() ?: return null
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
        val cam = camera() ?: return FileDetails(loading = false)
        val jpeg = preview(entry.path)
        return withContext(Dispatchers.IO) {
            val movie = if (entry.isMovie) cam.movieMeta(entry.path, thumb(entry.path)) else null
            val info = tolerate("photo info") { cam.photoInfo(entry.path, jpeg) } ?: PhotoInfo()
            val hist = jpeg?.let { Histogram.of(it) }
            FileDetails(info, hist, movie, loading = false)
        }
    }

    fun clear() = synchronized(previews) { previews.clear() }
}
