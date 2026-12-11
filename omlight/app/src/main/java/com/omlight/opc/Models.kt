package com.omlight.opc

/**
 * OPC (Open Platform Camera) wire constants.
 *
 * Baseline: OPC Communication Protocol 1.0a (Olympus, 2015) plus what
 * shipping OM-D / PEN / OM bodies actually do (OI.Share "private" dialect).
 */
object Opc {
    /** Fixed camera address in AP mode. */
    const val HOST = "192.168.0.10"
    const val PORT = 80

    /**
     * The stock app sends this UA on every camera request and nothing else.
     * Shipping bodies (E-M5 II verified) silently drop unknown UAs.
     */
    const val USER_AGENT = "OI.Share v2"
}

/** Camera operation mode. Wire names differ per dialect, see [CameraProfile]. */
enum class CamMode(val wire: String) {
    PLAY("play"),
    REC("rec"),
    /** Remote-release mode (exec_shutter); no liveview. */
    SHUTTER("shutter"),
}

/**
 * `get_connectmode.cgi` answer. The stock app knows exactly these three
 * values; anything else is treated like [PRIVATE].
 */
enum class ConnectMode {
    /** Full access (OI.Share "private" pairing). */
    PRIVATE,
    /** Private, but the body only offers playback (keep-alive needed). */
    PLAY_ONLY_PRIVATE,
    /** One-Time: only share-reserved images; no mode switch, no clock sync. */
    ONETIME,
    UNKNOWN;

    val isPrivate: Boolean get() = this == PRIVATE || this == PLAY_ONLY_PRIVATE

    companion object {
        fun of(wire: String): ConnectMode = when (wire.trim().lowercase()) {
            "private" -> PRIVATE
            "playmodeonly_private" -> PLAY_ONLY_PRIVATE
            "onetime" -> ONETIME
            else -> UNKNOWN
        }
    }
}

/** One DCF entry from `get_imglist.cgi`. */
data class CamEntry(
    /** Full path, e.g. `/DCIM/100OLYMP/P1010042.JPG`. */
    val path: String,
    val sizeBytes: Long,
    val isDirectory: Boolean,
    /** DCF timestamp as local epoch millis, 0 when unknown. */
    val takenAtMillis: Long,
) {
    val name: String get() = path.substringAfterLast('/')
    val ext: String get() = name.substringAfterLast('.', "").uppercase()
    val isMovie: Boolean get() = ext in MOVIE_EXTS
    val isRaw: Boolean get() = ext == "ORF"

    companion object {
        val MOVIE_EXTS = setOf("MOV", "AVI", "MP4")
        fun isMoviePath(path: String) =
            path.substringAfterLast('.', "").uppercase() in MOVIE_EXTS
    }
}

/**
 * Grid thumbnail. Camera thumbnails carry no EXIF; rotation arrives in the
 * `X-Rotation-Info` header (EXIF 1/3/6/8), movie facts in `X-Movie-Size` /
 * `X-Movie-Sec`. [degrees] is clockwise 0/90/180/270.
 */
class Thumb(
    val jpeg: ByteArray,
    val degrees: Int,
    val movieSize: String? = null,
    val movieSec: Int? = null,
    /** `X-Exceed-4GB: 1`: the camera cannot transfer this movie. */
    val exceeds4GB: Boolean = false,
) {
    companion object {
        fun degreesFor(header: String?): Int = when (header?.trim()) {
            "3" -> 180
            "6" -> 90
            "8" -> 270
            else -> 0
        }
    }
}

/** `get_caminfo.cgi`: model plus capability flags. */
data class CameraInfo(
    val model: String = "",
    val raw: Map<String, String> = emptyMap(),
) {
    private fun available(tag: String) = raw[tag]?.equals("available", ignoreCase = true)

    /** `GetRawImageSupport`; null when the body doesn't say. */
    val rawPreview: Boolean? get() = available("GetRawImageSupport")
    val compact: Boolean get() = raw["type"].equals("compact", ignoreCase = true)
    val dualSlot: Boolean get() = available("DoubleslotSupport") == true
}

/** One camera property from `get_camprop.cgi?com=desc&propname=desclist`. */
data class CamProp(
    val name: String,
    val value: String,
    val writable: Boolean,
    val values: List<String> = emptyList(),
)

/** Movie facts for the detail view. */
data class MovieMeta(val seconds: Int?, val size: String?)
