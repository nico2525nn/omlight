package com.omlight.transfer

/**
 * Consecutive mid-transfer link losses per item (in memory). [strike]
 * returns true once an item reached [max] and resets it: the caller gives
 * up on that file instead of parking the whole queue again.
 */
class ParkStrikes(private val max: Int) {

    private val counts = HashMap<String, Int>()

    @Synchronized
    fun strike(key: String): Boolean {
        val n = (counts[key] ?: 0) + 1
        if (n >= max) {
            counts.remove(key)
            return true
        }
        counts[key] = n
        return false
    }

    @Synchronized
    fun clear(key: String) {
        counts.remove(key)
    }

    @Synchronized
    fun clearAll() = counts.clear()
}
