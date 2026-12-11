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
     * Shipping bodies (E-M5 II verified) only answer the OI.Share UA and
     * silently drop everything else, including the spec's own UA. The
     * spec UA is kept as the fallback for AIR-era bodies.
     */
    const val UA_OISHARE = "OI.Share v2"
    const val UA_SPEC = "OlympusCameraKit"

    /** Port the camera opens for push events (spec example; any free port works). */
    const val EVENT_PORT = 65000
}

/** Camera operation mode. Wire names differ per dialect, see [CameraProfile]. */
enum class CamMode(val wire: String) {
    PLAY("play"),
    REC("rec"),
    /** Remote-release mode (exec_shutter); no liveview. */
    SHUTTER("shutter"),
    /** AIR dialect only: delete/protect live here. */
    MAINTENANCE("playmaintenance"),
}

/** `get_connectmode.cgi` answer. */
enum class ConnectMode {
    /** Full access (OI.Share "private" pairing). */
    PRIVATE,
    /** One-Time: only share-reserved images are visible. */
    ONETIME,
    /** AIR A01 / spec bodies. */
    OPC,
    UNKNOWN;

    companion object {
        fun of(wire: String): ConnectMode = when (wire.trim().lowercase()) {
            "private" -> PRIVATE
            "onetime", "one-time" -> ONETIME
            "opc" -> OPC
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

/** `get_caminfo.cgi`. */
data class CameraInfo(
    val model: String = "",
    val raw: Map<String, String> = emptyMap(),
)

/** One camera property from `get_camprop.cgi?com=desc&propname=desclist`. */
data class CamProp(
    val name: String,
    val value: String,
    val writable: Boolean,
    val values: List<String> = emptyList(),
)

/** Movie facts for the detail view. */
data class MovieMeta(val seconds: Int?, val size: String?)
