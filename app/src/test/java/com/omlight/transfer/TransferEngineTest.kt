package com.omlight.transfer

import com.omlight.opc.CameraErrorException
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TransferEngineTest {

    /** Camera handle = its name; null [current] = no camera. */
    private class FakeCameras(var current0: String? = "cam") : TransferCameras<String> {
        val reported = ArrayList<Throwable>()
        val shooting = MutableStateFlow(false)
        override val current: String? get() = current0
        var waitForever = false
        override suspend fun awaitReconnect(): String? = if (waitForever) awaitCancellation() else current0
        override fun shooting(cam: String): Flow<Boolean> = shooting
        override fun report(cam: String, error: Throwable) { reported += error }
        override suspend fun keepAlive(cam: String) = Unit
    }

    private val a = DlItem("/DCIM/100OLYMP/A.JPG", 100)
    private val b = DlItem("/DCIM/100OLYMP/B.JPG", 200)

    private val journal = MemoryTransferJournal()
    private val cameras = FakeCameras()

    /** Per-path behaviour; default saves the file. */
    private val behaviour = HashMap<String, suspend () -> Unit>()

    private fun TestScope.engine() = TransferEngine(
        journal = journal,
        cameras = cameras,
        fetcher = { _, item, onSaved, onProgress ->
            behaviour[item.path]?.invoke()
            onProgress(item.sizeBytes, item.sizeBytes)
            onSaved()
        },
        now = { testScheduler.currentTime },
        io = StandardTestDispatcher(testScheduler),
    )

    @Test
    fun enqueueSkipsSavedAndAlreadyQueued() = runTest {
        journal.markDone(a)
        val e = engine()
        assertTrue(e.enqueue(listOf(a, b, b)))
        assertEquals(listOf(b), e.state.value.queue)
        assertEquals(TransferPhase.RUNNING, e.state.value.phase)
        e.enqueue(listOf(a, b))
        assertEquals("saved and queued files are not added again", listOf(b), e.state.value.queue)
    }

    @Test
    fun drainSavesEverythingAndGoesIdle() = runTest {
        val e = engine()
        e.enqueue(listOf(a, b))
        e.run()
        val s = e.state.value
        assertEquals(2, s.done)
        assertEquals(TransferPhase.IDLE, s.phase)
        assertTrue(journal.isDone(a) && journal.isDone(b))
        assertTrue("queue journal emptied", journal.loadQueue().isEmpty())
    }

    @Test
    fun aNewBatchCountsFromZero() = runTest {
        val e = engine()
        e.enqueue(listOf(a))
        e.run()
        assertEquals(1, e.state.value.done)
        e.enqueue(listOf(a))
        assertEquals("nothing new: keep the result on screen", 1, e.state.value.done)
        e.enqueue(listOf(b))
        assertEquals(0, e.state.value.done)
        assertEquals(1, e.state.value.total)
    }

    @Test
    fun cameraRefusalFailsOnlyThatItem() = runTest {
        behaviour[a.path] = { throw CameraErrorException("get", "1", "") }
        val e = engine()
        e.enqueue(listOf(a, b))
        e.run()
        val s = e.state.value
        assertEquals(listOf(a), s.failed)
        assertEquals(1, s.done)
        assertEquals("failed work left: parked", TransferPhase.PARKED, s.phase)
        assertTrue("failed items stay journaled", a in journal.loadQueue())
    }

    @Test
    fun linkLossParksAndThirdStrikeFailsTheFile() = runTest {
        behaviour[a.path] = { throw IOException("reset") }
        val e = engine()
        e.enqueue(listOf(a, b))
        e.run()
        var s = e.state.value
        assertEquals(TransferPhase.PARKED, s.phase)
        assertEquals(ParkReason.LINK_LOST, s.parkReason)
        assertEquals("requeued in front", listOf(a, b), s.queue)
        assertEquals("1 try + 3 retries reported", 4, cameras.reported.size)

        e.resume(); e.run()
        assertEquals(TransferPhase.PARKED, e.state.value.phase)
        e.resume(); e.run()
        s = e.state.value
        assertEquals("third strike: give up on A, carry on", listOf(a), s.failed)
        assertTrue(journal.isDone(b))
    }

    @Test
    fun noCameraParksWithoutCountingAgainstTheFile() = runTest {
        cameras.current0 = null
        val e = engine()
        e.enqueue(listOf(a))
        repeat(5) {
            e.resume()
            e.run()
        }
        val s = e.state.value
        assertEquals(ParkReason.LINK_LOST, s.parkReason)
        assertTrue("never failed for lack of a camera", s.failed.isEmpty())
        assertEquals(listOf(a), s.queue)
    }

    @Test
    fun longPauseParks() = runTest {
        val e = engine()
        e.enqueue(listOf(a))
        e.pause()
        val worker = launch { e.run() }
        advanceTimeBy(TransferEngine.MAX_PAUSE_MS - 1)
        assertEquals(TransferPhase.PAUSED, e.state.value.phase)
        advanceTimeBy(2)
        runCurrent()
        worker.join()
        assertEquals(TransferPhase.PARKED, e.state.value.phase)
        assertEquals(listOf(a), e.state.value.queue)
    }

    @Test
    fun pauseMidTransferRequeuesAndResumes() = runTest {
        val gate = CompletableDeferred<Unit>()
        behaviour[a.path] = { gate.await() }
        val e = engine()
        e.enqueue(listOf(a))
        val worker = launch { e.run() }
        runCurrent()
        assertEquals(a, e.state.value.active)
        e.pause()
        runCurrent()
        assertEquals(listOf(a), e.state.value.queue)
        assertEquals(TransferPhase.PAUSED, e.state.value.phase)
        assertFalse(journal.isDone(a))
        gate.complete(Unit)
        e.unpause()
        worker.join()
        assertTrue(journal.isDone(a))
    }

    @Test
    fun pausingDuringTheLastWriteLeavesNothingToPause() = runTest {
        behaviour[a.path] = { withContext(NonCancellable) { delay(1_000); journal.markDone(a) } }
        val e = engine()
        e.enqueue(listOf(a))
        val worker = launch { e.run() }
        runCurrent()
        e.pause()
        worker.join()
        assertEquals("not stuck in a pause with 0 files", 1_000, testScheduler.currentTime)
        assertEquals(TransferPhase.IDLE, e.state.value.phase)
        assertEquals(1, e.state.value.done)
    }

    @Test
    fun fullStorageParksAtOnceAndSaysWhy() = runTest {
        behaviour[a.path] = { throw LocalSaveException(a.name, IOException("ENOSPC"), storageFull = true) }
        val e = engine()
        e.enqueue(listOf(a, b))
        e.run()
        var s = e.state.value
        assertEquals(ParkReason.STORAGE_FULL, s.parkReason)
        assertEquals("nothing is lost or marked failed", listOf(a, b), s.queue)
        assertTrue("the camera link is not to blame", cameras.reported.isEmpty())
        behaviour.clear()
        e.resume()
        e.run()
        s = e.state.value
        assertEquals(2, s.done)
    }

    @Test
    fun shootingShowsAsWaitingUntilBytesFlowAgain() = runTest {
        val gate = CompletableDeferred<Unit>()
        behaviour[a.path] = { gate.await() }
        behaviour[b.path] = { delay(1_000) }
        val e = engine()
        e.enqueue(listOf(a, b))
        val worker = launch { e.run() }
        runCurrent()
        assertEquals(TransferPhase.RUNNING, e.state.value.phase)
        cameras.shooting.value = true
        runCurrent()
        assertEquals(TransferPhase.WAITING, e.state.value.phase)
        cameras.shooting.value = false
        gate.complete(Unit)
        runCurrent()
        assertEquals(TransferPhase.RUNNING, e.state.value.phase)
        worker.join()
    }

    @Test
    fun discardDuringATransferIsNotOverwritten() = runTest {
        val gate = CompletableDeferred<Unit>()
        behaviour[a.path] = { gate.await() }
        val e = engine()
        e.enqueue(listOf(a, b))
        val worker = launch { e.run() }
        runCurrent()
        e.discard()
        gate.complete(Unit)
        worker.join()
        val s = e.state.value
        assertTrue(s.queue.isEmpty() && s.active == null && s.failed.isEmpty())
        assertTrue(journal.loadQueue().isEmpty())
    }

    @Test
    fun parkInterruptsTheWaitForACamera() = runTest {
        cameras.waitForever = true
        cameras.current0 = null
        val e = engine()
        e.enqueue(listOf(a))
        val worker = launch { e.run() }
        runCurrent()
        assertEquals(TransferPhase.WAITING, e.state.value.phase)
        e.park()
        worker.join()
        assertEquals(TransferPhase.PARKED, e.state.value.phase)
        assertEquals(ParkReason.USER, e.state.value.parkReason)
        assertEquals(listOf(a), e.state.value.queue)
    }

    @Test
    fun aFileSavedWhileParkingStillCounts() = runTest {
        // Publishing can't be cancelled: it finishes although we parked.
        behaviour[a.path] = { withContext(NonCancellable) { delay(1_000); journal.markDone(a) } }
        val e = engine()
        e.enqueue(listOf(a))
        val worker = launch { e.run() }
        runCurrent()
        e.park()
        worker.join()
        val s = e.state.value
        assertEquals(1, s.done)
        assertEquals("nothing left to park", TransferPhase.IDLE, s.phase)
    }

    /** The camera went away, the user gave up; the stuck read only fails afterwards. */
    @Test
    fun aLateLinkErrorCannotReviveADiscardedQueue() = runTest {
        behaviour[a.path] = {
            withContext(NonCancellable) { delay(15_000) } // a blocked socket read ignores cancellation
            throw IOException("timeout")
        }
        val e = engine()
        e.enqueue(listOf(a))
        val worker = launch { e.run() }
        runCurrent()
        e.park()
        e.discard()
        worker.join()
        assertEquals(TransferPhase.IDLE, e.state.value.phase)
        assertFalse(e.state.value.hasSomething)
    }

    @Test
    fun aDiscardFollowedByNewWorkOnlyRunsTheNewWork() = runTest {
        val gate = CompletableDeferred<Unit>()
        behaviour[a.path] = { gate.await() }
        val e = engine()
        e.enqueue(listOf(a))
        val worker = launch { do e.run() while (e.hasRunnableWork) }
        runCurrent()
        e.discard()
        e.enqueue(listOf(b))
        worker.join() // the old fetch is dropped although the phase never left RUNNING
        assertEquals(1, e.state.value.done)
        assertTrue(journal.isDone(b))
        assertFalse(journal.isDone(a))
    }

    @Test
    fun withoutWorkThereIsNothingToPauseOrPark() = runTest {
        val e = engine()
        e.pause()
        assertEquals(TransferPhase.IDLE, e.state.value.phase)
        e.park()
        assertEquals(TransferPhase.IDLE, e.state.value.phase)
        assertFalse(e.resume())
        assertEquals(TransferPhase.IDLE, e.state.value.phase)
    }

    @Test
    fun workAddedWhileOthersFailedStaysRunnable() = runTest {
        behaviour[a.path] = { throw CameraErrorException("get", "1", "") }
        val e = engine()
        e.enqueue(listOf(a))
        e.run()
        assertTrue(e.enqueue(listOf(b)))
        assertTrue(e.hasRunnableWork)
        e.run()
        assertTrue(journal.isDone(b))
        assertEquals(listOf(a), e.state.value.failed)
    }

    @Test
    fun workerDeathRequeuesAndParks() = runTest {
        val gate = CompletableDeferred<Unit>()
        behaviour[a.path] = { gate.await() }
        val e = engine()
        e.enqueue(listOf(a))
        val worker = launch { e.run() }
        runCurrent()
        worker.cancel()
        e.onWorkerStopped()
        val s = e.state.value
        assertEquals(listOf(a), s.queue)
        assertEquals(TransferPhase.PARKED, s.phase)
    }

    @Test
    fun restoreParksLeftoversThatAreNotSaved() = runTest {
        journal.saveQueue(listOf(a, b))
        journal.markDone(a)
        val e = engine()
        e.restore()
        assertEquals(listOf(b), e.state.value.queue)
        assertEquals(TransferPhase.PARKED, e.state.value.phase)
    }

    @Test
    fun savedPathsForgetsFilesDeletedOnThePhone() = runTest {
        journal.markDone(a)
        journal.markDone(b)
        val e = engine()
        assertEquals(setOf(b.path), e.savedPaths { setOf(b.path) })
        assertFalse("A can be saved again", journal.isDone(a))
    }
}
