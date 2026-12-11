package com.omlight.opc

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ModeGateTest {

    @Test
    fun sameModeHoldersShareWithoutSwitching() = runTest {
        val switches = ArrayList<CamMode>()
        val gate = ModeGate { switches += it }
        val hold = CompletableDeferred<Unit>()
        val a = launch { gate.with(CamMode.PLAY) { hold.await() } }
        yield()
        gate.with(CamMode.PLAY) { }
        hold.complete(Unit)
        a.join()
        assertEquals(listOf(CamMode.PLAY), switches)
    }

    @Test
    fun otherModeWaitsForHolders() = runTest {
        val switches = ArrayList<CamMode>()
        val gate = ModeGate { switches += it }
        val release = CompletableDeferred<Unit>()
        val live = launch { gate.with(CamMode.REC) { release.await() } }
        yield()
        var played = false
        val play = async { gate.with(CamMode.PLAY) { played = true } }
        yield()
        assertFalse("PLAY must wait for the REC holder", played)
        // A shot during liveview joins REC immediately.
        gate.with(CamMode.REC) { }
        assertEquals(listOf(CamMode.REC), switches)
        release.complete(Unit)
        play.await()
        live.join()
        assertTrue(played)
        assertEquals(listOf(CamMode.REC, CamMode.PLAY), switches)
    }

    @Test
    fun failedSwitchKeepsGateUsable() = runTest {
        var fail = true
        val gate = ModeGate { if (fail) throw HttpStatusException("switch", 520) }
        val r = runCatching { gate.with(CamMode.REC) { } }
        assertTrue(r.isFailure)
        fail = false
        gate.with(CamMode.REC) { }
        assertEquals(CamMode.REC, gate.mode.value)
    }
}
