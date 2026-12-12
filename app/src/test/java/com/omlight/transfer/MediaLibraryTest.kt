package com.omlight.transfer

import org.junit.Assert.assertEquals
import org.junit.Test

class MediaLibraryTest {
    @Test
    fun baseNameStripsDuplicateSuffix() {
        assertEquals("P1010001.JPG", MediaLibrary.baseName("P1010001 (2).JPG"))
        assertEquals("P1010001.JPG", MediaLibrary.baseName("P1010001.JPG"))
        assertEquals("A (b).JPG", MediaLibrary.baseName("A (b).JPG"))
        assertEquals("NOEXT", MediaLibrary.baseName("NOEXT (12)"))
    }
}
