package com.omlight.ui.shoot

import com.omlight.opc.CameraErrorException
import com.omlight.opc.HttpStatusException
import com.omlight.opc.TakeFailedException
import com.omlight.opc.ZoomDir
import com.omlight.ui.common.CameraActions
import java.io.IOException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ShootControllersTest {

    private val cam = FakeShootingCamera()
    private val messages = ArrayList<String>()
    private val reported = ArrayList<Throwable>()
    private var libraryChanges = 0

    private inner class Rig(scope: TestScope) {
        val actions = CameraActions<FakeShootingCamera>(scope.backgroundScope, { _, e -> reported += e }, { messages += it })
        val live = LiveviewController<FakeShootingCamera>(scope.backgroundScope) { _, e -> reported += e }
        val stills = StillShooter(actions, live, { live.start(cam) }, { libraryChanges++ })
        val controls = CameraControls(actions) { libraryChanges++ }
    }

    private fun TestScope.pass(ms: Long = 5_000) {
        advanceTimeBy(ms)
        runCurrent()
    }

    // -- liveview --------------------------------------------------------------

    @Test
    fun restartWaitsForTheOldStreamsStop() = runTest {
        val r = Rig(this)
        r.live.start(cam)
        pass()
        r.live.stop()
        r.live.start(cam)
        pass()
        assertEquals(listOf("live+", "live-", "live+"), cam.log)
        assertTrue("the old stream's cleanup must not hide the new one", r.live.on)
        assertNotNull(r.live.frame)
    }

    @Test
    fun rapidTabFlippingNeverStopsTheNewStream() = runTest {
        val r = Rig(this)
        r.live.start(cam)
        pass()
        repeat(3) {
            r.live.stop()
            r.live.start(cam)
            pass(50) // the first stream's cleanup takes 500 ms
        }
        pass()
        assertEquals(listOf("live+", "live-", "live+"), cam.log)
        assertTrue(r.live.on)
        assertNotNull(r.live.frame)
    }

    @Test
    fun startWhileStreamingIsANoOp() = runTest {
        val r = Rig(this)
        r.live.start(cam)
        r.live.start(cam)
        pass()
        assertEquals(listOf("live+"), cam.log)
    }

    @Test
    fun aDeadStreamCanBeRetried() = runTest {
        val r = Rig(this)
        cam.failNext("live+", IOException("stalled"))
        r.live.start(cam)
        pass()
        assertTrue(r.live.failed && !r.live.on)
        assertEquals(1, reported.size)
        r.live.start(cam)
        pass()
        assertTrue(r.live.on && !r.live.failed)
    }

    // -- stills ----------------------------------------------------------------

    @Test
    fun aShotShowsItsPreviewAndMapsTheTap() = runTest {
        val r = Rig(this)
        r.stills.shoot(cam, 1f to 0.5f)
        r.stills.shoot(cam) // double tap: ignored while busy
        pass()
        assertEquals(listOf("take(639, 239)", "last"), cam.log)
        assertArrayEquals(byteArrayOf(7), r.stills.lastShot)
        assertEquals(1, libraryChanges)
        assertFalse(r.stills.busy)
    }

    @Test
    fun aTakeRefusedInLiveviewIsRetriedWithLiveviewPaused() = runTest {
        val r = Rig(this)
        r.live.start(cam)
        pass()
        cam.failNext("take", HttpStatusException("exec_takemotion.cgi", 520))
        r.stills.shoot(cam)
        pass()
        assertEquals(listOf("live+", "take", "live-", "take", "last", "live+"), cam.log)
        assertTrue(messages.isEmpty())
    }

    @Test
    fun aBusyCameraKeepsLiveviewAndSaysSo() = runTest {
        val r = Rig(this)
        r.live.start(cam)
        pass()
        cam.failNext("take", HttpStatusException("exec_takemotion.cgi", 503))
        r.stills.shoot(cam)
        pass()
        assertTrue(r.live.on)
        assertEquals(listOf("カメラが書き込み中です"), messages)
        assertFalse(r.stills.busy)
    }

    @Test
    fun intervalCountsDownAndCanBeStopped() = runTest {
        val r = Rig(this)
        r.stills.startInterval(cam, 3, 10)
        pass(1_000)
        assertEquals(3, r.stills.intervalLeft)
        r.stills.shoot(cam) // no manual shot in between
        pass(10_000)
        assertEquals(2, r.stills.intervalLeft)
        r.stills.stopInterval()
        pass(60_000)
        assertEquals(0, r.stills.intervalLeft)
        assertEquals(listOf("take", "take"), cam.log)
        assertTrue("stopping is not a failure", messages.isEmpty())
        r.stills.startInterval(cam, 1, 10)
        pass()
        assertEquals(listOf("インターバル撮影が終わりました (1 枚)"), messages)
    }

    @Test
    fun aFailedShotEndsTheInterval() = runTest {
        val r = Rig(this)
        cam.failNext("take", TakeFailedException(focusFailed = true))
        r.stills.startInterval(cam, 5, 1)
        pass(60_000)
        assertEquals(listOf("take"), cam.log)
        assertEquals(listOf("インターバル撮影を中断しました: ピントが合いませんでした"), messages)
        assertEquals(0, r.stills.intervalLeft)
    }

    // -- controls --------------------------------------------------------------

    @Test
    fun aQuickZoomTapAlwaysEndsWithStop() = runTest {
        val r = Rig(this)
        r.controls.zoom(cam, ZoomDir.TELE, start = true)
        r.controls.zoom(cam, ZoomDir.TELE, start = false)
        pass()
        assertEquals(listOf("zoomtrue", "zoomfalse"), cam.log)
    }

    @Test
    fun zoomBlamesTheLensOnlyForARefusal() = runTest {
        val r = Rig(this)
        cam.failNext("zoom", IOException("reset"))
        r.controls.zoom(cam, ZoomDir.WIDE, start = true)
        pass()
        assertTrue(messages.isEmpty())
        cam.failNext("zoom", CameraErrorException("exec_takemisc", "1", ""))
        r.controls.zoom(cam, ZoomDir.WIDE, start = true)
        pass()
        assertEquals(listOf("このレンズはズーム操作に対応していません"), messages)
        assertEquals("both are logged", 2, reported.size)
    }

    @Test
    fun afLockTogglesAndClearsOnFailure() = runTest {
        val r = Rig(this)
        r.controls.toggleAfLock(cam, 0f, 0f)
        pass()
        assertEquals(0f to 0f, r.controls.afPoint)
        r.controls.toggleAfLock(cam, 0.5f, 0.5f)
        pass()
        assertNull(r.controls.afPoint)
        cam.failNext("af", TakeFailedException(focusFailed = true))
        r.controls.toggleAfLock(cam, 0f, 0f)
        pass()
        assertNull(r.controls.afPoint)
        assertEquals(listOf("ピントが合いませんでした"), messages)
    }

    @Test
    fun stateFollowsTheCameraNotTheButton() = runTest {
        val r = Rig(this)
        cam.failNext("movie", HttpStatusException("exec_takemotion.cgi", 520))
        r.controls.toggleMovie(cam)
        cam.failNext("set", HttpStatusException("set_camprop.cgi", 520))
        r.controls.loadProps(cam)
        r.controls.setProp(cam, "wbvalue", "18")
        pass()
        assertFalse(r.controls.recording)
        assertEquals("0", r.controls.props.single().value)
        r.controls.setProp(cam, "wbvalue", "18")
        r.controls.toggleSelfTimer(cam)
        pass()
        assertEquals("18", r.controls.props.single().value)
        r.controls.reset(newBody = false)
        assertTrue("a reconnect keeps the body's own setting", r.controls.selfTimer)
        r.controls.reset(newBody = true)
        assertFalse(r.controls.selfTimer)
    }
}
