package com.omlight.transfer

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import com.omlight.opc.CamEntry
import com.omlight.opc.Diag
import com.omlight.opc.tolerate
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream

/**
 * The phone side: publishing verified files into MediaStore
 * (Pictures/OMLight, Movies/OMLight; no storage permission needed) and
 * telling which camera files are already there.
 */
class MediaLibrary(ctx: Context) {

    private val resolver = ctx.applicationContext.contentResolver

    /**
     * Copy a verified staging file into MediaStore. Throws on any mismatch.
     * A no-op when the very same file is already there: the app was killed
     * after writing it but before recording that.
     */
    fun publish(tmp: File, item: DlItem) {
        val movie = CamEntry.isMoviePath(item.path)
        val collection = collectionFor(movie)
        if (alreadyThere(collection, tmp, item)) {
            Diag.warn("${item.name}: already saved, not saving it again")
            return
        }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, uniqueName(collection, item.name))
            put(MediaStore.MediaColumns.MIME_TYPE, mimeOf(item.name))
            put(
                MediaStore.MediaColumns.RELATIVE_PATH,
                (if (movie) Environment.DIRECTORY_MOVIES else Environment.DIRECTORY_PICTURES) + "/" + FOLDER,
            )
            put(MediaStore.MediaColumns.IS_PENDING, 1)
            if (item.takenAt > 0) put(MediaStore.MediaColumns.DATE_TAKEN, item.takenAt)
        }
        val uri = resolver.insert(collection, values) ?: throw IOException("MediaStore insert failed")
        try {
            resolver.openOutputStream(uri, "w")!!.use { out -> FileInputStream(tmp).use { it.copyTo(out) } }
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            // SIZE is only reliable once IS_PENDING=0.
            val size = resolver.query(uri, arrayOf(MediaStore.MediaColumns.SIZE), null, null, null)
                ?.use { if (it.moveToFirst()) it.getLong(0) else -1L } ?: -1L
            if (size >= 0 && size != tmp.length()) throw IOException("MediaStore size mismatch")
        } catch (e: Exception) {
            tolerate("remove failed MediaStore entry") { resolver.delete(uri, null, null) }
            throw e
        }
    }

    /**
     * Camera paths from [history] whose file still exists in our folders
     * (matched by display name + size). A file deleted on the phone stops
     * counting as saved.
     */
    fun stillSaved(history: List<DlItem>): Set<String> {
        if (history.isEmpty()) return emptySet()
        val present = HashSet<Pair<String, Long>>()
        for (movie in listOf(false, true)) {
            resolver.query(
                collectionFor(movie),
                arrayOf(MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.SIZE),
                "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?",
                arrayOf("%$FOLDER%"),
                null,
            )?.use { c ->
                // "P1010001 (2).JPG" is still P1010001.JPG (uniqueName suffix).
                while (c.moveToNext()) present += baseName(c.getString(0)) to c.getLong(1)
            } ?: throw IOException("MediaStore unavailable") // never mistake "no answer" for "deleted"
        }
        return history.filter { (it.name to it.sizeBytes) in present }.map { it.path }.toSet()
    }

    /** Same name, size and content in our folder. */
    private fun alreadyThere(collection: Uri, tmp: File, item: DlItem): Boolean {
        val twins = resolver.query(
            collection,
            arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME),
            "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ? AND ${MediaStore.MediaColumns.SIZE} = ?",
            arrayOf("%$FOLDER%", tmp.length().toString()),
            null,
        )?.use { c ->
            buildList { while (c.moveToNext()) if (baseName(c.getString(1)) == item.name) add(c.getLong(0)) }
        }.orEmpty()
        return twins.any { id ->
            tolerate("compare with the saved ${item.name}") {
                resolver.openInputStream(ContentUris.withAppendedId(collection, id))?.use { sameContent(it, tmp) }
            } ?: false
        }
    }

    private fun sameContent(saved: InputStream, tmp: File): Boolean = tmp.inputStream().use { staged ->
        val a = ByteArray(COMPARE_CHUNK)
        val b = ByteArray(COMPARE_CHUNK)
        var same = true
        while (same) {
            val n = fill(saved, a)
            same = n == fill(staged, b) && a.contentEquals(b)
            if (n < COMPARE_CHUNK) break
        }
        same
    }

    /** Read until [buf] is full or the stream ends; the rest of [buf] is zeroed. */
    private fun fill(src: InputStream, buf: ByteArray): Int {
        var n = 0
        while (n < buf.size) {
            val r = src.read(buf, n, buf.size - n)
            if (r < 0) break
            n += r
        }
        buf.fill(0, n)
        return n
    }

    private fun collectionFor(movie: Boolean): Uri =
        if (movie) MediaStore.Video.Media.EXTERNAL_CONTENT_URI else MediaStore.Images.Media.EXTERNAL_CONTENT_URI

    /** "P1010001 (2).JPG" when the name is taken. */
    private fun uniqueName(collection: Uri, name: String): String {
        val base = name.substringBeforeLast('.', name)
        val ext = name.substringAfterLast('.', "")
        var candidate = name
        var n = 1
        while (n < 1000 && exists(collection, candidate)) {
            n++
            candidate = if (ext.isEmpty()) "$base ($n)" else "$base ($n).$ext"
        }
        return candidate
    }

    private fun exists(collection: Uri, name: String): Boolean =
        resolver.query(
            collection, arrayOf(MediaStore.MediaColumns._ID),
            "${MediaStore.MediaColumns.DISPLAY_NAME}=?", arrayOf(name), null,
        )?.use { it.count > 0 } ?: false

    companion object {
        const val FOLDER = "OMLight"
        private const val COMPARE_CHUNK = 256 * 1024
        private val DUP_SUFFIX = Regex("""^(.*) \(\d+\)(\.[^.]*)?$""")

        /** Strip the " (n)" that [uniqueName] adds. */
        fun baseName(name: String): String =
            DUP_SUFFIX.matchEntire(name)?.let { it.groupValues[1] + it.groupValues[2] } ?: name

        fun mimeOf(name: String): String = when (name.substringAfterLast('.', "").uppercase()) {
            "JPG", "JPEG" -> "image/jpeg"
            "ORF" -> "image/x-olympus-orf"
            "MOV" -> "video/quicktime"
            "AVI" -> "video/x-msvideo"
            "MP4" -> "video/mp4"
            else -> "application/octet-stream"
        }
    }
}
