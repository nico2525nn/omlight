package com.omlight.transfer

import android.content.Context
import android.os.Environment
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Publishes into the device's real MediaStore, under a name no camera uses. */
@RunWith(AndroidJUnit4::class)
class MediaLibraryTest {

    private val ctx: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val media = MediaLibrary(ctx)
    private val folder = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "OMLight")
    private val tmp = File(ctx.cacheDir, "publish_test.tmp")
    private val item = DlItem("/DCIM/100OLYMP/OMLTEST1.JPG", 600_000)

    private fun saved() = folder.listFiles { f -> f.name.startsWith("OMLTEST1") }.orEmpty().sortedBy { it.name }

    @Before
    @After
    fun clean() {
        tmp.delete()
        saved().forEach { it.delete() }
    }

    private fun stage(seed: Int) = ByteArray(600_000) { (it * 31 + seed).toByte() }.also(tmp::writeBytes)

    @Test
    fun publishingTheSameFileAgainKeepsOneCopy() {
        val bytes = stage(1)
        media.publish(tmp, item)
        media.publish(tmp, item) // killed before the history was written, next run
        assertEquals(1, saved().size)
        assertArrayEquals(bytes, saved().single().readBytes())
        assertEquals(setOf(item.path), media.stillSaved(listOf(item)))
    }

    @Test
    fun anotherPictureWithTheSameNameAndSizeIsKept() {
        stage(1)
        media.publish(tmp, item)
        val other = stage(2)
        media.publish(tmp, item)
        assertEquals(listOf("OMLTEST1 (2).JPG", "OMLTEST1.JPG"), saved().map { it.name })
        assertArrayEquals(other, saved().first().readBytes())
    }
}
