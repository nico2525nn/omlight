package com.omlight.transfer

/**
 * What the transfer engine persists:
 *
 * 1. History of verified downloads, so re-enqueueing a saved file is a
 *    no-op ([isDone] is called per item on the main thread: O(1)).
 * 2. The pending queue (active item first), written before every change
 *    so a killed process resumes exactly where it stopped.
 *
 * [markDone] must be durable when it returns: the queue forgets the file
 * right after, and a kill in between would otherwise save it twice later.
 */
interface TransferJournal {
    fun isDone(item: DlItem): Boolean
    fun markDone(item: DlItem)
    fun history(): List<DlItem>
    fun forget(items: Collection<DlItem>)
    fun clearHistory()
    fun saveQueue(items: List<DlItem>)
    fun loadQueue(): List<DlItem>
}
