package com.omlight.transfer

/** [TransferJournal] for one process: when the database can't be opened, and in tests. */
class MemoryTransferJournal : TransferJournal {

    private val done = LinkedHashMap<String, DlItem>()
    private var queue: List<DlItem> = emptyList()

    @Synchronized override fun isDone(item: DlItem) = item.sizeBytes > 0 && item.key in done
    @Synchronized override fun markDone(item: DlItem) { done[item.key] = item }
    @Synchronized override fun history() = done.values.toList()
    @Synchronized override fun forget(items: Collection<DlItem>) { items.forEach { done.remove(it.key) } }
    @Synchronized override fun clearHistory() = done.clear()
    @Synchronized override fun saveQueue(items: List<DlItem>) { queue = items }
    @Synchronized override fun loadQueue() = queue
}
