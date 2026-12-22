package com.omlight.opc

import kotlinx.coroutines.CancellationException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DiagTest {

    private val seen = ArrayList<String>()

    init {
        Diag.sink = { _, msg, _ -> seen += msg }
    }

    @After
    fun reset() {
        Diag.sink = { _, _, _ -> }
    }

    @Test
    fun tolerateReportsAndFallsBack() {
        val r = tolerate("probe") { throw IllegalStateException("boom") }
        assertNull(r)
        assertEquals(listOf("probe failed"), seen)
    }

    @Test(expected = CancellationException::class)
    fun tolerateNeverSwallowsCancellation() {
        tolerate("probe") { throw CancellationException("cancelled") }
    }
}
