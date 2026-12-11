package com.omlight.opc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Real-body fixtures: E-M10 public capture (0l.de) + our own E-M5 II
 * dump. Guards the AST parser and dialect detection against the exact
 * bytes shipping cameras send.
 */
class CapabilityFixtureTest {

    @Before
    fun useKxml() {
        OpcParse.newParser = { org.kxml2.io.KXmlParser() }
    }

    private fun load(name: String): String =
        javaClass.classLoader!!.getResourceAsStream(name)!!
            .bufferedReader().readText()

    @Test
    fun em10_parses() {
        val doc = OpcParse.capabilities(load("em10_commandlist.xml"))
        assertEquals("2.20", doc.version)
        assertTrue(doc.support.contains("remote"))
        assertTrue(doc.has("switch_cammode"))
        assertTrue(doc.has("exec_shutter"))
        assertTrue(doc.hasArg("switch_cammode", "mode", "shutter"))
        assertTrue(doc.hasArg("exec_takemotion", "com", "starttake"))
        assertFalse(doc.hasArg("exec_takemotion", "com", "newstarttake"))
        assertTrue(doc.hasArg("exec_takemisc", "com", "ctrlzoom"))
        // Nested: lvqty only under mode=rec.
        val lv = doc.nestedValues("switch_cammode", "mode", "rec", "lvqty")
        assertTrue(lv.contains("0640x0480"))
        // No push events on E-M10 either.
        assertFalse(doc.has("start_pushevent"))
    }

    @Test
    fun em5_parses() {
        val doc = OpcParse.capabilities(load("em5_commandlist.xml"))
        assertEquals("4.00", doc.version)
        assertTrue(doc.hasArg("exec_takemotion", "com", "starttake"))
        assertTrue(doc.hasArg("exec_takemisc", "com", "ctrlzoom"))
        assertTrue(doc.hasArg("exec_shutter", "com", "1stpush"))
        val lv = doc.nestedValues("switch_cammode", "mode", "rec", "lvqty")
        assertEquals(5, lv.size)
        assertFalse(doc.has("start_pushevent"))
        assertFalse(doc.has("exec_erase"))
    }

    @Test
    fun em5_props_known() {
        val doc = OpcParse.capabilities(load("em5_commandlist.xml"))
        val descs = doc.nestedValues("get_camprop", "com", "desc", "propname")
        assertTrue(descs.contains("expcomp"))
        assertTrue(descs.contains("desclist"))
        val sets = doc.nestedValues("set_camprop", "com", "set", "propname")
        assertTrue(sets.contains("expcomp"))
    }

    @Test
    fun em5_profile() {
        val doc = OpcParse.capabilities(load("em5_commandlist.xml"))
        val p = CameraProfile.resolve(ConnectMode.PRIVATE, CameraInfo("E-M5MarkII"), doc)
        assertEquals("4.00", p.version)
        assertTrue(p.remote)
        assertTrue(p.zoom)
        assertTrue(p.shutterMode)
        assertTrue(p.oneShotShutter)
        assertEquals("0640x0480", p.liveviewSize)
        assertEquals("0320x0240", p.liveviewSizes.first())
        assertEquals("1920", p.previewSize)
        assertFalse(p.canErase)
        assertFalse(p.keepAlive)
        assertFalse(p.encodeQuery)
        assertTrue(p.canPowerOff)
    }

    @Test
    fun em10_profile() {
        val doc = OpcParse.capabilities(load("em10_commandlist.xml"))
        val p = CameraProfile.resolve(ConnectMode.PRIVATE, CameraInfo("E-M10"), doc)
        assertEquals("2.20", p.version)
        assertTrue(p.remote)
        assertTrue(p.encodeQuery)
        assertTrue(p.canZoomToEnd)
        assertEquals("0640x0480", p.liveviewSize)
    }

    @Test
    fun missingRequiredCommandMeansNoRemote() {
        val xml = "<oishare><version>4.00</version><cgi name=\"get_connectmode\"><http_method type=\"get\"/></cgi>" +
            "<cgi name=\"get_imglist\"><http_method type=\"get\"/></cgi></oishare>"
        val p = CameraProfile.resolve(ConnectMode.PRIVATE, CameraInfo(), OpcParse.capabilities(xml))
        assertFalse(p.remote)
        assertFalse(p.canProps)
        assertEquals(CameraProfile.AfLock.NONE, p.afLock)
    }

    @Test
    fun playOnlyPrivateKeepsAliveAndPowersOffWithBle() {
        val xml = "<oishare><cgi name=\"set_timeout\"><http_method type=\"get\"/></cgi>" +
            "<cgi name=\"exec_pwoff\"><http_method type=\"get\"><cmd1 name=\"mode\">" +
            "<param1 name=\"withble\"/></cmd1></http_method></cgi></oishare>"
        val caps = OpcParse.capabilities(xml)
        val p = CameraProfile.resolve(ConnectMode.PLAY_ONLY_PRIVATE, CameraInfo(), caps)
        assertTrue(p.keepAlive)
        assertTrue(p.powerOffWithBle)
        val q = CameraProfile.resolve(ConnectMode.PRIVATE, CameraInfo(), caps)
        assertFalse(q.keepAlive)
        assertFalse(q.powerOffWithBle)
    }

    @Test
    fun rawPreviewFollowsCaminfoFlag() {
        val doc = OpcParse.capabilities(load("em5_commandlist.xml"))
        val off = CameraInfo("x", mapOf("GetRawImageSupport" to "notavailable"))
        assertFalse(CameraProfile.resolve(ConnectMode.PRIVATE, off, doc).rawPreview)
        val on = CameraInfo("x", mapOf("GetRawImageSupport" to "available"))
        assertTrue(CameraProfile.resolve(ConnectMode.PRIVATE, on, doc).rawPreview)
    }

    @Test
    fun dcfFolders() {
        assertTrue(OpcCamera.isDcfFolder("100OLYMP"))
        assertTrue(OpcCamera.isDcfFolder("101_PANA"))
        assertFalse(OpcCamera.isDcfFolder("100__TSB"))
        assertFalse(OpcCamera.isDcfFolder("099OLYMP"))
        assertFalse(OpcCamera.isDcfFolder("MISC"))
    }
}
