package com.omlight.transfer

import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteFullException
import android.system.ErrnoException
import android.system.OsConstants
import com.omlight.media.FileSniff
import com.omlight.opc.Diag
import com.omlight.opc.HttpStatusException
import com.omlight.opc.OpcCamera
import com.omlight.opc.OpcException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.Response

/** Saving on the phone failed (not the camera link); [storageFull] = no space left. */
class LocalSaveException(name: String, cause: Throwable, val storageFull: Boolean = isNoSpace(cause)) :
    Exception("$name: save failed", cause) {

    private companion object {
        fun isNoSpace(e: Throwable): Boolean = generateSequence(e) { it.cause }.any {
            (it as? ErrnoException)?.errno == OsConstants.ENOSPC || it is SQLiteFullException ||
                // From MediaStore (another process) only the message arrives.
                it.message.orEmpty().let { m -> "ENOSPC" in m || "No space left" in m }
        }
    }
}

/**
 * One original -> staging file -> verified -> MediaStore.
 *
 * - Staged in cacheDir first: resumable with Range, and nothing reaches
 *   the gallery before it is verified.
 * - Verified: byte count against Content-Length/Content-Range/listing,
 *   magic bytes against the extension (an error page never becomes a
 *   "photo").
 * - The staging file survives link loss and pause, so the next attempt
 *   continues from where the bytes stopped.
 */
class Downloader(private val cacheDir: File, private val media: MediaLibrary) {

    class Progress(val bytes: Long, val total: Long)

    /** Throws [IOException] (link), [OpcException] (camera) or [LocalSaveException] (phone). */
    suspend fun download(cam: OpcCamera, item: DlItem, onSaved: () -> Unit, onProgress: (Progress) -> Unit) {
        val tmp = stagingFile(item)
        try {
            stageAndPublish(cam, item, tmp, onSaved, onProgress)
        } catch (e: LocalSaveException) {
            // Don't sit on the space the user has to free.
            if (e.storageFull && !tmp.delete()) Diag.warn("could not delete ${tmp.name}")
            throw e
        }
    }

    private suspend fun stageAndPublish(
        cam: OpcCamera,
        item: DlItem,
        tmp: File,
        onSaved: () -> Unit,
        onProgress: (Progress) -> Unit,
    ) =
        withContext(Dispatchers.IO) {
            // v1.0.0 named staging files with takenAt too: keep their bytes.
            if (!tmp.exists()) legacyStagingFile(item).takeIf { it.exists() }?.renameTo(tmp)
            if (item.sizeBytes > 0 && tmp.length() > item.sizeBytes) tmp.delete()
            if (!(item.sizeBytes > 0 && tmp.length() == item.sizeBytes && headOk(tmp, item))) {
                fetch(cam, item, tmp, onProgress)
            }
            if (!headOk(tmp, item)) {
                tmp.delete()
                throw OpcException("${item.name}: not a valid ${item.name.substringAfterLast('.')} file")
            }
            // Publishing and bookkeeping must not be split by a cancel:
            // otherwise the next run would save the same file twice.
            withContext(NonCancellable) {
                local(item) { media.publish(tmp, item) }
                onSaved()
                tmp.delete()
            }
        }

    private suspend fun fetch(cam: OpcCamera, item: DlItem, tmp: File, onProgress: (Progress) -> Unit) {
        val from = tmp.length()
        try {
            cam.original(item.path, from) { r -> receive(r, item, tmp, from, onProgress) }
        } catch (e: BadBytes) {
            // Never resume on top of bytes we know are wrong.
            tmp.delete()
            throw e
        } catch (e: HttpStatusException) {
            if (e.code != 416 || from == 0L) throw e
            // Offset past EOF (file changed on the card): start over.
            tmp.delete()
            cam.original(item.path, 0) { r -> receive(r, item, tmp, 0, onProgress) }
        }
    }

    private suspend fun receive(r: Response, item: DlItem, tmp: File, from: Long, onProgress: (Progress) -> Unit) {
        val resumed = from > 0 && r.code == 206
        val start = if (resumed) from else 0L
        val total = expectedTotal(r, item, start, resumed)
        var done = start
        var checkedHead = resumed
        onProgress(Progress(done, total))
        local(item) { FileOutputStream(tmp, resumed) }.use { out ->
            r.body!!.byteStream().use { src ->
                val buf = ByteArray(64 * 1024)
                val head = ByteArray(64)
                var headLen = 0
                var lastTick = 0L
                while (true) {
                    kotlin.coroutines.coroutineContext.ensureActive()
                    val n = src.read(buf)
                    if (n < 0) break
                    if (!checkedHead) {
                        val take = minOf(n, head.size - headLen)
                        System.arraycopy(buf, 0, head, headLen, take)
                        headLen += take
                        if (headLen >= 16 || done + n >= total) {
                            if (!sniffOk(item, head.copyOf(headLen))) {
                                throw BadBytes("${item.name}: camera sent an error page")
                            }
                            checkedHead = true
                        }
                    }
                    local(item) { out.write(buf, 0, n) }
                    done += n
                    val now = System.currentTimeMillis()
                    if (now - lastTick > 250) {
                        lastTick = now
                        onProgress(Progress(done, total))
                    }
                }
            }
        }
        onProgress(Progress(done, total))
        // Short read = the link dropped mid-file: plain IOException, so the
        // caller treats it as a link failure and resumes from here.
        if (total > 0 && done != total) throw IOException("short read: $done of $total")
    }

    /** Phone-side I/O: retrying the camera link won't help when it fails. */
    private inline fun <T> local(item: DlItem, block: () -> T): T = try {
        block()
    } catch (e: IOException) {
        throw LocalSaveException(item.name, e)
    } catch (e: SQLiteException) {
        throw LocalSaveException(item.name, e)
    }

    /** Content-Range total when resumed, else Content-Length, else listing size. */
    private fun expectedTotal(r: Response, item: DlItem, start: Long, resumed: Boolean): Long {
        if (resumed) {
            val m = CONTENT_RANGE.find(r.header("Content-Range").orEmpty())
                ?: throw BadBytes("bad Content-Range")
            if (m.groupValues[1].toLong() != start) throw BadBytes("range start mismatch")
            return m.groupValues[3].toLong()
        }
        val len = r.body!!.contentLength()
        return if (len > 0) len else item.sizeBytes
    }

    private fun headOk(tmp: File, item: DlItem): Boolean = try {
        val head = ByteArray(64)
        val n = FileInputStream(tmp).use { it.read(head) }
        n > 0 && sniffOk(item, head.copyOf(n))
    } catch (e: IOException) {
        Diag.warn("${item.name}: staging file unreadable", e)
        false
    }

    private fun sniffOk(item: DlItem, head: ByteArray) =
        !FileSniff.looksLikeError(head) && FileSniff.matches(item.path, head)

    /** Keyed by full identity: two DCF folders can hold same-named files. */
    fun stagingFile(item: DlItem): File = staging("${item.path}|${item.sizeBytes}")

    private fun legacyStagingFile(item: DlItem): File = staging("${item.path}|${item.sizeBytes}|${item.takenAt}")

    private fun staging(id: String): File {
        val h = MessageDigest.getInstance("SHA-256").digest(id.toByteArray())
            .take(16).joinToString("") { "%02x".format(it) }
        return File(cacheDir, "dl_$h.tmp")
    }

    /** Drop staging files older than a week (runs that will never resume). */
    fun pruneStaging(all: Boolean = false) {
        val cutoff = System.currentTimeMillis() - 7L * 24 * 3600 * 1000
        cacheDir.listFiles { f -> f.name.startsWith("dl_") && f.name.endsWith(".tmp") }
            ?.filter { all || it.lastModified() < cutoff }
            ?.forEach { if (!it.delete()) Diag.warn("could not delete ${it.name}") }
    }

    private class BadBytes(msg: String) : OpcException(msg)

    private companion object {
        val CONTENT_RANGE = Regex("""bytes (\d+)-(\d+)/(\d+)""")
    }
}
