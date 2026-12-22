package com.omlight.transfer

/**
 * The queue almost always changes by finishing its head and appending to
 * its tail. Returns how many items to drop from the head of [old] so that
 * appending the rest of [new] yields [new]; -1 when it takes a rewrite.
 */
internal fun <T> droppedHead(old: List<T>, new: List<T>): Int {
    if (new.isEmpty()) return -1
    val k = old.indexOf(new.first())
    if (k < 0) return -1
    val kept = old.size - k
    return if (kept <= new.size && old.subList(k, old.size) == new.subList(0, kept)) k else -1
}
