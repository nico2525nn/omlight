package com.omlight.transfer

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.content.SharedPreferences
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.omlight.opc.Diag
import com.omlight.opc.tolerate
import org.json.JSONArray
import org.json.JSONObject

/**
 * [TransferJournal] in SQLite (`transfer.db`): a saved file is one row
 * insert, not a rewrite of the whole history. History is bounded to the
 * newest [MAX_HISTORY] rows and [KEEP_DAYS] days (pruned on open). The
 * saved keys are mirrored in memory for [isDone].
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
    private val db: SQLiteDatabase = Helper(ctx, dbName).writableDatabase
    private val doneKeys = HashSet<String>()

    init {
        importLegacy()
        prune()
        db.rawQuery("SELECT path, size FROM history", null).use { c ->
            while (c.moveToNext()) doneKeys += key(c.getString(0), c.getLong(1))
        }
    }

    @Synchronized
    override fun isDone(item: DlItem): Boolean = item.sizeBytes > 0 && item.key in doneKeys

    @Synchronized
    override fun markDone(item: DlItem) {
        // One row per camera path: a newer file at the same path replaces it.
        db.rawQuery("SELECT size FROM history WHERE path = ?", arrayOf(item.path)).use { c ->
            if (c.moveToFirst()) doneKeys -= key(item.path, c.getLong(0))
        }
        db.insertWithOnConflict(T_HISTORY, null, row(item).apply {
            put("saved_at", System.currentTimeMillis())
        }, SQLiteDatabase.CONFLICT_REPLACE)
        doneKeys += item.key
    }

    @Synchronized
    override fun history(): List<DlItem> =
        db.rawQuery("SELECT path, size, taken FROM history ORDER BY saved_at", null).use { c ->
            buildList { while (c.moveToNext()) add(DlItem(c.getString(0), c.getLong(1), c.getLong(2))) }
        }

    @Synchronized
    override fun forget(items: Collection<DlItem>) {
        if (items.isEmpty()) return
        inTransaction {
            for (i in items) {
                db.delete(T_HISTORY, "path = ? AND size = ?", arrayOf(i.path, i.sizeBytes.toString()))
                doneKeys -= i.key
            }
        }
    }

    @Synchronized
    override fun clearHistory() {
        db.delete(T_HISTORY, null, null)
        doneKeys.clear()
    }

    @Synchronized
    override fun saveQueue(items: List<DlItem>) = inTransaction {
        db.delete(T_QUEUE, null, null)
        items.forEachIndexed { pos, item ->
            db.insert(T_QUEUE, null, row(item).apply { put("pos", pos) })
        }
    }

    @Synchronized
    override fun loadQueue(): List<DlItem> =
        db.rawQuery("SELECT path, size, taken FROM queue ORDER BY pos", null).use { c ->
            buildList { while (c.moveToNext()) add(DlItem(c.getString(0), c.getLong(1), c.getLong(2))) }
        }

    // -- internals ----------------------------------------------------------------

    private fun prune() {
        val cutoff = System.currentTimeMillis() - KEEP_DAYS * 24L * 3600 * 1000
        db.delete(T_HISTORY, "saved_at < ?", arrayOf(cutoff.toString()))
        db.execSQL(
            "DELETE FROM history WHERE path NOT IN " +
                "(SELECT path FROM history ORDER BY saved_at DESC LIMIT $MAX_HISTORY)",
        )
    }

    /** Move the v1.0.x SharedPreferences JSON into the tables, once. */
    @SuppressLint("ApplySharedPref") // one-time, before anything reads the tables
    private fun importLegacy() {
        val queuePrefs = ctx.getSharedPreferences(legacyQueuePrefs, Context.MODE_PRIVATE)
        val historyPrefs = ctx.getSharedPreferences(legacyHistoryPrefs, Context.MODE_PRIVATE)
        val sources = listOf(historyPrefs to LEGACY_DONE, queuePrefs to LEGACY_DONE, queuePrefs to LEGACY_QUEUE)
        if (sources.none { (p, k) -> p.contains(k) }) return
        inTransaction {
            for ((p, k) in listOf(historyPrefs to LEGACY_DONE, queuePrefs to LEGACY_DONE)) {
                for ((item, savedAt) in legacyList(p, k) { fromJson(it) to it.optLong("saved", System.currentTimeMillis()) }) {
                    db.insertWithOnConflict(T_HISTORY, null, row(item).apply { put("saved_at", savedAt) }, SQLiteDatabase.CONFLICT_REPLACE)
                }
            }
            val queue = legacyList(queuePrefs, LEGACY_QUEUE) { fromJson(it) }
            if (queue.isNotEmpty()) {
                db.delete(T_QUEUE, null, null)
                queue.forEachIndexed { pos, item -> db.insert(T_QUEUE, null, row(item).apply { put("pos", pos) }) }
            }
        }
        historyPrefs.edit().remove(LEGACY_DONE).commit()
        queuePrefs.edit().remove(LEGACY_DONE).remove(LEGACY_QUEUE).commit()
    }

    /**
     * Legacy JSON list. Unreadable entries are skipped one by one; an
     * unreadable document is reported and its raw text kept under
     * `<key>_corrupt` before the key is removed.
     */
    @SuppressLint("ApplySharedPref") // the raw text must be safe before the key goes
    private fun <T> legacyList(prefs: SharedPreferences, key: String, f: (JSONObject) -> T): List<T> {
        val raw = prefs.getString(key, null) ?: return emptyList()
        val a = try {
            JSONArray(raw)
        } catch (e: Exception) {
            Diag.warn("transfer journal: legacy $key unreadable, kept as ${key}_corrupt", e)
            prefs.edit().putString("${key}_corrupt", raw).commit()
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

    private inline fun <T> inTransaction(block: () -> T): T {
        db.beginTransaction()
        try {
            return block().also { db.setTransactionSuccessful() }
        } finally {
            db.endTransaction()
        }
    }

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
        const val DB_NAME = "transfer.db"
        private const val T_HISTORY = "history"
        private const val T_QUEUE = "queue"
        private const val LEGACY_DONE = "done_v1"
        private const val LEGACY_QUEUE = "queue_v2"
        private const val MAX_HISTORY = 5000
        private const val KEEP_DAYS = 90L
    }
}
