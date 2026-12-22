package com.omlight.transfer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TransferNoticeTest {

    private val a = DlItem("/DCIM/100OLYMP/A.JPG", 100)
    private val running = TransferState(
        phase = TransferPhase.RUNNING, active = a, queue = listOf(a.copy(path = "/B.JPG")),
        done = 1, activeBytes = 25, activeTotal = 100, speedBps = 2048,
    )

    @Test
    fun runningShowsPositionNameSpeedAndProgress() {
        val n = TransferNotice.of(running)
        assertEquals("保存中 2/3", n.title)
        assertEquals("A.JPG ・ 2 KB/s", n.text)
        assertEquals(0.25f, n.progress!!, 0.001f)
        assertFalse(n.paused)
    }

    @Test
    fun pausedOffersResumeAndDropsTheSpeed() {
        val n = TransferNotice.of(running.copy(phase = TransferPhase.PAUSED))
        assertEquals("一時停止中", n.title)
        assertEquals("A.JPG", n.text)
        assertTrue(n.paused)
    }

    @Test
    fun waitingAndUnknownSize() {
        val n = TransferNotice.of(running.copy(phase = TransferPhase.WAITING, activeTotal = 0))
        assertEquals("カメラを待っています", n.title)
        assertNull("indeterminate", n.progress)
    }

    @Test
    fun theLastFileNeverCountsPastTheTotal() {
        assertEquals("保存中 1/1", TransferNotice.of(TransferState(phase = TransferPhase.RUNNING, done = 1)).title)
    }
}
