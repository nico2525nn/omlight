package com.omlight.ui.common

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.util.LruCache
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.exifinterface.media.ExifInterface
import com.omlight.opc.tolerate
import java.io.ByteArrayInputStream
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.withContext

/** One-line user messages (snackbar) from any view model. */
object Messages {
    private val _flow = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val flow: SharedFlow<String> = _flow.asSharedFlow()
    fun show(text: String) {
        _flow.tryEmit(text)
    }
}

fun formatSpeed(bps: Long): String = when {
    bps < 1024 -> "$bps B/s"
    bps < 1024 * 1024 -> "${bps / 1024} KB/s"
    else -> "%.1f MB/s".format(bps / 1048576.0)
}

fun formatBytes(b: Long): String = when {
    b < 1024 -> "$b B"
    b < 1024 * 1024 -> "${b / 1024} KB"
    b < 1024L * 1024 * 1024 -> "%.1f MB".format(b / 1048576.0)
    else -> "%.1f GB".format(b / 1073741824.0)
}

/** "今日" / "昨日" / "6月23日(火)" / "2024年6月23日(日)". */
fun dayLabel(dayStartMillis: Long): String {
    if (dayStartMillis <= 0) return "日付不明"
    val today = startOfDay(System.currentTimeMillis())
    val diff = (today - dayStartMillis) / 86_400_000L
    return when (diff) {
        0L -> "今日"
        1L -> "昨日"
        else -> {
            val c = Calendar.getInstance().apply { timeInMillis = dayStartMillis }
            val thisYear = c.get(Calendar.YEAR) == Calendar.getInstance().get(Calendar.YEAR)
            SimpleDateFormat(if (thisYear) "M月d日(E)" else "yyyy年M月d日(E)", Locale.JAPAN).format(c.time)
        }
    }
}

fun startOfDay(millis: Long): Long {
    if (millis <= 0) return 0
    return Calendar.getInstance().run {
        timeInMillis = millis
        set(Calendar.HOUR_OF_DAY, 0)
        set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
        timeInMillis
    }
}

/**
 * JPEG decoding off the main thread, with rotation baked in (so layout
 * sees true bounds) and an LRU so scrolling back never re-decodes.
 */
object Images {

    private val cache = object : LruCache<String, ImageBitmap>(48 * 1024 * 1024) {
        override fun sizeOf(key: String, value: ImageBitmap) = value.width * value.height * 4
    }

    /**
     * Decode [jpeg] to at most [maxEdge] px on the long side. [degrees] < 0
     * reads the EXIF orientation instead.
     */
    suspend fun decode(key: String?, jpeg: ByteArray, degrees: Int, maxEdge: Int): ImageBitmap? {
        key?.let { k -> cache.get("$k@$maxEdge")?.let { return it } }
        return withContext(Dispatchers.Default) {
            tolerate("decode image") {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bounds)
                val longest = maxOf(bounds.outWidth, bounds.outHeight)
                if (longest <= 0) return@tolerate null
                var sample = 1
                while (longest / (sample * 2) >= maxEdge) sample *= 2
                val opts = BitmapFactory.Options().apply { inSampleSize = sample }
                val raw = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, opts) ?: return@tolerate null
                val deg = if (degrees >= 0) degrees else exifDegrees(jpeg)
                rotate(raw, deg).asImageBitmap()
            }?.also { bmp -> key?.let { cache.put("$it@$maxEdge", bmp) } }
        }
    }

    fun cached(key: String, maxEdge: Int): ImageBitmap? = cache.get("$key@$maxEdge")

    fun exifDegrees(jpeg: ByteArray): Int = tolerate("EXIF orientation") {
        when (ExifInterface(ByteArrayInputStream(jpeg)).getAttributeInt(
            ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL,
        )) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90
            ExifInterface.ORIENTATION_ROTATE_180 -> 180
            ExifInterface.ORIENTATION_ROTATE_270 -> 270
            else -> 0
        }
    } ?: 0

    private fun rotate(b: Bitmap, deg: Int): Bitmap {
        if (deg == 0) return b
        val r = Bitmap.createBitmap(b, 0, 0, b.width, b.height, Matrix().apply { postRotate(deg.toFloat()) }, true)
        if (r !== b) b.recycle()
        return r
    }
}

/** Decoded image for composition; null while decoding. */
@Composable
fun rememberJpeg(key: String?, jpeg: ByteArray?, degrees: Int = -1, maxEdge: Int = 2048): ImageBitmap? {
    // State is keyed: a recycled slot never shows the previous item's image.
    val state = remember(key, jpeg) { mutableStateOf(key?.let { Images.cached(it, maxEdge) }) }
    LaunchedEffect(key, jpeg) {
        if (jpeg != null && state.value == null) state.value = Images.decode(key, jpeg, degrees, maxEdge)
    }
    return state.value
}

/**
 * Decoded liveview frame. Unlike [rememberJpeg] the previous frame stays
 * on screen while the next one decodes (no flash of the placeholder at
 * 30 fps), and frames that arrive during a decode are skipped, not queued.
 */
@Composable
fun rememberLiveFrame(jpeg: ByteArray?, maxEdge: Int = 1280): ImageBitmap? {
    val state = remember { mutableStateOf<ImageBitmap?>(null) }
    val latest = rememberUpdatedState(jpeg)
    LaunchedEffect(Unit) {
        snapshotFlow { latest.value }.conflate().collect { bytes ->
            state.value = if (bytes == null) null else Images.decode(null, bytes, 0, maxEdge) ?: state.value
        }
    }
    return state.value
}
