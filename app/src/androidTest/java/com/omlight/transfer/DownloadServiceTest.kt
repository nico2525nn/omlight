package com.omlight.transfer

import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The real foreground service on a device, over an engine with a fake
 * camera: starts, survives a pause, stops itself, never drops work.
 */
@RunWith(AndroidJUnit4::class)
class DownloadServiceTest {

    // Notifications need POST_NOTIFICATIONS, which Gradle grants on install (-g).
    // Not granted from here: UiAutomation is one per device and may be in use.
    private val ctx: Context = InstrumentationRegistry.getInstrumentation().targetContext

    private class MemoryJournal : TransferJournal {
        val done = LinkedHashMap<String, DlItem>()
        @Synchronized override fun isDone(item: DlItem) = item.key in done
        @Synchronized override fun markDone(item: DlItem) { done[item.key] = item }
        @Synchronized override fun history() = done.values.toList()
        @Synchronized override fun forget(items: Collection<DlItem>) { items.forEach { done.remove(it.key) } }
        @Synchronized override fun clearHistory() = done.clear()
        override fun saveQueue(items: List<DlItem>) = Unit
        override fun loadQueue(): List<DlItem> = emptyList()
    }

    private object OneCamera : TransferCameras<String> {
        override val current = "cam"
        override suspend fun awaitReconnect() = current
        override fun isShooting(cam: String) = false
        override fun report(cam: String, error: Throwable) = Unit
        override suspend fun keepAlive(cam: String) = Unit
    }

    /** Completed = fetches finish at once; otherwise they hang here. */
    private var gate = CompletableDeferred<Unit>()
    private val fetches = AtomicInteger()
    private lateinit var appEngine: TransferEngine<*>

    @Before
    fun setUp() {
        appEngine = Transfers.swap(
            TransferEngine(MemoryJournal(), OneCamera, { _, item, onSaved, onProgress ->
                fetches.incrementAndGet()
                onProgress(1, item.sizeBytes)
                gate.await()
                onSaved()
            }),
        )
    }

    @After
    fun tearDown() {
        Transfers.discard()
        await("service gone") { !running() }
        Transfers.swap(appEngine)
    }

    private fun item(n: Int) = DlItem("/DCIM/100OLYMP/T$n.JPG", 100)

    @Suppress("DEPRECATION") // still answers for the app's own services
    private fun running() = ctx.getSystemService(ActivityManager::class.java)
        .getRunningServices(100).any { it.service.className == DownloadService::class.java.name }

    private fun notice(): String? = ctx.getSystemService(NotificationManager::class.java).activeNotifications
        .firstOrNull { it.id == DownloadService.NOTIF_ID }
        ?.notification?.extras?.getString(Notification.EXTRA_TITLE)

    /** What the notification buttons send. */
    private fun press(action: String) {
        ctx.startService(Intent(ctx, DownloadService::class.java).setAction(action))
    }

    private fun await(what: String, cond: () -> Boolean) {
        val until = System.currentTimeMillis() + 10_000
        while (!cond()) {
            check(System.currentTimeMillis() < until) { "timed out: $what (${Transfers.state.value})" }
            Thread.sleep(20)
        }
    }

    @Test
    fun savesTheQueueThenStopsItself() {
        gate.complete(Unit)
        Transfers.enqueue(ctx, listOf(item(1), item(2)))
        await("idle") { Transfers.state.value.run { phase == TransferPhase.IDLE && done == 2 } }
        await("service stopped") { !running() }
        await("notification gone") { notice() == null }
    }

    @Test
    fun notificationButtonsPauseResumeAndPark() {
        Transfers.enqueue(ctx, listOf(item(1)))
        await("first fetch") { fetches.get() == 1 }
        await("running notification") { notice() == "保存中 1/1" }

        press(DownloadService.ACTION_PAUSE)
        await("paused notification") { notice() == "一時停止中" }
        assertTrue("a pause keeps the service", running())

        press(DownloadService.ACTION_RESUME)
        await("fetch again") { fetches.get() == 2 }

        press(DownloadService.ACTION_PARK)
        await("service stopped") { !running() }
        assertEquals(TransferPhase.PARKED, Transfers.state.value.phase)
        assertEquals("the file is kept for later", listOf(item(1)), Transfers.state.value.queue)

        gate.complete(Unit)
        Transfers.resume(ctx)
        await("done after resume") { Transfers.state.value.done == 1 }
    }

    @Test
    fun stoppingTheServiceMidTransferParksTheWork() {
        Transfers.enqueue(ctx, listOf(item(1), item(2)))
        await("fetching") { fetches.get() == 1 }
        ctx.stopService(Intent(ctx, DownloadService::class.java))
        await("parked") { Transfers.state.value.phase == TransferPhase.PARKED }
        assertEquals(listOf(item(1), item(2)), Transfers.state.value.queue)
    }

    /** Work added in the instant the worker finishes must not be lost. */
    @Test
    fun workAddedWhileFinishingIsNeverDropped() {
        gate.complete(Unit)
        repeat(40) { n ->
            Transfers.enqueue(ctx, listOf(item(n)))
            // Next round as soon as this file is saved: races stopSelf().
            await("file $n") { Transfers.state.value.run { active == null && queue.isEmpty() } }
        }
        assertEquals(40, fetches.get())
    }

    /** "Later", then straight back: the old worker must not park the resumed queue. */
    @Test
    fun parkThenImmediateResumeKeepsGoing() {
        repeat(20) { n ->
            gate = CompletableDeferred()
            Transfers.enqueue(ctx, listOf(item(n)))
            await("fetching $n") { fetches.get() > n }
            Transfers.park()
            Transfers.resume(ctx)
            gate.complete(Unit)
            await("saved $n") { Transfers.state.value.run { pending == 0 } }
            fetches.set(n + 1)
        }
    }
}
