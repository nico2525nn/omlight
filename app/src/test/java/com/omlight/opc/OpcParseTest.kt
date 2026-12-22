package com.omlight.opc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class OpcParseTest {

    @Before
    fun useKxml() {
        // android.util.Xml is a stub on the JVM; kxml2 implements the same API.
        OpcParse.newParser = { org.kxml2.io.KXmlParser() }
    }

    @Test
    fun imgList_parsesEntries() {
        // date 18324 = 2015-06-23, time 25692 = 12:34:24.
        val body = "VER_100\r\n" +
            "/DCIM/100OLYMP,P6230001.JPG,269117,32,18324,25692\r\n" +
            "/DCIM/100OLYMP,P6230002.ORF,15000000,32,18324,25692\r\n"
        val list = OpcParse.imgList(body)
        assertEquals(2, list.size)
        assertEquals("/DCIM/100OLYMP/P6230001.JPG", list[0].path)
        assertEquals(269117L, list[0].sizeBytes)
        assertFalse(list[0].isDirectory)
        assertTrue(list[1].isRaw)
        assertTrue(list[0].takenAtMillis > 0)
    }

    @Test
    fun imgList_skipsHiddenAndSystem() {
        val body = "VER_100\r\n" +
            "/DCIM/100OLYMP,.hidden,100,2,18324,25692\r\n" +
            "/DCIM/100OLYMP,sys,100,4,18324,25692\r\n" +
            "/DCIM/100OLYMP,vol,0,8,18324,25692\r\n" +
            "/DCIM,100OLYMP,0,16,18324,25692\r\n"
        val list = OpcParse.imgList(body)
        assertEquals(1, list.size)
        assertTrue(list[0].isDirectory)
        assertEquals("/DCIM/100OLYMP", list[0].path)
    }

    @Test
    fun imgList_movieDetection() {
        val body = "VER_100\r\n/DCIM/100OLYMP,P6230001.MOV,999,32,18324,25692\r\n"
        assertTrue(OpcParse.imgList(body)[0].isMovie)
    }

    @Test
    fun dcf_invalid_returnsZero() {
        assertEquals(0L, OpcParse.dcfToMillis(0, 0))
        assertEquals(0L, OpcParse.dcfToMillis(0xFFFF, 0xFFFF))
    }

    @Test
    fun xmlFlat_parsesResponse() {
        val m = OpcParse.xmlFlat(
            "<?xml version=\"1.0\"?>\n<response>\n<result>OK</result>\n</response>"
        )
        assertEquals("OK", m["result"])
    }

    @Test
    fun xmlFlat_parsesBareConnectmode() {
        // Real E-M5 II: no <response> wrapper.
        val m = OpcParse.xmlFlat(
            "<?xml version=\"1.0\"?>\n<connectmode>private</connectmode>"
        )
        assertEquals("private", m["connectmode"])
    }

    @Test
    fun xmlFlat_parsesEventRoot() {
        // Push-event body uses <root> instead of <response>; same depth.
        val m = OpcParse.xmlFlat(
            "<?xml version=\"1.0\"?><root><result>ok</result>" +
                "<location>0320x0240</location><size>0080x0080</size></root>"
        )
        assertEquals("ok", m["result"])
        assertEquals("0320x0240", m["location"])
        assertEquals("0080x0080", m["size"])
    }

    @Test
    fun xmlFlat_emptyBodyIsEmpty() {
        assertTrue(OpcParse.xmlFlat("").isEmpty())
    }

    @Test(expected = MalformedReplyException::class)
    fun xmlFlat_rejectsBrokenXml() {
        OpcParse.xmlFlat("<response><result>ok</response>")
    }

    @Test
    fun camInfo_acceptsCaminfoRoot() {
        assertEquals("E-M5MarkII", OpcParse.camInfo("<?xml version=\"1.0\"?><caminfo><model>E-M5MarkII</model></caminfo>").model)
    }

    @Test(expected = MalformedReplyException::class)
    fun camInfo_rejectsOtherDocuments() {
        // Some other device at the address answering XML is not a camera.
        OpcParse.camInfo("<response><status>ok</status></response>")
    }

    @Test(expected = MalformedReplyException::class)
    fun camInfo_rejectsHtmlMentioningCaminfo() {
        OpcParse.camInfo("<html><body>get_caminfo.cgi not found <caminfo</body></html>")
    }

    @Test
    fun camInfo_toleratesASloppyInside() {
        // The stock app only looks for the two tags.
        val info = OpcParse.camInfo("\uFEFF<?xml version=\"1.0\"?>\r\n<caminfo><model>E-X</model><note>A & B</note></caminfo>\r\n")
        assertEquals("E-X", info.model)
        assertEquals("unknown model, still a camera", "", OpcParse.camInfo("<caminfo><model>E-X</caminfo>").model)
    }

    @Test(expected = MalformedReplyException::class)
    fun camInfo_rejectsATruncatedReply() {
        OpcParse.camInfo("<caminfo><model>E-X</model>")
    }

    @Test(expected = CameraErrorException::class)
    fun checkOk_findsTheErrorInBrokenXml() {
        OpcParse.checkOk("x", "<response><errorcode>12</errorcode><msg>a & b</msg>")
    }

    @Test
    fun commandList_lenientKeepsWhatCameBefore() {
        val c = OpcParse.capabilities("<oishare><cgi name=\"get_imglist\"><http_method type=\"get\"/></cgi><cgi name=\"x", lenient = true)
        assertTrue(c.has("get_imglist"))
    }

    @Test(expected = MalformedReplyException::class)
    fun commandList_truncatedFails() {
        OpcParse.capabilities("<oishare><cgi name=\"get_imglist\"><http_method type=\"get\">")
    }

    @Test
    fun checkOk_plainTextIsAnAck() {
        OpcParse.checkOk("x", "OK")
    }

    @Test(expected = MalformedReplyException::class)
    fun checkOk_brokenXmlFails() {
        OpcParse.checkOk("x", "<response><errorcode>1</response>")
    }

    @Test
    fun imgList_emptyDir() {
        assertTrue(OpcParse.imgList("VER_100\r\n").isEmpty())
        assertTrue(OpcParse.imgList("").isEmpty())
    }


    @Test
    fun camPropList_parsesDesclist() {
        val list = OpcParse.camPropList(
            "<response><desc><propname>EXP_COMP</propname>" +
                "<attribute>getset</attribute><value>0.0</value>" +
                "<enum>-1.0 0.0 +1.0</enum></desc></response>"
        )
        assertEquals(1, list.size)
        assertEquals("EXP_COMP", list[0].name)
        assertTrue(list[0].writable)
        assertEquals(listOf("-1.0", "0.0", "+1.0"), list[0].values)
    }

    @Test
    fun commandList_extractsModes() {
        // Real E-M5 II shape: cmd1/param1, cgi name without .cgi.
        val caps = OpcParse.capabilities(
            "<oishare><cgi name=\"switch_cammode\">" +
                "<http_method type=\"get\"><cmd1 name=\"mode\">" +
                "<param1 name=\"rec\"><cmd2 name=\"lvqty\">" +
                "<param2 name=\"0640x0480\"/>" +
                "</cmd2></param1><param1 name=\"play\"/>" +
                "</cmd1></http_method></cgi></oishare>"
        )
        assertTrue(caps.has("switch_cammode"))
        assertTrue(caps.hasArg("switch_cammode", "mode", "rec"))
        assertTrue(caps.hasArg("switch_cammode", "lvqty", "0640x0480"))
        assertFalse(caps.hasArg("switch_cammode", "mode", "shutter"))
        assertEquals(listOf("0640x0480"), caps.nestedValues("switch_cammode", "mode", "rec", "lvqty"))
    }

    @Test
    fun commandList_acceptsLegacyShape() {
        // AIR-era draft shape still parses.
        val caps = OpcParse.capabilities(
            "<response><cgi name=\"switch_cammode.cgi\">" +
                "<http_method type=\"get\"><cmd name=\"mode\">" +
                "<param name=\"rec\"/><param name=\"play\"/>" +
                "</cmd></http_method></cgi></response>"
        )
        assertTrue(caps.hasArg("switch_cammode", "mode", "rec"))
    }

    @Test
    fun imgList_keepsCameraOrderAndSkipsGarbage() {
        val body = "VER_100\r\nbroken line\r\n/DCIM/100OLYMP,B.JPG,1,32,18324,25692\r\n" +
            "/DCIM/100OLYMP,A.JPG,1,32,18324,25692\r\n"
        assertEquals(listOf("B.JPG", "A.JPG"), OpcParse.imgList(body).map { it.name })
    }

    @Test
    fun checkOk_acceptsEmptyAndOk() {
        OpcParse.checkOk("x", "")
        OpcParse.checkOk("x", "<response><result>OK</result></response>")
        OpcParse.checkOk("x", "<take>ok</take>")
    }

    @Test(expected = CameraErrorException::class)
    fun checkOk_rejectsErrorcode() {
        OpcParse.checkOk("x", "<?xml version=\"1.0\"?><errorcode>1003</errorcode>")
    }

    @Test
    fun checkOk_takeNgReportsFocus() {
        try {
            OpcParse.checkOk("x", "<response><take>ng</take><affocus>ng</affocus></response>")
            throw AssertionError("expected failure")
        } catch (e: TakeFailedException) {
            assertTrue(e.focusFailed)
        }
    }

    @Test
    fun connectMode_parses() {
        assertEquals(ConnectMode.PRIVATE, ConnectMode.of("private"))
        assertEquals(ConnectMode.ONETIME, ConnectMode.of("onetime"))
        assertEquals(ConnectMode.PLAY_ONLY_PRIVATE, ConnectMode.of("playmodeonly_private"))
        assertEquals(ConnectMode.UNKNOWN, ConnectMode.of("weird"))
    }
}
