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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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
    override val profile: CameraProfile,
) : ShootingCamera, Closeable {

    val gate = ModeGate(::switchMode)

    /** The body rejected the one-shot shutter pair once; use two-stage from now on. */
    @Volatile private var oneShotRefused = false

    @Volatile private var streamJob: Job? = null
    @Volatile private var closing = false

    /** Liveview requested (possibly still waiting for REC or starting). */
    private val liveViewWanted = java.util.concurrent.atomic.AtomicInteger()

    /** Local UDP port for liveview; 0 = ephemeral (emulators pin it to forward). */
    @Volatile var liveViewPort: Int = 0

    private val _liveView = MutableStateFlow(false)
    /** True while [liveView] streams. */
    override val liveViewActive: StateFlow<Boolean> = _liveView.asStateFlow()

    private val caps get() = profile.caps

    // -- modes -----------------------------------------------------------------

    private suspend fun switchMode(m: CamMode) {
        val params = buildList {
            add("mode" to m.wire)
            if (m == CamMode.REC) add("lvqty" to profile.liveviewSize)
        }
        OpcParse.checkOk("switch_cammode", http.command("switch_cammode.cgi", *params.toTypedArray()))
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
                when {
                    !e.isDirectory -> out[e.path] = e
                    // Under /DCIM only DCF folders ("100OLYMP"); the stock
                    // app skips everything else, including "100__TSB".
                    dir == "/DCIM" && !isDcfFolder(e.name) -> Unit
                    else -> stack.addLast(e.path)
                }
            }
        }
        if (profile.isOneTime && caps.has("get_rsvimglist")) {
            (tolerate("get_rsvimglist") { OpcParse.imgList(http.text("get_rsvimglist.cgi")) } ?: emptyList())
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
            exceeds4GB = h["X-Exceed-4GB"]?.trim() == "1",
        )
    }

    /**
     * Display JPEG, stock rules: RAW via `get_screennail` (only when the
     * body supports RAW previews), everything else via
     * `get_resizeimg_witherr` / `get_resizeimg` at the profile's size.
     */
    suspend fun preview(path: String): ByteArray = gate.with(CamMode.PLAY) {
        val raw = path.substringAfterLast('.', "").equals("ORF", ignoreCase = true)
        if (raw) {
            if (!profile.rawPreview) throw UnsupportedException("raw preview")
            return@with http.bytes("get_screennail.cgi", "DIR" to path).first
        }
        val size = profile.previewSize
        if (caps.has("get_resizeimg_witherr")) {
            try {
                return@with http.bytes("get_resizeimg_witherr.cgi", "DIR" to path, "size" to size).first
            } catch (e: OpcException) {
                Diag.warn("get_resizeimg_witherr refused, trying get_resizeimg", e)
            }
        }
        http.bytes("get_resizeimg.cgi", "DIR" to path, "size" to size).first
    }

    /**
     * Shooting info rows. Sources, best first: the original's head (true
     * size + full EXIF), camera CGI, the preview's EXIF (size stripped:
     * the preview is a transcode and lies about dimensions). Never throws.
     */
    suspend fun photoInfo(path: String, preview: ByteArray?): PhotoInfo = gate.with(CamMode.PLAY) {
        var info = preview?.let { PhotoInfoParse.fromJpeg(it).withoutSize() } ?: PhotoInfo()
        val cgi = if (!caps.has("get_exif")) PhotoInfo() else tolerate("get_exif") {
            val (bytes, _) = http.bytes("get_exif.cgi", "DIR" to path)
            when {
                bytes.isEmpty() || bytes.size > 512 * 1024 -> PhotoInfo()
                looksLikeXml(bytes) -> PhotoInfoParse.fromCgi(OpcParse.xmlFlat(bytes.toString(Charsets.UTF_8)))
                else -> PhotoInfoParse.fromJpeg(bytes)
            }
        } ?: PhotoInfo()
        if (!CamEntry.isMoviePath(path)) {
            tolerate("original head") { originalHead(path) }?.let { head ->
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
        if (sec == null && caps.has("get_movplaytime")) {
            sec = tolerate("get_movplaytime") {
                gate.with(CamMode.PLAY) {
                    OpcParse.xmlFlat(http.text("get_movplaytime.cgi", "DIR" to path))
                        .values.firstNotNullOfOrNull { it.toIntOrNull() }
                }
            }
        }
        if (size == null && caps.has("get_movfileinfo")) {
            size = tolerate("get_movfileinfo") {
                gate.with(CamMode.PLAY) {
                    val m = OpcParse.xmlFlat(http.text("get_movfileinfo.cgi", "DIR" to path))
                    m["moviesize"] ?: m["size"]
                }
            }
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
        gate.with(CamMode.PLAY) {
            OpcParse.checkOk("exec_erase", http.command("exec_erase.cgi", "DIR" to path))
        }
    }

    // -- shooting --------------------------------------------------------------

    /**
     * One still. During liveview the body is already in REC with AF
     * running: `exec_takemotion` fires at once. Without liveview, bodies
     * with remote release use the two-stage shutter; others enter REC.
     * [point] (liveview coordinates) focuses there first when given.
     */
    override suspend fun takePicture(point: Pair<Int, Int>?) {
        when {
            // Also while liveview is still starting: a SHUTTER request would
            // queue behind the stream's REC and fire much later.
            liveViewActive.value || liveViewWanted.get() > 0 -> gate.with(CamMode.REC) { takeMotion(point) }
            profile.shutterMode -> shutterRelease()
            else -> gate.with(CamMode.REC) {
                // Optional prep step; the take itself reports real failures.
                if (profile.canTakeReady) tolerate("takeready") { http.command("exec_takemotion.cgi", "com" to "takeready") }
                takeMotion(point)
            }
        }
    }

    private suspend fun takeMotion(point: Pair<Int, Int>?) {
        if (!profile.remote) throw UnsupportedException("exec_takemotion")
        val params = buildList {
            add("com" to "starttake")
            point?.let { add("point" to pointArg(it)) }
        }
        OpcParse.checkOk("exec_takemotion", http.command("exec_takemotion.cgi", *params.toTypedArray()))
    }

    /**
     * Remote release. Stock default is the one-shot pair (`1st2ndpush`,
     * then `2nd1strelease`); bodies that don't list it get the two-stage
     * sequence of the physical button (half press, full press, release).
     */
    private suspend fun shutterRelease() = gate.with(CamMode.SHUTTER) {
        suspend fun press(com: String) =
            OpcParse.checkOk("exec_shutter", http.command("exec_shutter.cgi", "com" to com))
        // Every path releases in finally (NonCancellable): a cancel between
        // press and release must never leave the shutter held down.
        if (profile.oneShotShutter && !oneShotRefused) {
            try {
                press("1st2ndpush")
                delay(300)
            } catch (e: OpcException) {
                // Busy (503) or a failed take is not a refusal of the command.
                if (e is TakeFailedException || (e is HttpStatusException && e.isBusy)) throw e
                // Refused: fall back to the two-stage press for this session.
                oneShotRefused = true
            } finally {
                withContext(NonCancellable) { tolerate("shutter release") { press("2nd1strelease") } }
            }
            if (!oneShotRefused) return@with
        }
        try {
            val focused = try {
                press("1stpush")
                true
            } catch (e: OpcException) {
                if (e is HttpStatusException && e.isBusy) throw e
                false
            }
            delay(if (focused) 1_000 else 300)
            press("2ndpush")
            delay(500)
        } finally {
            withContext(NonCancellable) {
                tolerate("shutter 2ndrelease") { press("2ndrelease") }
                tolerate("shutter 1strelease") { press("1strelease") }
            }
        }
    }

    override suspend fun movie(start: Boolean) = gate.with(CamMode.REC) {
        if (!profile.remote) throw UnsupportedException("movie")
        val com = if (start) "startmovietake" else "stopmovietake"
        OpcParse.checkOk("exec_takemotion", http.command("exec_takemotion.cgi", "com" to com))
    }

    /** Just-taken image (recview, else last JPEG). */
    override suspend fun lastShot(): ByteArray = gate.withAny {
        var last: IOException? = null
        for (com in listOf("getrecview", "getlastjpg")) {
            if (!caps.hasArg("exec_takemisc", "com", com)) continue
            try {
                return@withAny http.bytes("exec_takemisc.cgi", "com" to com).first
            } catch (e: IOException) {
                Diag.warn("$com unavailable", e)
                last = e
            }
        }
        throw last ?: UnsupportedException("recview")
    }

    override suspend fun selfTimer(on: Boolean) {
        if (!profile.canSelfTimer) throw UnsupportedException("set_takemode")
        gate.with(CamMode.REC) {
            OpcParse.checkOk("set_takemode", http.command("set_takemode.cgi", "com" to if (on) "selftimer" else "normal"))
        }
    }

    /** Lock AF (and AE where supported) at a liveview coordinate. */
    override suspend fun afLock(x: Int, y: Int) = gate.with(CamMode.REC) {
        val com = when (profile.afLock) {
            CameraProfile.AfLock.ASSIGN_AFLOCK -> "assignaflock"
            CameraProfile.AfLock.ASSIGN_AFFRAME -> "assignafframe"
            CameraProfile.AfLock.NONE -> throw UnsupportedException("af lock")
        }
        OpcParse.checkOk("exec_takemotion", http.command("exec_takemotion.cgi", "com" to com, "point" to pointArg(x to y)))
    }

    override suspend fun afRelease() = gate.with(CamMode.REC) {
        val com = when (profile.afLock) {
            CameraProfile.AfLock.ASSIGN_AFLOCK -> "releaseaflock"
            CameraProfile.AfLock.ASSIGN_AFFRAME -> "releaseafframe"
            CameraProfile.AfLock.NONE -> return@with
        }
        tolerate(com) { http.command("exec_takemotion.cgi", "com" to com) }
        Unit
    }

    override suspend fun zoom(dir: ZoomDir, start: Boolean) {
        if (!profile.zoom) throw UnsupportedException("zoom")
        gate.with(CamMode.REC) {
            val move = when {
                !start -> "off"
                dir == ZoomDir.TELE -> "telemove"
                else -> "widemove"
            }
            OpcParse.checkOk("exec_takemisc", http.command("exec_takemisc.cgi", "com" to "ctrlzoom", "move" to move))
        }
    }

    /** Liveview frame size in coordinate space (lvqty), e.g. 640x480. */
    override val liveViewDims: Pair<Int, Int>
        get() = SIZE_RE.find(profile.liveviewSize)?.let {
            it.groupValues[1].toInt() to it.groupValues[2].toInt()
        } ?: (640 to 480)

    /**
     * Stream liveview JPEGs to [onFrame] until cancelled. Holds REC for
     * the whole session; shots join it, PLAY users wait.
     */
    override suspend fun liveView(onFrame: suspend (ByteArray) -> Unit) {
        if (!profile.remote) throw UnsupportedException("liveview")
        if (closing) throw CancellationException("camera closing")
        liveViewWanted.incrementAndGet()
        try {
            gate.with(CamMode.REC) {
                if (closing) throw CancellationException("camera closing")
                streamLiveView(onFrame)
            }
        } finally {
            liveViewWanted.decrementAndGet()
        }
    }

    /**
     * Before teardown: stop a running liveview stream (and its
     * `stopliveview`), bounded, and refuse any that would start after.
     */
    suspend fun shutdownLiveView() {
        closing = true
        val job = streamJob ?: return
        job.cancel()
        withTimeoutOrNull(3_000) { job.join() }
    }

    private suspend fun streamLiveView(onFrame: suspend (ByteArray) -> Unit) {
        withContext(Dispatchers.IO) {
            val me = coroutineContext.job
            streamJob = me
            val sock = DatagramSocket(null)
            val closer = coroutineContext.job.invokeOnCompletion { sock.close() }
            try {
                http.link.bindDatagram(sock)
                sock.reuseAddress = true
                sock.bind(InetSocketAddress(liveViewPort))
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
                if (streamJob === me) streamJob = null
                closer.dispose()
                sock.close()
                _liveView.value = false
                withContext(NonCancellable) {
                    withTimeoutOrNull(3_000) {
                        tolerate("stopliveview") { http.command("exec_takemisc.cgi", "com" to "stopliveview") }
                    }
                }
            }
        }
    }

    // -- properties ------------------------------------------------------------

    override suspend fun props(): List<CamProp> {
        if (!profile.canProps) return emptyList()
        return gate.with(CamMode.REC) {
            OpcParse.camPropList(http.text("get_camprop.cgi", "com" to "desc", "propname" to "desclist"))
        }
    }

    override suspend fun setProp(name: String, value: String) = gate.with(CamMode.REC) {
        val xml = "<?xml version=\"1.0\"?>\r\n<set>\r\n<value>$value</value>\r\n</set>\r\n"
        OpcParse.checkOk(
            "set_camprop",
            http.post("set_camprop.cgi", xml.toByteArray(), OpcHttp.TEXT_PLAIN, "com" to "set", "propname" to name),
        )
    }

    // -- status & misc -------------------------------------------------------------

    /** Free bytes on the active card, null when unknown. */
    suspend fun freeBytes(): Long? {
        if (!caps.has("get_unusedcapacity")) return null
        return tolerate("get_unusedcapacity") {
            gate.withAny {
                OpcParse.xmlFlat(http.text("get_unusedcapacity.cgi")).values.firstNotNullOfOrNull { it.toLongOrNull() }
            }
        }
    }

    /** Active slot on dual-slot bodies, null otherwise. */
    suspend fun playSlot(): Int? {
        if (!profile.dualSlot) return null
        return tolerate("get_playtargetslot") {
            gate.withAny {
                OpcParse.xmlFlat(http.text("get_playtargetslot.cgi")).values.firstNotNullOfOrNull { it.toIntOrNull() }
            }
        }
    }

    suspend fun setPlaySlot(slot: Int) = gate.with(CamMode.PLAY) {
        OpcParse.checkOk("set_playtargetslot", http.command("set_playtargetslot.cgi", "targetslot" to slot.toString()))
    }

    suspend fun clearReservations() = gate.withAny {
        OpcParse.checkOk("clear_resvflg", http.command("clear_resvflg.cgi"))
    }

    /** Remote power off. The AP dies with it. */
    suspend fun powerOff() =
        if (profile.powerOffWithBle) http.fireAndForget("exec_pwoff.cgi", "mode" to "withble")
        else http.fireAndForget("exec_pwoff.cgi")

    /** Leave the body in PLAY (its idle mode). Best effort, bounded. */
    suspend fun idle() {
        if (profile.isOneTime) return
        val done = withTimeoutOrNull(3_000) { tolerate("idle (back to PLAY)") { gate.with(CamMode.PLAY) {} } }
        if (done == null) Diag.warn("idle: camera did not return to PLAY")
    }

    override fun close() = http.close()

    private suspend fun syncClock() {
        if (!caps.has("set_utctimediff")) return
        val utc = SimpleDateFormat("yyyyMMdd'T'HHmmss", Locale.US)
            .apply { timeZone = TimeZone.getTimeZone("UTC") }
            .format(Date())
        val offMin = TimeZone.getDefault().getOffset(System.currentTimeMillis()) / 60_000
        val diff = "%s%02d%02d".format(if (offMin >= 0) "+" else "-", abs(offMin) / 60, abs(offMin) % 60)
        tolerate("set_utctimediff") { http.command("set_utctimediff.cgi", "utctime" to utc, "diff" to diff) }
    }

    /** Keep the link up (stock: every ~300 s on play-only private bodies). */
    suspend fun keepAlive() {
        if (!profile.keepAlive) return
        tolerate("set_timeout") { http.command("set_timeout.cgi", "timeoutsec" to "1800") }
    }

    companion object {
        private const val MAX_DIRS = 512
        private const val MAX_FILES = 20_000
        private const val LIVEVIEW_STALL_MS = 10_000L
        private val SIZE_RE = Regex("""(\d+)x(\d+)""")

        /**
         * Stock handshake: `get_caminfo` (the liveness check, retried) ->
         * `get_connectmode` -> `get_commandlist` -> PLAY + clock sync
         * (both skipped on One-Time links). Link errors propagate.
         */
        suspend fun connect(http: OpcHttp): OpcCamera {
            val info = caminfoWithRetry(http)
            // Old bodies lack these CGIs (HTTP error): unknown, handled by the
            // profile. A garbled connect mode is reported and treated the same.
            val cm = try {
                OpcParse.xmlFlat(http.text("get_connectmode.cgi"))["connectmode"].orEmpty()
            } catch (e: HttpStatusException) {
                Diag.warn("get_connectmode unavailable", e)
                ""
            } catch (e: MalformedReplyException) {
                Diag.warn("get_connectmode unreadable", e)
                ""
            }
            val caps = try {
                commandList(http)
            } catch (e: HttpStatusException) {
                Diag.warn("get_commandlist unavailable", e)
                Capabilities()
            }
            val profile = CameraProfile.resolve(ConnectMode.of(cm), info, caps)
            http.encodeQuery = profile.encodeQuery
            val cam = OpcCamera(http, profile)
            if (profile.isOneTime) {
                // One-Time links stay in the mode the body chose.
                cam.gate.assume(CamMode.PLAY)
            } else {
                cam.gate.with(CamMode.PLAY) {}
                cam.syncClock()
            }
            cam.keepAlive()
            return cam
        }

        /**
         * The command list drives every feature, so a broken one (cut off by
         * a bad link) is fetched again. Still broken: that's how this body
         * writes it, and part of the features beats no connection.
         */
        private suspend fun commandList(http: OpcHttp): Capabilities = try {
            OpcParse.capabilities(http.text("get_commandlist.cgi"))
        } catch (e: MalformedReplyException) {
            Diag.warn("get_commandlist broken, asking again", e)
            OpcParse.capabilities(http.text("get_commandlist.cgi"), lenient = true)
        }

        /**
         * A complete `<caminfo>` document = a camera answered (see
         * [OpcParse.camInfo]). Stock: 3 tries, 2 s apart.
         */
        private suspend fun caminfoWithRetry(http: OpcHttp): CameraInfo {
            var last: Exception? = null
            repeat(3) { attempt ->
                try {
                    return OpcParse.camInfo(http.text("get_caminfo.cgi"))
                } catch (e: IOException) {
                    Diag.warn("get_caminfo attempt ${attempt + 1}", e)
                    last = e
                }
                if (attempt < 2) delay(2_000)
            }
            throw last ?: OpcException("no answer")
        }

        /** DCF folder: three digits ≥ 100 + five word chars, not the "__TSB" cache. */
        internal fun isDcfFolder(name: String): Boolean =
            DCF_FOLDER.matches(name) && name.take(3).toInt() >= 100 && !name.endsWith("__TSB")

        private val DCF_FOLDER = Regex("""^\d{3}\w{5}$""")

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
