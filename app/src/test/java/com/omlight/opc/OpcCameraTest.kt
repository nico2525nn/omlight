package com.omlight.opc

import java.util.Collections
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * OpcCamera against a fake body speaking the E-M5 II dialect (real
 * command list fixture): handshake, UA, mode discipline, shooting
 * sequences, preview fallbacks, ranged originals.
 */
class OpcCameraTest {

    private val server = MockWebServer()
    private val log: MutableList<String> = Collections.synchronizedList(ArrayList())
    private var connectMode = "private"
    private var screennail404 = false
    private var oneShotRefused = false
    private var caminfoBody = "<caminfo><model>E-M5MarkII</model></caminfo>"
    private var pwoffStatus = 200
    private var pwoffBody = ""
    private var brokenCommandLists = 0

    private val commandList: String by lazy {
        javaClass.classLoader!!.getResourceAsStream("em5_commandlist.xml")!!.bufferedReader().readText()
    }

    private val original = ByteArray(5000) { (it % 251).toByte() }.also {
        it[0] = 0xFF.toByte(); it[1] = 0xD8.toByte(); it[2] = 0xFF.toByte()
    }

    @Before
    fun setUp() {
        OpcParse.newParser = { org.kxml2.io.KXmlParser() }
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = answer(request)
        }
        server.start()
    }

    @After
    fun tearDown() = server.shutdown()

    private fun MockWebServer.takeRequestsUntil(pred: (RecordedRequest) -> Boolean): RecordedRequest {
        while (true) {
            val r = takeRequest()
            if (pred(r)) return r
        }
    }

    private fun xml(body: String) = MockResponse().setHeader("Content-Type", "text/xml").setBody(body)

    private fun answer(r: RecordedRequest): MockResponse {
        val url = r.requestUrl!!
        val cgi = url.encodedPath.trimStart('/')
        val q = (0 until url.querySize).joinToString("&") { "${url.queryParameterName(it)}=${url.queryParameterValue(it)}" }
        log += if (q.isEmpty()) cgi else "$cgi?$q"
        if (r.getHeader("User-Agent") != Opc.USER_AGENT) return MockResponse().setResponseCode(403)
        return when (cgi) {
            "get_connectmode.cgi" -> xml("<?xml version=\"1.0\"?>\n<connectmode>$connectMode</connectmode>")
            "get_commandlist.cgi" ->
                if (brokenCommandLists-- > 0) xml(commandList.dropLast(2_000)) else xml(commandList)
            "get_caminfo.cgi" -> xml(caminfoBody)
            "exec_pwoff.cgi" -> xml(pwoffBody).setResponseCode(pwoffStatus)
            "switch_cammode.cgi", "set_utctimediff.cgi" -> MockResponse()
            "get_imglist.cgi" -> when (url.queryParameter("DIR")) {
                "/DCIM" -> MockResponse().setBody(
                    "VER_100\r\n/DCIM,100OLYMP,0,16,18324,25692\r\n/DCIM,100__TSB,0,16,18324,25692\r\n",
                )
                "/DCIM/100OLYMP" -> MockResponse().setBody(
                    "VER_100\r\n/DCIM/100OLYMP,P1.JPG,5000,32,18324,25692\r\n" +
                        "/DCIM/100OLYMP,P2.ORF,9,32,18325,25692\r\n",
                )
                else -> MockResponse().setResponseCode(404)
            }
            "get_thumbnail.cgi" -> MockResponse().setHeader("X-Rotation-Info", "6").setBody(Buffer().write(byteArrayOf(1, 2, 3)))
            "get_screennail.cgi" ->
                if (screennail404) MockResponse().setResponseCode(404) else MockResponse().setBody(Buffer().write(byteArrayOf(9)))
            "get_resizeimg.cgi" -> MockResponse().setBody(Buffer().write(byteArrayOf(8)))
            "exec_shutter.cgi" ->
                if (oneShotRefused && url.queryParameter("com")!!.startsWith("1st2nd").or(url.queryParameter("com")!!.startsWith("2nd1st"))) {
                    MockResponse().setResponseCode(520)
                } else {
                    MockResponse()
                }
            "exec_takemotion.cgi" -> xml("<response><take>ok</take></response>")
            "exec_takemisc.cgi" -> MockResponse()
            "DCIM/100OLYMP/P1.JPG" -> {
                val range = r.getHeader("Range")
                if (range == null) {
                    MockResponse().setBody(Buffer().write(original))
                } else {
                    val from = range.removePrefix("bytes=").substringBefore('-').toInt()
                    MockResponse().setResponseCode(206)
                        .setHeader("Content-Range", "bytes $from-${original.size - 1}/${original.size}")
                        .setBody(Buffer().write(original.copyOfRange(from, original.size)))
                }
            }
            else -> MockResponse().setResponseCode(404)
        }
    }

    private fun connect(): OpcCamera = runBlocking {
        OpcCamera.connect(OpcHttp(server.hostName, server.port))
    }

    @Test
    fun handshakeFollowsStockOrder() {
        val cam = connect()
        assertEquals("E-M5MarkII", cam.profile.model)
        assertEquals(ConnectMode.PRIVATE, cam.profile.connectMode)
        assertEquals(CamMode.PLAY, cam.gate.mode.value)
        assertEquals(
            listOf("get_caminfo.cgi", "get_connectmode.cgi", "get_commandlist.cgi", "switch_cammode.cgi?mode=play"),
            log.take(4),
        )
        assertTrue(log.any { it.startsWith("set_utctimediff.cgi") })
    }

    @Test
    fun oneTimeSkipsModeSwitchAndClock() = runBlocking {
        connectMode = "onetime"
        val cam = connect()
        assertTrue(cam.profile.isOneTime)
        cam.library()
        assertTrue(log.none { it.startsWith("switch_cammode") || it.startsWith("set_utctimediff") })
    }

    @Test
    fun queryValuesAreSentVerbatim() = runBlocking {
        connect().thumbnail("/DCIM/100OLYMP/P1.JPG")
        val raw = server.takeRequestsUntil { it.path!!.startsWith("/get_thumbnail") }
        assertEquals("/get_thumbnail.cgi?DIR=/DCIM/100OLYMP/P1.JPG", raw.path)
    }

    @Test
    fun libraryWalksDirectoriesNewestFirst() = runBlocking {
        val cam = connect()
        val list = cam.library()
        assertEquals(listOf("/DCIM/100OLYMP/P2.ORF", "/DCIM/100OLYMP/P1.JPG"), list.map { it.path })
        assertTrue("100__TSB is not a DCF folder", log.none { it.contains("__TSB") })
        assertTrue(list[0].isRaw)
    }

    @Test
    fun thumbnailCarriesRotation() = runBlocking {
        val t = connect().thumbnail("/DCIM/100OLYMP/P1.JPG")
        assertEquals(90, t.degrees)
        assertArrayEquals(byteArrayOf(1, 2, 3), t.jpeg)
    }

    @Test
    fun previewUsesResizeAtAdvertisedSize() = runBlocking {
        assertArrayEquals(byteArrayOf(8), connect().preview("/DCIM/100OLYMP/P1.JPG"))
        assertTrue(log.contains("get_resizeimg.cgi?DIR=/DCIM/100OLYMP/P1.JPG&size=1920"))
        assertArrayEquals(byteArrayOf(9), connect().preview("/DCIM/100OLYMP/P2.ORF"))
    }

    @Test
    fun shotWithoutLiveviewUsesTwoStageShutter() = runBlocking {
        val cam = connect()
        log.clear()
        cam.takePicture()
        assertEquals(
            listOf(
                "switch_cammode.cgi?mode=shutter",
                "exec_shutter.cgi?com=1st2ndpush",
                "exec_shutter.cgi?com=2nd1strelease",
            ),
            log.toList(),
        )
        // Next PLAY user switches back.
        cam.library()
        assertTrue(log.contains("switch_cammode.cgi?mode=play"))
    }

    @Test
    fun refusedOneShotFallsBackToFourStepsAndRemembers() = runBlocking {
        oneShotRefused = true
        val cam = connect()
        log.clear()
        cam.takePicture()
        assertEquals(
            listOf(
                "switch_cammode.cgi?mode=shutter",
                "exec_shutter.cgi?com=1st2ndpush",
                // Best-effort release so a half-accepted press never sticks.
                "exec_shutter.cgi?com=2nd1strelease",
                "exec_shutter.cgi?com=1stpush",
                "exec_shutter.cgi?com=2ndpush",
                "exec_shutter.cgi?com=2ndrelease",
                "exec_shutter.cgi?com=1strelease",
            ),
            log.toList(),
        )
        log.clear()
        cam.takePicture()
        assertEquals(
            listOf(
                "exec_shutter.cgi?com=1stpush",
                "exec_shutter.cgi?com=2ndpush",
                "exec_shutter.cgi?com=2ndrelease",
                "exec_shutter.cgi?com=1strelease",
            ),
            log.toList(),
        )
    }

    @Test
    fun cancelledShotStillReleasesTheShutter() = runBlocking {
        val cam = connect()
        log.clear()
        val shot = launch(Dispatchers.IO) { cam.takePicture() }
        withTimeout(5_000) { while ("exec_shutter.cgi?com=1st2ndpush" !in log) delay(10) }
        shot.cancelAndJoin()
        withTimeout(5_000) { while ("exec_shutter.cgi?com=2nd1strelease" !in log) delay(10) }
    }

    @Test
    fun liveviewRefusedOnceShutdownStarted() = runBlocking {
        val cam = connect()
        cam.shutdownLiveView()
        log.clear()
        val r = runCatching { cam.liveView { } }
        assertTrue(r.exceptionOrNull() is kotlinx.coroutines.CancellationException)
        assertTrue("no REC switch or stream start after shutdown", log.isEmpty())
    }

    @Test
    fun nonCameraAtTheAddressIsRejected() {
        caminfoBody = "<response><status>ok</status></response>"
        val r = runCatching { connect() }
        assertTrue(r.exceptionOrNull() is MalformedReplyException)
        assertTrue("never goes past the liveness check", log.none { it.startsWith("get_commandlist") })
    }

    @Test
    fun refusedPowerOffIsNotReportedAsDone() = runBlocking {
        val cam = connect()
        pwoffStatus = 520
        val r = runCatching { cam.powerOff() }
        assertTrue(r.exceptionOrNull() is HttpStatusException)
        // Some refusals come as HTTP 200 with an error document.
        pwoffStatus = 200
        pwoffBody = "<response><errorcode>1</errorcode></response>"
        assertTrue(runCatching { cam.powerOff() }.exceptionOrNull() is CameraErrorException)
        pwoffBody = ""
        cam.powerOff()
        pwoffBody = "<response><res" // went dark mid-reply: that is success
        cam.powerOff()
    }

    @Test
    fun aCutOffCommandListIsFetchedAgain() {
        val whole = connect().profile
        brokenCommandLists = 1
        assertEquals(whole, connect().profile)
        brokenCommandLists = 2
        assertTrue("still connects with what was readable", connect().profile.caps.has("get_imglist"))
    }

    @Test
    fun recSwitchCarriesLiveviewSize() = runBlocking {
        val cam = connect()
        log.clear()
        cam.movie(start = true)
        assertEquals("switch_cammode.cgi?mode=rec&lvqty=0640x0480", log.first())
        assertEquals("exec_takemotion.cgi?com=startmovietake", log[1])
    }

    @Test
    fun originalResumesWithRange() = runBlocking {
        val cam = connect()
        val got = cam.original("/DCIM/100OLYMP/P1.JPG", 1000) { r ->
            assertEquals(206, r.code)
            r.body!!.bytes()
        }
        assertArrayEquals(original.copyOfRange(1000, original.size), got)
    }

    @Test
    fun deleteUnsupportedNeverHitsTheWire() = runBlocking {
        val cam = connect()
        log.clear()
        val r = runCatching { cam.delete("/DCIM/100OLYMP/P1.JPG") }
        assertTrue(r.exceptionOrNull() is UnsupportedException)
        assertTrue(log.isEmpty())
    }
}
