package com.omlight.opc

import com.omlight.media.PhotoInfo
import com.omlight.media.PhotoInfoParse
import com.omlight.media.PhotoInfoParse.withoutSize
import java.io.Closeable
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Response

/**
 * One connected camera. Created by [connect] (handshake + profile), dropped
 * on disconnect; a reconnect builds a new instance. Every operation runs
 * under the [ModeGate] in the mode the body requires, so concurrent users
 * (grid, downloads, liveview) never switch the mode under each other.
 */
class OpcCamera private constructor(
    val http: OpcHttp,
    val profile: CameraProfile,
) : Closeable {

    /** Pinned after the first probe on bodies without a command list. */
    @Volatile private var modeCgi: String? = profile.modeCgi
    @Volatile private var takeCom: String = profile.takeCom
    @Volatile private var takeComPinned: Boolean = !profile.caps.isUnknown

    val gate = ModeGate(::switchMode)

    private val _liveView = MutableStateFlow(false)
    /** True while [liveView] streams. */
    val liveViewActive: StateFlow<Boolean> = _liveView.asStateFlow()

    private val caps get() = profile.caps

    // -- modes -----------------------------------------------------------------

    private suspend fun switchMode(m: CamMode) {
        val cgi = modeCgi ?: probeModeCgi()
        val wire = if (m == CamMode.MAINTENANCE && cgi == CameraProfile.CGI_CAMMODE) "play" else m.wire
        val params = buildList {
            add("mode" to wire)
            if (m == CamMode.REC && (cgi == CameraProfile.CGI_CAMMODE || profile.liveviewSizes.isNotEmpty())) {
                add("lvqty" to profile.liveviewSize)
            }
        }
        OpcParse.checkOk(cgi, http.command("$cgi.cgi", *params.toTypedArray()))
    }

    /** No command list: try the shipping spelling, then the AIR one. */
    private suspend fun probeModeCgi(): String {
        for (cgi in listOf(CameraProfile.CGI_CAMMODE, CameraProfile.CGI_CAMERAMODE)) {
            try {
                http.command("$cgi.cgi", "mode" to "play")
                modeCgi = cgi
                return cgi
            } catch (e: HttpStatusException) {
                if (e.code !in 400..404) throw e
            }
        }
        throw UnsupportedException("mode switch")
    }

    // -- library ---------------------------------------------------------------

    /**
     * Everything under /DCIM (plus share-reserved files on One-Time links),
     * newest first.
     */
    suspend fun library(): List<CamEntry> = gate.with(CamMode.PLAY) {
        val out = LinkedHashMap<String, CamEntry>()
        val seen = HashSet<String>()
        val stack = ArrayDeque(listOf("/DCIM"))
        while (stack.isNotEmpty() && seen.size < MAX_DIRS && out.size < MAX_FILES) {
            val dir = stack.removeLast()
            if (!seen.add(dir)) continue
            for (e in listDir(dir)) {
                if (e.isDirectory) stack.addLast(e.path) else out[e.path] = e
            }
        }
        if (profile.isOneTime && caps.has("get_rsvimglist")) {
            runCatching { OpcParse.imgList(http.text("get_rsvimglist.cgi")) }
                .getOrDefault(emptyList())
                .filterNot { it.isDirectory }
                .forEach { out.putIfAbsent(it.path, it) }
        }
        out.values.sortedWith(compareByDescending<CamEntry> { it.takenAtMillis }.thenByDescending { it.path })
    }

    /** One directory; 404 means empty (OSS finding). */
    private suspend fun listDir(dir: String): List<CamEntry> = try {
        OpcParse.imgList(http.text("get_imglist.cgi", "DIR" to dir))
    } catch (e: HttpStatusException) {
        if (e.isNotFound) emptyList() else throw e
    }

    suspend fun thumbnail(path: String): Thumb = gate.with(CamMode.PLAY) {
        val (jpeg, h) = http.bytes("get_thumbnail.cgi", "DIR" to path)
        Thumb(
            jpeg = jpeg,
            degrees = Thumb.degreesFor(h["X-Rotation-Info"]),
            movieSize = h["X-Movie-Size"]?.trim()?.takeIf { SIZE_RE.matches(it) },
            movieSec = h["X-Movie-Sec"]?.trim()?.toIntOrNull(),
        )
    }

    /**
     * Display-size JPEG (≤1920). Order follows the stock app: screennail,
     * then get_resizeimg_witherr (explains failures), then get_resizeimg.
     */
    suspend fun preview(path: String): ByteArray = gate.with(CamMode.PLAY) {
        var last: IOException? = null
        val tries = buildList {
            if (caps.allows("get_screennail")) add("get_screennail.cgi" to listOf("DIR" to path))
            if (caps.has("get_resizeimg_witherr")) {
                add("get_resizeimg_witherr.cgi" to listOf("DIR" to path, "size" to "1920"))
            }
            add("get_resizeimg.cgi" to listOf("DIR" to path, "size" to "1920"))
        }
        for ((cgi, params) in tries) {
            try {
                return@with http.bytes(cgi, *params.toTypedArray()).first
            } catch (e: OpcException) {
                last = e
            }
        }
        throw last ?: OpcException("preview unavailable")
    }

    /**
     * Shooting info rows. Sources, best first: the original's head (true
     * size + full EXIF), camera CGI, the preview's EXIF (size stripped:
     * the preview is a transcode and lies about dimensions). Never throws.
     */
    suspend fun photoInfo(path: String, preview: ByteArray?): PhotoInfo = gate.with(CamMode.PLAY) {
        var info = preview?.let { PhotoInfoParse.fromJpeg(it).withoutSize() } ?: PhotoInfo()
        val cgi = runCatching {
            val (bytes, _) = http.bytes("get_exif.cgi", "DIR" to path)
            when {
                bytes.isEmpty() || bytes.size > 512 * 1024 -> PhotoInfo()
                looksLikeXml(bytes) -> PhotoInfoParse.fromCgi(OpcParse.xmlFlat(bytes.toString(Charsets.UTF_8)))
                else -> PhotoInfoParse.fromJpeg(bytes)
            }
        }.getOrDefault(PhotoInfo())
        if (!CamEntry.isMoviePath(path)) {
            runCatching { originalHead(path) }.getOrNull()?.let { head ->
                val fromHead = if (PhotoInfoParse.isTiff(head)) PhotoInfoParse.fromTiff(head) else PhotoInfoParse.fromJpeg(head)
                val dims = PhotoInfoParse.jpegDims(head)
                val sized = if (dims != null) {
                    PhotoInfo(listOf(PhotoInfoParse.SIZE to "${dims.first}×${dims.second}") + fromHead.withoutSize().rows)
                } else {
                    fromHead
                }
                if (!sized.isEmpty) info = PhotoInfoParse.merge(sized, info)
            }
        }
        PhotoInfoParse.merge(cgi, info)
    }

    /** First 64KB of the original (EXIF lives there). Caps bodies that ignore Range. */
    private suspend fun originalHead(path: String): ByteArray =
        http.open(path.trimStart('/'), range = 0L..65535L).use { r ->
            withContext(Dispatchers.IO) {
                r.body!!.byteStream().use { src ->
                    val buf = ByteArray(65536)
                    var off = 0
                    while (off < buf.size) {
                        val n = src.read(buf, off, buf.size - off)
                        if (n < 0) break
                        off += n
                    }
                    buf.copyOf(off)
                }
            }
        }

    /** Movie length/resolution: thumbnail headers first, CGI fallback. */
    suspend fun movieMeta(path: String, thumb: Thumb?): MovieMeta {
        var sec = thumb?.movieSec
        var size = thumb?.movieSize
        if (sec == null && caps.allows("get_movplaytime")) {
            sec = runCatching {
                gate.with(CamMode.PLAY) {
                    OpcParse.xmlFlat(http.text("get_movplaytime.cgi", "DIR" to path))
                        .values.firstNotNullOfOrNull { it.toIntOrNull() }
                }
            }.getOrNull()
        }
        if (size == null && caps.has("get_movfileinfo")) {
            size = runCatching {
                gate.with(CamMode.PLAY) {
                    val m = OpcParse.xmlFlat(http.text("get_movfileinfo.cgi", "DIR" to path))
                    m["moviesize"] ?: m["size"]
                }
            }.getOrNull()
        }
        return MovieMeta(sec?.takeIf { it > 0 }, size)
    }

    /**
     * Stream an original from byte [from] (resume when > 0). The PLAY
     * lease is held for the whole transfer. Caller handles 200 vs 206.
     */
    suspend fun <T> original(path: String, from: Long, block: suspend (Response) -> T): T =
        gate.with(CamMode.PLAY) {
            http.open(path.trimStart('/'), openEndedFrom = from).use { block(it) }
        }

    suspend fun delete(path: String) {
        if (!profile.canErase) throw UnsupportedException("exec_erase")
        gate.with(adminMode()) {
            OpcParse.checkOk("exec_erase", http.command("exec_erase.cgi", "DIR" to path))
        }
    }

    suspend fun protect(path: String, on: Boolean) {
        if (!profile.canProtect) throw UnsupportedException("exec_protect")
        gate.with(adminMode()) {
            OpcParse.checkOk(
                "exec_protect",
                http.command("exec_protect.cgi", "com" to if (on) "set" else "release", "DIR" to path),
            )
        }
    }

    private fun adminMode() = if (profile.adminInMaintenance) CamMode.MAINTENANCE else CamMode.PLAY

    // -- shooting --------------------------------------------------------------

    /**
     * One still. During liveview the body is already in REC with AF
     * running: `exec_takemotion` fires at once. Without liveview, bodies
     * with remote release use the two-stage shutter; others enter REC.
     * [point] (liveview coordinates) focuses there first when given.
     */
    suspend fun takePicture(point: Pair<Int, Int>? = null) {
        when {
            liveViewActive.value -> gate.with(CamMode.REC) { takeMotion(point) }
            profile.shutterMode -> shutterRelease()
            else -> gate.with(CamMode.REC) {
                if (profile.canTakeReady) runCatching { http.command("exec_takemotion.cgi", "com" to "takeready") }
                takeMotion(point)
            }
        }
    }

    private suspend fun takeMotion(point: Pair<Int, Int>?) {
        suspend fun once(com: String) {
            val params = buildList {
                add("com" to com)
                point?.let { add("point" to pointArg(it)) }
            }
            OpcParse.checkOk("exec_takemotion", http.command("exec_takemotion.cgi", *params.toTypedArray()))
        }
        if (takeComPinned) return once(takeCom)
        try {
            once(takeCom)
        } catch (e: HttpStatusException) {
            takeCom = if (takeCom == "starttake") "newstarttake" else "starttake"
            once(takeCom)
        }
        takeComPinned = true
    }

    /**
     * Remote release like the physical button: half press (AF), full
     * press, release both. A lone 1st2ndpush doesn't fire on E-M5 II.
     */
    private suspend fun shutterRelease() = gate.with(CamMode.SHUTTER) {
        suspend fun press(com: String) =
            OpcParse.checkOk("exec_shutter", http.command("exec_shutter.cgi", "com" to com))
        val focused = runCatching { press("1stpush") }.isSuccess
        delay(if (focused) 1_000 else 300)
        try {
            press("2ndpush")
            delay(500)
        } finally {
            withContext(NonCancellable) {
                runCatching { press("2ndrelease") }
                runCatching { press("1strelease") }
            }
        }
    }

    suspend fun movie(start: Boolean) = gate.with(CamMode.REC) {
        val com = if (start) profile.movieStartCom else profile.movieStopCom
        OpcParse.checkOk("exec_takemotion", http.command("exec_takemotion.cgi", "com" to com))
    }

    /** Just-taken image (recview, else last JPEG). */
    suspend fun lastShot(): ByteArray = gate.withAny {
        var last: IOException? = null
        for (com in listOf("getrecview", "getlastjpg")) {
            if (!caps.allowsArg("exec_takemisc", "com", com)) continue
            try {
                return@withAny http.bytes("exec_takemisc.cgi", "com" to com).first
            } catch (e: IOException) {
                last = e
            }
        }
        throw last ?: UnsupportedException("recview")
    }

    suspend fun selfTimer(on: Boolean) {
        if (!profile.canSelfTimer) throw UnsupportedException("set_takemode")
        gate.with(CamMode.REC) {
            OpcParse.checkOk("set_takemode", http.command("set_takemode.cgi", "com" to if (on) "selftimer" else "normal"))
        }
    }

    /** Lock AF (and AE where supported) at a liveview coordinate. */
    suspend fun afLock(x: Int, y: Int) = gate.with(CamMode.REC) {
        val com = when (profile.afLock) {
            CameraProfile.AfLock.ASSIGN_AFLOCK -> "assignaflock"
            CameraProfile.AfLock.ASSIGN_AFFRAME -> "assignafframe"
            CameraProfile.AfLock.NONE -> throw UnsupportedException("af lock")
        }
        OpcParse.checkOk("exec_takemotion", http.command("exec_takemotion.cgi", "com" to com, "point" to pointArg(x to y)))
    }

    suspend fun afRelease() = gate.with(CamMode.REC) {
        val com = when (profile.afLock) {
            CameraProfile.AfLock.ASSIGN_AFLOCK -> "releaseaflock"
            CameraProfile.AfLock.ASSIGN_AFFRAME -> "releaseafframe"
            CameraProfile.AfLock.NONE -> return@with
        }
        runCatching { http.command("exec_takemotion.cgi", "com" to com) }
        Unit
    }

    enum class ZoomDir { TELE, WIDE }

    suspend fun zoom(dir: ZoomDir, start: Boolean) = gate.with(CamMode.REC) {
        val params = when (profile.zoom) {
            CameraProfile.Zoom.CTRLZOOM -> listOf(
                "com" to "ctrlzoom",
                "move" to when {
                    !start -> "off"
                    dir == ZoomDir.TELE -> "telemove"
                    else -> "widemove"
                },
            )
            CameraProfile.Zoom.NEWCTRLZOOM -> buildList {
                add("com" to "newctrlzoom")
                add("ctrl" to if (start) "start" else "stop")
                add("dir" to if (dir == ZoomDir.TELE) "tele" else "wide")
                if (start) add("method" to "contnormal")
            }
            CameraProfile.Zoom.NONE -> throw UnsupportedException("zoom")
        }
        OpcParse.checkOk("exec_takemisc", http.command("exec_takemisc.cgi", *params.toTypedArray()))
    }

    suspend fun zoomToEnd(dir: ZoomDir) {
        if (!profile.canZoomToEnd) throw UnsupportedException("zoom end")
        gate.with(CamMode.REC) {
            val move = if (dir == ZoomDir.TELE) "teleterm" else "wideterm"
            OpcParse.checkOk("exec_takemisc", http.command("exec_takemisc.cgi", "com" to "ctrlzoom", "move" to move))
        }
    }

    /** Liveview frame size in coordinate space (lvqty), e.g. 640x480. */
    val liveViewDims: Pair<Int, Int>
        get() = SIZE_RE.find(profile.liveviewSize)?.let {
            it.groupValues[1].toInt() to it.groupValues[2].toInt()
        } ?: (640 to 480)

    /**
     * Stream liveview JPEGs to [onFrame] until cancelled. Holds REC for
     * the whole session; shots join it, PLAY users wait.
     */
    suspend fun liveView(onFrame: suspend (ByteArray) -> Unit) = gate.with(CamMode.REC) {
        withContext(Dispatchers.IO) {
            val sock = DatagramSocket(null)
            val closer = coroutineContext.job.invokeOnCompletion { runCatching { sock.close() } }
            try {
                http.link.bindDatagram(sock)
                sock.bind(InetSocketAddress(0))
                sock.soTimeout = 1_000
                OpcParse.checkOk(
                    "exec_takemisc",
                    http.command("exec_takemisc.cgi", "com" to "startliveview", "port" to sock.localPort.toString()),
                )
                _liveView.value = true
                val rtp = RtpJpegAssembler()
                val buf = ByteArray(65_535)
                val pkt = DatagramPacket(buf, buf.size)
                var lastFrameAt = System.currentTimeMillis()
                while (true) {
                    coroutineContext.ensureActive()
                    try {
                        pkt.setData(buf)
                        sock.receive(pkt)
                    } catch (_: SocketTimeoutException) {
                        if (System.currentTimeMillis() - lastFrameAt > LIVEVIEW_STALL_MS) {
                            throw IOException("liveview stalled")
                        }
                        continue
                    }
                    rtp.offer(pkt.data, pkt.length)?.let {
                        lastFrameAt = System.currentTimeMillis()
                        onFrame(it)
                    }
                }
            } finally {
                closer.dispose()
                runCatching { sock.close() }
                _liveView.value = false
                withContext(NonCancellable) {
                    withTimeoutOrNull(3_000) {
                        runCatching { http.command("exec_takemisc.cgi", "com" to "stopliveview") }
                    }
                }
            }
        }
    }

    // -- properties ------------------------------------------------------------

    suspend fun props(): List<CamProp> {
        if (!profile.canProps) return emptyList()
        return gate.with(CamMode.REC) {
            OpcParse.camPropList(http.text("get_camprop.cgi", "com" to "desc", "propname" to "desclist"))
        }
    }

    suspend fun setProp(name: String, value: String) = gate.with(CamMode.REC) {
        val xml = "<?xml version=\"1.0\"?>\r\n<set>\r\n<value>$value</value>\r\n</set>\r\n"
        OpcParse.checkOk(
            "set_camprop",
            http.post("set_camprop.cgi", xml.toByteArray(), OpcHttp.TEXT_PLAIN, "com" to "set", "propname" to name),
        )
    }

    // -- status & misc -------------------------------------------------------------

    /** Free bytes on the active card, null when unknown. */
    suspend fun freeBytes(): Long? {
        if (!caps.allows("get_unusedcapacity")) return null
        return runCatching {
            gate.withAny {
                OpcParse.xmlFlat(http.text("get_unusedcapacity.cgi")).values.firstNotNullOfOrNull { it.toLongOrNull() }
            }
        }.getOrNull()
    }

    /** Active slot on dual-slot bodies, null otherwise. */
    suspend fun playSlot(): Int? {
        if (!profile.dualSlot) return null
        return runCatching {
            gate.withAny {
                OpcParse.xmlFlat(http.text("get_playtargetslot.cgi")).values.firstNotNullOfOrNull { it.toIntOrNull() }
            }
        }.getOrNull()
    }

    suspend fun setPlaySlot(slot: Int) = gate.with(CamMode.PLAY) {
        OpcParse.checkOk("set_playtargetslot", http.command("set_playtargetslot.cgi", "targetslot" to slot.toString()))
    }

    suspend fun clearReservations() = gate.withAny {
        OpcParse.checkOk("clear_resvflg", http.command("clear_resvflg.cgi"))
    }

    /** Remote power off. The AP dies with it. */
    suspend fun powerOff() = http.fireAndForget("exec_pwoff.cgi")

    /**
     * Push events while collected (bodies with start_pushevent only;
     * empty flow otherwise).
     */
    fun events(): Flow<PushEvent> = flow {
        if (!profile.pushEvents) return@flow
        OpcParse.checkOk(
            "start_pushevent",
            http.command("start_pushevent.cgi", "port" to Opc.EVENT_PORT.toString()),
        )
        try {
            emitAll(pushEventFrames(http.host, Opc.EVENT_PORT, http.link))
        } finally {
            withContext(NonCancellable) {
                withTimeoutOrNull(2_000) { runCatching { http.command("stop_pushevent.cgi") } }
            }
        }
    }

    /** Leave the body in PLAY (its idle mode). Best effort, bounded. */
    suspend fun idle() {
        withTimeoutOrNull(3_000) { runCatching { gate.with(CamMode.PLAY) {} } }
    }

    override fun close() = http.close()

    private suspend fun syncClock() {
        if (!caps.has("set_utctimediff")) return
        val utc = SimpleDateFormat("yyyyMMdd'T'HHmmss", Locale.US)
            .apply { timeZone = TimeZone.getTimeZone("UTC") }
            .format(Date())
        val offMin = TimeZone.getDefault().getOffset(System.currentTimeMillis()) / 60_000
        val diff = "%s%02d%02d".format(if (offMin >= 0) "+" else "-", abs(offMin) / 60, abs(offMin) % 60)
        runCatching { http.command("set_utctimediff.cgi", "utctime" to utc, "diff" to diff) }
    }

    /** Keep the link up through long transfers (stock: 1800s). */
    suspend fun keepAlive() {
        if (!caps.has("set_timeout")) return
        runCatching { http.command("set_timeout.cgi", "timeoutsec" to "1800") }
    }

    companion object {
        private const val MAX_DIRS = 512
        private const val MAX_FILES = 20_000
        private const val LIVEVIEW_STALL_MS = 10_000L
        private val SIZE_RE = Regex("""(\d+)x(\d+)""")

        /**
         * Handshake: connect mode (UA negotiation) -> command list ->
         * caminfo -> PLAY. Link errors propagate; a body that merely lacks
         * a CGI gets defaults.
         */
        suspend fun connect(http: OpcHttp): OpcCamera {
            val cm = OpcParse.xmlFlat(http.handshake())["connectmode"].orEmpty()
            if (cm.isEmpty()) throw OpcException("not an OPC camera")
            val caps = try {
                OpcParse.capabilities(http.text("get_commandlist.cgi"))
            } catch (_: OpcException) {
                Capabilities()
            }
            val info = try {
                OpcParse.camInfo(http.text("get_caminfo.cgi"))
            } catch (_: OpcException) {
                CameraInfo()
            }
            val cam = OpcCamera(http, CameraProfile.resolve(ConnectMode.of(cm), info, caps))
            cam.gate.with(CamMode.PLAY) {}
            cam.syncClock()
            cam.keepAlive()
            return cam
        }

        private fun pointArg(p: Pair<Int, Int>) =
            "%04dx%04d".format(p.first.coerceIn(0, 9999), p.second.coerceIn(0, 9999))

        private fun looksLikeXml(bytes: ByteArray): Boolean {
            var i = if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() &&
                bytes[2] == 0xBF.toByte()
            ) 3 else 0
            while (i < bytes.size && i < 64) {
                when (bytes[i].toInt().toChar()) {
                    '<' -> return true
                    ' ', '\t', '\r', '\n' -> i++
                    else -> return false
                }
            }
            return false
        }
    }
}
