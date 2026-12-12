package com.omlight.transfer

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ParkStrikesTest {

    @Test
    fun givesUpOnTheThirdConsecutiveStrikeThenResets() {
        val s = ParkStrikes(3)
        assertFalse(s.strike("a"))
        assertFalse(s.strike("a"))
        assertTrue(s.strike("a"))
        assertFalse("counter restarts after giving up", s.strike("a"))
    }

    @Test
    fun clearAndClearAllForgetCounts() {
        val s = ParkStrikes(2)
        assertFalse(s.strike("a"))
        s.clear("a")
        assertFalse(s.strike("a"))
        assertFalse(s.strike("b"))
        s.clearAll()
        assertFalse(s.strike("a"))
        assertFalse(s.strike("b"))
    }
}
