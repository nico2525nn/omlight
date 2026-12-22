package com.omlight.transfer

import android.content.Context
import android.content.SharedPreferences
import com.omlight.opc.Diag
import com.omlight.opc.tolerate
import org.json.JSONArray
import org.json.JSONObject

/**
 * One original-file download. Saved-ness is keyed on camera path + size
 * ([key]): [takenAt] is derived in the phone's time zone, so it changes
 * when the phone travels and can't be part of the identity.
 */
data class DlItem(val path: String, val sizeBytes: Long, val takenAt: Long = 0L) {
    val name: String get() = path.substringAfterLast('/')
    val key: String get() = "$path|$sizeBytes"
}

/**
 * Persistent transfer bookkeeping (SharedPreferences JSON):
 *
 * 1. History of verified downloads, so re-enqueueing a saved file is a
 *    no-op. Bounded: newest [MAX_HISTORY], expiring after [KEEP_DAYS].
 * 2. The pending queue (active item first), written before every change
 *    so a killed process resumes exactly where it stopped.
 */
class TransferStore(ctx: Context) {

    // Separate files: SharedPreferences rewrites a whole file per write, and
    // the queue is committed on every step while the history is large.
    private val prefs = ctx.applicationContext.getSharedPreferences("transfer", Context.MODE_PRIVATE)
    private val historyPrefs = ctx.applicationContext.getSharedPreferences("transfer_history", Context.MODE_PRIVATE)

    init {
        // v1.0.0 kept the history next to the queue: move it once.
        prefs.getString(KEY_DONE, null)?.let { old ->
            if (!historyPrefs.contains(KEY_DONE)) historyPrefs.edit().putString(KEY_DONE, old).commit()
            prefs.edit().remove(KEY_DONE).commit()
        }
    }

    private data class Done(val item: DlItem, val savedAt: Long)

    // Parsed once; isDone() is called per item while filtering big selections
    // (on the main thread), so it must be a set lookup, not a JSON parse.
    private var doneList: List<Done>? = null
    private var doneKeys: Set<String> = emptySet()

    private fun done(): List<Done> = doneList ?: loadDone().also(::cache)

    private fun cache(list: List<Done>) {
        doneList = list
        doneKeys = list.mapTo(HashSet()) { it.item.key }
    }

    @Synchronized
    fun isDone(item: DlItem): Boolean {
        if (item.sizeBytes <= 0) return false
        done()
        return item.key in doneKeys
    }

    @Synchronized
    fun markDone(item: DlItem) {
        val now = System.currentTimeMillis()
        val cutoff = now - KEEP_DAYS * 24L * 3600 * 1000
        val list = done()
            .filter { it.item.path != item.path && it.savedAt >= cutoff }
            .takeLast(MAX_HISTORY - 1) + Done(item, now)
        cache(list)
        saveDone(list)
    }

    @Synchronized
    fun history(): List<DlItem> = done().map { it.item }

    /** Drop these exact items from the history (file gone from the phone). */
    @Synchronized
    fun forget(items: Collection<DlItem>) {
        if (items.isEmpty()) return
        val drop = items.toHashSet()
        val list = done().filterNot { it.item in drop }
        cache(list)
        saveDone(list)
    }

    @Synchronized
    fun clearHistory() {
        cache(emptyList())
        historyPrefs.edit().remove(KEY_DONE).apply()
    }

    @Synchronized
    fun saveQueue(items: List<DlItem>) {
        // commit(): the journal must be on disk before bytes are trusted.
        prefs.edit().putString(KEY_QUEUE, JSONArray(items.map(::toJson)).toString()).commit()
    }

    @Synchronized
    fun loadQueue(): List<DlItem> = parse(prefs, KEY_QUEUE) { fromJson(it) }

    private fun loadDone(): List<Done> = parse(historyPrefs, KEY_DONE) {
        Done(fromJson(it), it.optLong("saved", System.currentTimeMillis()))
    }

    private fun saveDone(list: List<Done>) {
        val a = JSONArray(list.map { toJson(it.item).put("saved", it.savedAt) })
        // commit(): the file must be on record before the queue (another
        // file now) forgets it, or a kill in between saves it twice later.
        historyPrefs.edit().putString(KEY_DONE, a.toString()).commit()
    }

    private fun toJson(i: DlItem) = JSONObject().put("p", i.path).put("s", i.sizeBytes).put("t", i.takenAt)

    private fun fromJson(o: JSONObject) = DlItem(o.getString("p"), o.getLong("s"), o.optLong("t"))

    /**
     * Unreadable entries are skipped one by one; an unreadable document is
     * reported and its raw text kept under `<key>_corrupt` (it would be
     * overwritten by the next save otherwise) before starting empty.
     */
    private fun <T> parse(prefs: SharedPreferences, key: String, f: (JSONObject) -> T): List<T> {
        val raw = prefs.getString(key, null) ?: return emptyList()
        val a = try {
            JSONArray(raw)
        } catch (e: Exception) {
            Diag.warn("transfer store: $key unreadable, kept as ${key}_corrupt", e)
            prefs.edit().putString("${key}_corrupt", raw).commit()
            return emptyList()
        }
        val out = ArrayList<T>(a.length())
        var bad = 0
        for (i in 0 until a.length()) {
            tolerate("transfer store: $key entry") { f(a.getJSONObject(i)) }?.let(out::add) ?: bad++
        }
        if (bad > 0) Diag.warn("transfer store: skipped $bad unreadable $key entr(ies)")
        return out
    }

    companion object {
        // v1 keys kept: existing installs keep their history.
        private const val KEY_DONE = "done_v1"
        private const val KEY_QUEUE = "queue_v2"
        private const val MAX_HISTORY = 5000
        private const val KEEP_DAYS = 90L
    }
}
