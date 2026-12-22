package com.omlight.transfer

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Runs on a device: real SQLite + SharedPreferences, under test-only names. */
@RunWith(AndroidJUnit4::class)
class SqliteTransferJournalTest {

    private val ctx: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val db = "journal_test.db"
    private val qp = "journal_test_queue"
    private val hp = "journal_test_history"
    private val open = ArrayList<SqliteTransferJournal>()

    private val a = DlItem("/DCIM/100OLYMP/P1.JPG", 100, 7)
    private val b = DlItem("/DCIM/100OLYMP/P2.ORF", 200, 8)

    private fun journal() = SqliteTransferJournal(ctx, db, qp, hp).also { open += it }

    @After
    fun cleanUp() {
        open.forEach { it.close() }
        ctx.deleteDatabase(db)
        ctx.deleteSharedPreferences(qp)
        ctx.deleteSharedPreferences(hp)
    }

    @Test
    fun historyAndQueueSurviveReopen() {
        journal().apply {
            markDone(a)
            saveQueue(listOf(b))
        }
        val j = journal()
        assertTrue(j.isDone(a))
        assertFalse(j.isDone(b))
        assertEquals(listOf(a), j.history())
        assertEquals(listOf(b), j.loadQueue())
    }

    @Test
    fun aNewerFileAtTheSamePathReplacesTheOld() {
        val j = journal()
        j.markDone(a)
        val replaced = a.copy(sizeBytes = 999)
        j.markDone(replaced)
        assertFalse("old size no longer counts as saved", j.isDone(a))
        assertTrue(j.isDone(replaced))
        assertEquals(1, j.history().size)
    }

    @Test
    fun forgetAndClear() {
        val j = journal()
        j.markDone(a)
        j.markDone(b)
        j.forget(listOf(a))
        assertFalse(j.isDone(a))
        assertTrue(j.isDone(b))
        j.clearHistory()
        assertFalse(j.isDone(b))
        assertTrue(journal().history().isEmpty())
    }

    @Test
    fun importsV10JsonOnceAndRemovesIt() {
        val now = System.currentTimeMillis()
        ctx.getSharedPreferences(hp, Context.MODE_PRIVATE).edit()
            .putString("done_v1", """[{"p":"${a.path}","s":100,"t":7,"saved":$now},{"broken":true}]""").commit()
        ctx.getSharedPreferences(qp, Context.MODE_PRIVATE).edit()
            .putString("queue_v2", """[{"p":"${b.path}","s":200,"t":8}]""").commit()

        val j = journal()
        assertTrue("history imported (bad entry skipped)", j.isDone(a))
        assertEquals(listOf(b), j.loadQueue())
        assertFalse(ctx.getSharedPreferences(hp, Context.MODE_PRIVATE).contains("done_v1"))
        assertFalse(ctx.getSharedPreferences(qp, Context.MODE_PRIVATE).contains("queue_v2"))

        // The prefs came back (their removal had failed): discarded work must not.
        j.saveQueue(emptyList())
        ctx.getSharedPreferences(qp, Context.MODE_PRIVATE).edit()
            .putString("queue_v2", """[{"p":"${b.path}","s":200,"t":8}]""").commit()
        val again = journal()
        assertTrue(again.isDone(a))
        assertTrue(again.loadQueue().isEmpty())
        assertFalse(ctx.getSharedPreferences(qp, Context.MODE_PRIVATE).contains("queue_v2"))
    }

    @Test
    fun unreadableLegacyDocumentIsKeptAside() {
        ctx.getSharedPreferences(hp, Context.MODE_PRIVATE).edit().putString("done_v1", "{not json").commit()
        val j = journal()
        assertTrue(j.history().isEmpty())
        assertEquals("{not json", ctx.getSharedPreferences(hp, Context.MODE_PRIVATE).getString("done_v1_corrupt", null))
    }

    @Test
    fun queueStepsAreStoredIncrementally() {
        val items = (1..5).map { a.copy(path = "/Q$it.JPG") }
        val j = journal()
        // finish one, fail one (moves to the end), add one, insert in the middle, empty
        val steps = listOf(
            items, items.drop(1), items.drop(2) + items[1], items.drop(2) + items[1] + a,
            listOf(items[2], b, items[3]), emptyList(), listOf(b),
        )
        for (step in steps) {
            j.saveQueue(step)
            assertEquals(step, journal().loadQueue()) // what a new process would find
        }
    }

    /** Storage full: nothing throws, memory stays right, and it recovers once there is room. */
    @Test
    fun aFullDiskNeverThrows() {
        val j = journal()
        j.saveQueue(listOf(b))
        j.db.setMaximumSize(j.db.pageSize) // no page may be added any more
        val many = (1..2_000).map { a.copy(path = "/DCIM/100OLYMP/FULL$it.JPG") }
        j.saveQueue(many)
        many.forEach(j::markDone)
        assertTrue("known as saved although the rows didn't fit", many.all(j::isDone))
        assertEquals("and listed as saved, so the grid agrees", many.size, j.history().size)
        assertTrue("the disk really was full", journal().history().size < many.size)

        j.db.setMaximumSize(1L shl 30)
        j.saveQueue(many)
        assertEquals(many, j.loadQueue())
        assertEquals("the missing rows were caught up", many, journal().history())
    }

    /** Android closes and deletes a damaged database while we use it. */
    @Test
    fun aDatabaseGoneMidwayNeverThrows() {
        val j = journal()
        j.saveQueue(listOf(b))
        j.db.close()
        j.markDone(a)
        j.saveQueue(listOf(a, b))
        assertTrue(j.isDone(a))
        assertEquals(listOf(a), j.history())
        j.loadQueue()
        j.forget(listOf(a))
        j.clearHistory()
        assertFalse(j.isDone(a))
    }

    @Test
    fun aDamagedDatabaseFileIsReplaced() {
        journal().close()
        open.clear()
        ctx.getDatabasePath(db).writeBytes(ByteArray(8192) { 0x55 })
        val j = SqliteTransferJournal.open(ctx, db)
        j.markDone(a)
        assertTrue(j.isDone(a))
        if (j is SqliteTransferJournal) open += j
        assertTrue("persisting again", journal().isDone(a))
    }

    @Test
    fun expiredHistoryIsPrunedOnOpen() {
        val old = System.currentTimeMillis() - 91L * 24 * 3600 * 1000
        ctx.getSharedPreferences(hp, Context.MODE_PRIVATE).edit()
            .putString("done_v1", """[{"p":"${a.path}","s":100,"t":7,"saved":$old}]""").commit()
        assertFalse(journal().isDone(a))
    }
}
