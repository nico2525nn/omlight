package com.omlight.ui.gallery

import android.content.Context
import com.omlight.opc.Diag
import com.omlight.opc.Thumb
import java.io.File
import java.security.MessageDigest

/**
 * On-disk thumbnail cache. Camera thumbnails are tiny (160x120) but the
 * camera HTTP stack is slow; caching them makes grid revisit instant and
 * survives process death. Keyed by path+size so a replaced file re-fetches.
 *
 * Rotation rides in a sidecar (`<hash>.rot`, plain degrees text): the
 * JPEG bytes alone can't carry it, and re-reading EXIF per bind is
 * wasteful. Missing sidecar = upright (legacy entries). Movie headers
 * (`X-Movie-Size`/`X-Movie-Sec`) ride in a second sidecar (`<hash>.mov`,
 * "WxH|sec|4g"): without it a cached thumb would lose the original
 * resolution (and the over-4GB flag) after process death.
 *
 * Bounded: 2000 files / 64MB, LRU by last-modified. Eviction runs on write
 * (amortized cheap: only scans when over budget).
 */
class ThumbStore(ctx: Context) {

    private val dir = File(ctx.cacheDir, "thumbs").apply { mkdirs() }

    fun get(path: String, size: Long): Thumb? {
        return try {
            val f = fileFor(path, size)
            if (f.exists() && f.length() > 0) {
                f.setLastModified(System.currentTimeMillis())
                val deg = sidecarFor(path, size)
                    .takeIf { it.exists() }
                    ?.readText()?.trim()?.toIntOrNull()
                    ?.takeIf { it == 90 || it == 180 || it == 270 } ?: 0
                val (ms, msec, big) = movFor(path, size)
                Thumb(f.readBytes(), deg, ms, msec, big)
            } else null
        } catch (e: Exception) {
            Diag.warn("thumb cache read", e)
            null
        }
    }

    fun put(path: String, size: Long, thumb: Thumb) {
        try {
            if (thumb.jpeg.isEmpty()) return
            // tmp + rename: a killed process never leaves a torn JPEG behind.
            val f = fileFor(path, size)
            val tmp = File(dir, f.name + ".tmp")
            tmp.writeBytes(thumb.jpeg)
            if (!tmp.renameTo(f)) {
                tmp.delete()
                return
            }
            val sc = sidecarFor(path, size)
            if (thumb.degrees != 0) sc.writeText(thumb.degrees.toString())
            else sc.delete()
            val mc = movFileFor(path, size)
            if (thumb.movieSize != null || thumb.movieSec != null || thumb.exceeds4GB) {
                mc.writeText("${thumb.movieSize.orEmpty()}|${thumb.movieSec ?: ""}|${if (thumb.exceeds4GB) "1" else ""}")
            } else {
                mc.delete()
            }
            evictIfNeeded()
        } catch (e: Exception) {
            Diag.warn("thumb cache write", e) // best-effort: next visit refetches
        }
    }

    private fun movFor(path: String, size: Long): Triple<String?, Int?, Boolean> {
        return try {
            val raw = movFileFor(path, size).takeIf { it.exists() }?.readText()?.trim()
                ?: return Triple(null, null, false)
            val parts = raw.split("|")
            val sizeOk = parts.getOrNull(0)?.takeIf { it.matches(Regex("""\d+x\d+""")) }
            Triple(sizeOk, parts.getOrNull(1)?.toIntOrNull(), parts.getOrNull(2) == "1")
        } catch (e: Exception) {
            Diag.warn("thumb cache read", e)
            Triple(null, null, false)
        }
    }

    fun clear() {
        try {
            dir.listFiles()?.forEach { it.delete() }
        } catch (e: Exception) {
            Diag.warn("thumb cache clear", e)
        }
    }

    private fun fileFor(path: String, size: Long): File =
        File(dir, hashOf(path, size) + ".jpg")

    private fun sidecarFor(path: String, size: Long): File =
        File(dir, hashOf(path, size) + ".rot")

    private fun movFileFor(path: String, size: Long): File =
        File(dir, hashOf(path, size) + ".mov")

    private fun hashOf(path: String, size: Long): String {
        val md = MessageDigest.getInstance("SHA-256")
        return md.digest("$path|$size".toByteArray()).take(16)
            .joinToString("") { "%02x".format(it) }
    }

    private fun evictIfNeeded() {
        val files = try {
            dir.listFiles { f -> f.extension == "jpg" }.orEmpty()
        } catch (e: Exception) {
            Diag.warn("thumb cache read", e)
            return
        }
        val total = files.sumOf { it.length() }
        if (files.size <= MAX_FILES && total <= MAX_BYTES) return
        // Over budget (count OR bytes): delete oldest until both fit,
        // keeping at least a quarter of the file budget. Sidecars go
        // with their JPEG so orphans never accumulate.
        val target = (MAX_FILES * 3 / 4).coerceAtLeast(100)
        var freed = 0L
        var kept = files.size
        for (f in files.sortedBy { it.lastModified() }) {
            if (kept <= target && total - freed <= MAX_BYTES) break
            freed += f.length()
            kept--
            f.delete()
            File(dir, f.nameWithoutExtension + ".rot").delete()
            File(dir, f.nameWithoutExtension + ".mov").delete()
        }
    }

    companion object {
        private const val MAX_FILES = 2000
        private const val MAX_BYTES = 64L * 1024 * 1024
    }
}
