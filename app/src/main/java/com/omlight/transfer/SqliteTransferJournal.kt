package com.omlight.transfer

import android.content.ContentValues
import android.content.Context
import android.content.SharedPreferences
import android.database.SQLException
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import androidx.annotation.VisibleForTesting
import androidx.core.content.edit
import androidx.core.database.sqlite.transaction
import com.omlight.opc.Diag
import com.omlight.opc.tolerate
import org.json.JSONArray
import org.json.JSONObject

/**
 * [TransferJournal] in SQLite (`transfer.db`): a saved file is one row
 * insert, and the queue drops rows at the head and appends at the tail,
 * so a step costs the same however long the lists are. History is bounded
 * to the newest [MAX_HISTORY] rows and [KEEP_DAYS] days (pruned on open).
 * The saved keys are mirrored in memory for [isDone].
 *
 * A failed write (storage full) is reported and the session goes on from
 * memory; the next queue write starts over from a clean table.
 *
 * v1.0.x kept both lists as JSON in SharedPreferences; they are imported
 * once and removed.
 */
class SqliteTransferJournal(
    context: Context,
    dbName: String = DB_NAME,
    /** Legacy SharedPreferences files (queue, history); tests point these elsewhere. */
    private val legacyQueuePrefs: String = "transfer",
    private val legacyHistoryPrefs: String = "transfer_history",
) : TransferJournal {

    private val ctx = context.applicationContext

    @VisibleForTesting
    internal val db: SQLiteDatabase = Helper(ctx, dbName).writableDatabase
    private val doneKeys = HashSet<String>()

    /** What the queue table holds; null = unknown (a write failed). */
    private var savedQueue: List<DlItem>? = null
    private var headPos = 0L

    init {
        importLegacy()
        write("prune history") { prune() }
        db.rawQuery("SELECT path, size FROM history", null).use { c ->
            while (c.moveToNext()) doneKeys += key(c.getString(0), c.getLong(1))
        }
    }

    @Synchronized
    override fun isDone(item: DlItem): Boolean = item.sizeBytes > 0 && item.key in doneKeys

    @Synchronized
    override fun markDone(item: DlItem) {
        // Memory first: the file is on the phone whether or not the row fits.
        // One entry per camera path: a newer file at the same path replaces it.
        doneKeys.removeAll { it.substringBeforeLast('|') == item.path }
        doneKeys += item.key
        write("mark ${item.name} saved") { insertHistory(item, System.currentTimeMillis()) }
    }

    @Synchronized
    override fun history(): List<DlItem> = rows("SELECT path, size, taken FROM history ORDER BY saved_at")

    @Synchronized
    override fun forget(items: Collection<DlItem>) {
        if (items.isEmpty()) return
        items.forEach { doneKeys -= it.key }
        write("forget saved files") {
            for (i in items) db.delete(T_HISTORY, "path = ? AND size = ?", arrayOf(i.path, i.sizeBytes.toString()))
        }
    }

    @Synchronized
    override fun clearHistory() {
        doneKeys.clear()
        write("clear history") { db.delete(T_HISTORY, null, null) }
    }

    @Synchronized
    override fun saveQueue(items: List<DlItem>) {
        val old = savedQueue
        if (items == old) return
        savedQueue = null
        val ok = write("save queue") {
            val dropped = if (old == null) -1 else droppedHead(old, items)
            if (dropped < 0) {
                db.delete(T_QUEUE, null, null)
                headPos = 0
                append(items, 0)
            } else {
                headPos += dropped
                if (dropped > 0) db.delete(T_QUEUE, "pos < ?", arrayOf(headPos.toString()))
                val kept = old!!.size - dropped
                append(items.subList(kept, items.size), headPos + kept)
            }
        }
        if (ok) savedQueue = items
    }

    @Synchronized
    override fun loadQueue(): List<DlItem> = rows("SELECT path, size, taken FROM queue ORDER BY pos")

    // -- internals ----------------------------------------------------------------

    private fun rows(sql: String): List<DlItem> = db.rawQuery(sql, null).use { c ->
        buildList { while (c.moveToNext()) add(DlItem(c.getString(0), c.getLong(1), c.getLong(2))) }
    }

    private fun append(items: List<DlItem>, from: Long) = items.forEachIndexed { i, item ->
        db.insertOrThrow(T_QUEUE, null, row(item).apply { put("pos", from + i) })
    }

    private fun insertHistory(item: DlItem, savedAt: Long) {
        db.insertWithOnConflict(T_HISTORY, null, row(item).apply { put("saved_at", savedAt) }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    private fun prune() {
        val cutoff = System.currentTimeMillis() - KEEP_DAYS * 24L * 3600 * 1000
        db.delete(T_HISTORY, "saved_at < ?", arrayOf(cutoff.toString()))
        db.execSQL(
            "DELETE FROM history WHERE path NOT IN " +
                "(SELECT path FROM history ORDER BY saved_at DESC LIMIT $MAX_HISTORY)",
        )
    }

    /** Move the v1.0.x SharedPreferences JSON into the tables, once (retried next start if it fails). */
    private fun importLegacy() {
        val queuePrefs = ctx.getSharedPreferences(legacyQueuePrefs, Context.MODE_PRIVATE)
        val historyPrefs = ctx.getSharedPreferences(legacyHistoryPrefs, Context.MODE_PRIVATE)
        val sources = listOf(historyPrefs to LEGACY_DONE, queuePrefs to LEGACY_DONE, queuePrefs to LEGACY_QUEUE)
        if (sources.none { (p, k) -> p.contains(k) }) return
        val ok = write("import v1.0.x history and queue") {
            for ((p, k) in listOf(historyPrefs to LEGACY_DONE, queuePrefs to LEGACY_DONE)) {
                for ((item, savedAt) in legacyList(p, k) { fromJson(it) to it.optLong("saved", System.currentTimeMillis()) }) {
                    insertHistory(item, savedAt)
                }
            }
            // The table may already hold work if an earlier import failed.
            val queue = (legacyList(queuePrefs, LEGACY_QUEUE) { fromJson(it) } + loadQueue()).distinctBy { it.key }
            db.delete(T_QUEUE, null, null)
            append(queue, 0)
        }
        if (!ok) return
        historyPrefs.edit(commit = true) { remove(LEGACY_DONE) }
        queuePrefs.edit(commit = true) { remove(LEGACY_DONE).remove(LEGACY_QUEUE) }
    }

    /** One transaction, all or nothing. False (reported) when the database refused it. */
    private inline fun write(what: String, crossinline block: () -> Unit): Boolean = try {
        db.transaction { block() }
        true
    } catch (e: SQLException) {
        Diag.warn("transfer journal: $what failed", e)
        false
    }

    /**
     * Legacy JSON list. Unreadable entries are skipped one by one; an
     * unreadable document is reported and its raw text kept under
     * `<key>_corrupt` before the key is removed.
     */
    private fun <T> legacyList(prefs: SharedPreferences, key: String, f: (JSONObject) -> T): List<T> {
        val raw = prefs.getString(key, null) ?: return emptyList()
        val a = try {
            JSONArray(raw)
        } catch (e: Exception) {
            Diag.warn("transfer journal: legacy $key unreadable, kept as ${key}_corrupt", e)
            prefs.edit(commit = true) { putString("${key}_corrupt", raw) }
            return emptyList()
        }
        val out = ArrayList<T>(a.length())
        for (i in 0 until a.length()) {
            tolerate("transfer journal: legacy $key entry") { f(a.getJSONObject(i)) }?.let(out::add)
        }
        return out
    }

    private fun fromJson(o: JSONObject) = DlItem(o.getString("p"), o.getLong("s"), o.optLong("t"))

    private fun row(i: DlItem) = ContentValues().apply {
        put("path", i.path)
        put("size", i.sizeBytes)
        put("taken", i.takenAt)
    }

    private fun key(path: String, size: Long) = "$path|$size"

    /** Close the database (tests; the app keeps it open for the process). */
    fun close() = db.close()

    private class Helper(ctx: Context, name: String) : SQLiteOpenHelper(ctx, name, null, 1) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL("CREATE TABLE history (path TEXT PRIMARY KEY, size INTEGER NOT NULL, taken INTEGER NOT NULL, saved_at INTEGER NOT NULL)")
            db.execSQL("CREATE INDEX history_saved_at ON history (saved_at)")
            db.execSQL("CREATE TABLE queue (pos INTEGER PRIMARY KEY, path TEXT NOT NULL, size INTEGER NOT NULL, taken INTEGER NOT NULL)")
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
    }

    companion object {
        /** The app's journal; in memory for this run when the database can't be opened. */
        fun open(ctx: Context): TransferJournal = try {
            SqliteTransferJournal(ctx)
        } catch (e: SQLException) {
            Diag.warn("transfer journal: can't open the database, not persisting", e)
            MemoryTransferJournal()
        }

        const val DB_NAME = "transfer.db"
        private const val T_HISTORY = "history"
        private const val T_QUEUE = "queue"
        private const val LEGACY_DONE = "done_v1"
        private const val LEGACY_QUEUE = "queue_v2"
        private const val MAX_HISTORY = 5000
        private const val KEEP_DAYS = 90L
    }
}
