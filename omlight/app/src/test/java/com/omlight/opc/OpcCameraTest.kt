package com.omlight.opc

import java.util.Collections
import kotlinx.coroutines.runBlocking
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
    private var acceptSpecUaOnly = false
    private var screennail404 = false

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

    private fun xml(body: String) = MockResponse().setHeader("Content-Type", "text/xml").setBody(body)

    private fun answer(r: RecordedRequest): MockResponse {
        val url = r.requestUrl!!
        val cgi = url.encodedPath.trimStart('/')
        val q = (0 until url.querySize).joinToString("&") { "${url.queryParameterName(it)}=${url.queryParameterValue(it)}" }
        log += if (q.isEmpty()) cgi else "$cgi?$q"
        val ua = r.getHeader("User-Agent")
        if (acceptSpecUaOnly && ua != Opc.UA_SPEC) return MockResponse().setResponseCode(403)
        return when (cgi) {
            "get_connectmode.cgi" -> xml("<?xml version=\"1.0\"?>\n<connectmode>private</connectmode>")
            "get_commandlist.cgi" -> xml(commandList)
            "get_caminfo.cgi" -> xml("<caminfo><model>E-M5MarkII</model></caminfo>")
            "switch_cammode.cgi", "set_utctimediff.cgi" -> MockResponse()
            "get_imglist.cgi" -> when (url.queryParameter("DIR")) {
                "/DCIM" -> MockResponse().setBody("VER_100\r\n/DCIM,100OLYMP,0,16,18324,25692\r\n")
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
            "exec_shutter.cgi" -> MockResponse()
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
    fun handshakeBuildsProfileAndEntersPlay() {
        val cam = connect()
        assertEquals("E-M5MarkII", cam.profile.model)
        assertEquals(ConnectMode.PRIVATE, cam.profile.connectMode)
        assertEquals(Opc.UA_OISHARE, cam.http.userAgent)
        assertEquals(CamMode.PLAY, cam.gate.mode.value)
        assertEquals(
            listOf("get_connectmode.cgi", "get_commandlist.cgi", "get_caminfo.cgi", "switch_cammode.cgi?mode=play"),
            log.take(4),
        )
        assertTrue(log.any { it.startsWith("set_utctimediff.cgi") })
    }

    @Test
    fun fallsBackToSpecUserAgent() {
        acceptSpecUaOnly = true
        val cam = connect()
        assertEquals(Opc.UA_SPEC, cam.http.userAgent)
    }

    @Test
    fun libraryWalksDirectoriesNewestFirst() = runBlocking {
        val cam = connect()
        val list = cam.library()
        assertEquals(listOf("/DCIM/100OLYMP/P2.ORF", "/DCIM/100OLYMP/P1.JPG"), list.map { it.path })
        assertTrue(list[0].isRaw)
    }

    @Test
    fun thumbnailCarriesRotation() = runBlocking {
        val t = connect().thumbnail("/DCIM/100OLYMP/P1.JPG")
        assertEquals(90, t.degrees)
        assertArrayEquals(byteArrayOf(1, 2, 3), t.jpeg)
    }

    @Test
    fun previewFallsBackToResize() = runBlocking {
        screennail404 = true
        assertArrayEquals(byteArrayOf(8), connect().preview("/DCIM/100OLYMP/P1.JPG"))
    }

    @Test
    fun shotWithoutLiveviewUsesTwoStageShutter() = runBlocking {
        val cam = connect()
        log.clear()
        cam.takePicture()
        assertEquals(
            listOf(
                "switch_cammode.cgi?mode=shutter",
                "exec_shutter.cgi?com=1stpush",
                "exec_shutter.cgi?com=2ndpush",
                "exec_shutter.cgi?com=2ndrelease",
                "exec_shutter.cgi?com=1strelease",
            ),
            log.toList(),
        )
        // Next PLAY user switches back.
        cam.library()
        assertTrue(log.contains("switch_cammode.cgi?mode=play"))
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
