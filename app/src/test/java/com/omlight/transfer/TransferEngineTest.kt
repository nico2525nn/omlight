package com.omlight.transfer

import com.omlight.opc.CameraErrorException
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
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

    private class MemoryJournal : TransferJournal {
        val done = LinkedHashMap<String, DlItem>()
        var queue: List<DlItem> = emptyList()
        override fun isDone(item: DlItem) = item.key in done
        override fun markDone(item: DlItem) { done[item.key] = item }
        override fun history() = done.values.toList()
        override fun forget(items: Collection<DlItem>) { items.forEach { done.remove(it.key) } }
        override fun clearHistory() = done.clear()
        override fun saveQueue(items: List<DlItem>) { queue = items }
        override fun loadQueue() = queue
    }

    /** Camera handle = its name; null [current] = no camera. */
    private class FakeCameras(var current0: String? = "cam") : TransferCameras<String> {
        val reported = ArrayList<Throwable>()
        var shooting = false
        override val current: String? get() = current0
        var waitForever = false
        override suspend fun awaitReconnect(): String? = if (waitForever) awaitCancellation() else current0
        override fun isShooting(cam: String) = shooting
        override fun report(cam: String, error: Throwable) { reported += error }
        override suspend fun keepAlive(cam: String) = Unit
    }

    private val a = DlItem("/DCIM/100OLYMP/A.JPG", 100)
    private val b = DlItem("/DCIM/100OLYMP/B.JPG", 200)

    private val journal = MemoryJournal()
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
        assertTrue("queue journal emptied", journal.queue.isEmpty())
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
        assertTrue("failed items stay journaled", a in journal.queue)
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
    fun pauseMidTransferRequeuesTheItem() = runTest {
        val gate = CompletableDeferred<Unit>()
        behaviour[a.path] = { gate.await() }
        val e = engine()
        e.enqueue(listOf(a))
        val worker = launch { e.run() }
        runCurrent()
        assertEquals(a, e.state.value.active)
        e.park()
        runCurrent()
        worker.join()
        assertEquals(listOf(a), e.state.value.queue)
        assertFalse(journal.isDone(a))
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
        assertTrue(journal.queue.isEmpty())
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
        journal.queue = listOf(a, b)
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
