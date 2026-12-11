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
        assertEquals("switch_cammode", p.modeCgi)
        assertEquals("starttake", p.takeCom)
        assertEquals(CameraProfile.Zoom.CTRLZOOM, p.zoom)
        assertTrue(p.shutterMode)
        assertEquals("0640x0480", p.liveviewSize)
        assertEquals("0320x0240", p.liveviewSizes.first())
        assertFalse(p.pushEvents)
        assertFalse(p.canErase)
        assertFalse(p.adminInMaintenance)
        assertTrue(p.canProps)
        assertFalse(p.isOneTime)
    }

    @Test
    fun em10_profile() {
        val doc = OpcParse.capabilities(load("em10_commandlist.xml"))
        val p = CameraProfile.resolve(ConnectMode.PRIVATE, CameraInfo("E-M10"), doc)
        assertEquals("switch_cammode", p.modeCgi)
        assertEquals("starttake", p.takeCom)
        assertTrue(p.shutterMode)
        assertEquals("0640x0480", p.liveviewSize)
    }

    @Test
    fun air_profile_from_spec_spellings() {
        val xml = "<oishare><cgi name=\"switch_cameramode\"><http_method type=\"get\">" +
            "<cmd1 name=\"mode\"><param1 name=\"rec\"/><param1 name=\"play\"/>" +
            "<param1 name=\"playmaintenance\"/></cmd1></http_method></cgi>" +
            "<cgi name=\"exec_takemotion\"><http_method type=\"get\"><cmd1 name=\"com\">" +
            "<param1 name=\"newstarttake\"/></cmd1></http_method></cgi>" +
            "<cgi name=\"exec_takemisc\"><http_method type=\"get\"><cmd1 name=\"com\">" +
            "<param1 name=\"newctrlzoom\"/></cmd1></http_method></cgi>" +
            "<cgi name=\"exec_erase\"><http_method type=\"get\"><cmd1 name=\"DIR\"/></http_method></cgi>" +
            "</oishare>"
        val p = CameraProfile.resolve(ConnectMode.OPC, CameraInfo("AIR-A01"), OpcParse.capabilities(xml))
        assertEquals("switch_cameramode", p.modeCgi)
        assertEquals("newstarttake", p.takeCom)
        assertEquals("newstartmovietake", p.movieStartCom)
        assertEquals(CameraProfile.Zoom.NEWCTRLZOOM, p.zoom)
        assertFalse(p.shutterMode)
        assertTrue(p.canErase)
        assertTrue(p.adminInMaintenance)
    }

    @Test
    fun unknown_body_is_permissive() {
        val p = CameraProfile.resolve(ConnectMode.PRIVATE, CameraInfo(), Capabilities())
        assertEquals(null, p.modeCgi)
        assertEquals("starttake", p.takeCom)
        assertEquals(CameraProfile.Zoom.CTRLZOOM, p.zoom)
        assertTrue(p.canProps)
        assertEquals("0640x0480", p.liveviewSize)
        assertEquals("OPC camera", p.model)
    }
}
