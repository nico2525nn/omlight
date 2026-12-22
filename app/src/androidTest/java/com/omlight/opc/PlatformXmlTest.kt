package com.omlight.opc

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** The strictness rules against Android's own XML parser (JVM tests use kxml2). */
@RunWith(AndroidJUnit4::class)
class PlatformXmlTest {

    private fun malformed(block: () -> Unit) =
        assertTrue(runCatching(block).exceptionOrNull() is MalformedReplyException)

    @Test
    fun wellFormedRepliesParse() {
        assertEquals("private", OpcParse.xmlFlat("<?xml version=\"1.0\"?>\n<connectmode>private</connectmode>\n")["connectmode"])
        assertEquals("E-M5MarkII", OpcParse.camInfo("<?xml version=\"1.0\"?>\n<caminfo>\n<model>E-M5MarkII</model>\n</caminfo>\n").model)
        OpcParse.checkOk("x", "")
        OpcParse.checkOk("x", "<?xml version=\"1.0\"?><response><take>ok</take></response>")
    }

    @Test
    fun brokenRepliesAreNotTakenForAnswers() {
        malformed { OpcParse.xmlFlat("<response><result>ok</response>") }
        malformed { OpcParse.xmlFlat("<response><result>ok</result>") }
        malformed { OpcParse.capabilities("<oishare><cgi name=\"get_imglist\"><http_method type=\"get\">") }
        malformed { OpcParse.camInfo("<caminfo><model>E-X</model>") }
        malformed { OpcParse.checkOk("x", "<response><take>ok") }
    }

    @Test
    fun aSloppyCaminfoStillCounts() {
        assertEquals("E-X", OpcParse.camInfo("<caminfo><model>E-X</model><n>A & B</n></caminfo>").model)
    }
}
