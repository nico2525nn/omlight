package com.omlight.transfer

import org.junit.Assert.assertEquals
import org.junit.Test

class QueueDiffTest {

    @Test
    fun headDropsAndTailAppendsAreIncremental() {
        assertEquals("same", 0, droppedHead(listOf(1, 2), listOf(1, 2)))
        assertEquals("finished one", 1, droppedHead(listOf(1, 2, 3), listOf(2, 3)))
        assertEquals("added", 0, droppedHead(listOf(1), listOf(1, 2, 3)))
        assertEquals("failed: moved to the end", 1, droppedHead(listOf(1, 2, 3), listOf(2, 3, 1)))
    }

    @Test
    fun anythingElseIsARewrite() {
        assertEquals("emptied", -1, droppedHead(listOf(1), emptyList()))
        assertEquals("from empty", -1, droppedHead(emptyList(), listOf(1)))
        assertEquals("inserted in the middle", -1, droppedHead(listOf(1, 9), listOf(1, 2, 9)))
        assertEquals("tail removed", -1, droppedHead(listOf(1, 2, 3), listOf(1, 2)))
        assertEquals("unrelated", -1, droppedHead(listOf(1), listOf(2)))
    }
}
