package com.omlight.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WifiQrTest {

    @Test
    fun parsesStandardPayload() {
        val c = WifiQr.parse("WIFI:T:WPA;S:OLYMPUS-E-M5-II;P:secret123;;")
        assertEquals("OLYMPUS-E-M5-II", c!!.ssid)
        assertEquals("secret123", c.pass)
        assertFalse(c.hidden)
    }

    @Test
    fun unescapesSpecials() {
        val c = WifiQr.parse("""WIFI:S:AB\;CD;P:X\:Y;;""")
        assertEquals("AB;CD", c!!.ssid)
        assertEquals("X:Y", c.pass)
    }

    @Test
    fun rejectsNonWifi() {
        assertNull(WifiQr.parse("https://example.com"))
        assertNull(WifiQr.parse(""))
        assertNull(WifiQr.parse("WIFI:T:WPA;;"))
    }

    @Test
    fun detectsCameraSsids() {
        assertTrue(WifiQr.looksLikeCamera("OLYMPUS-ABCD"))
        assertTrue(WifiQr.looksLikeCamera("OM-1-1234"))
        assertTrue(WifiQr.looksLikeCamera("E-M5MarkII"))
        assertFalse(WifiQr.looksLikeCamera("HomeWiFi"))
    }

    private fun enc(s: String) = WifiQr.decode(s) // self-inverse table

    @Test
    fun tableIsSelfInverse() {
        val sample = "OM-1_ABCxyz 059,"
        // '_' is outside the table and is dropped, like the stock app.
        assertEquals("OM-1ABCxyz 059,", WifiQr.decode(WifiQr.decode(sample)))
    }

    @Test
    fun parsesOis1() {
        val c = WifiQr.parse("OIS1,${enc("E-M5MarkII-P-123")},${enc("abcd1234")}")!!
        assertEquals("E-M5MarkII-P-123", c.ssid)
        assertEquals("abcd1234", c.pass)
        assertFalse(c.wpa3)
    }

    @Test
    fun parsesOis3WithWpa3AndBle() {
        val c = WifiQr.parse("OIS3,${enc("3")},${enc("2")},${enc("OM-1-P-9")},${enc("pass5678")},${enc("OM-1")},${enc("012345")}")!!
        assertEquals("OM-1-P-9", c.ssid)
        assertEquals("pass5678", c.pass)
        assertTrue(c.wpa3)
        assertEquals("OM-1", c.bleName)
        assertEquals("012345", c.blePass)
    }
}
