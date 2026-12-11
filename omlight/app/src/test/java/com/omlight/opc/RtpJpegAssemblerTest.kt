package com.omlight.opc

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RtpJpegAssemblerTest {

    private val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 1, 2, 3, 4, 5, 6, 0xFF.toByte(), 0xD9.toByte())

    /** RTP packet; [ext] adds a 1-word extension header (first packet of a frame). */
    private fun pkt(seq: Int, payload: ByteArray, marker: Boolean, ext: Boolean): ByteArray {
        val hdr = ByteArray(12)
        hdr[0] = (0x80 or (if (ext) 0x10 else 0)).toByte()
        hdr[1] = (if (marker) 0x80 else 0).toByte()
        hdr[2] = (seq shr 8).toByte()
        hdr[3] = seq.toByte()
        val extBytes = if (ext) byteArrayOf(0, 1, 0, 1, 9, 9, 9, 9) else ByteArray(0)
        return hdr + extBytes + payload
    }

    @Test
    fun reassemblesAcrossPackets() {
        val a = RtpJpegAssembler()
        val p1 = pkt(10, jpeg.copyOfRange(0, 5), marker = false, ext = true)
        val p2 = pkt(11, jpeg.copyOfRange(5, jpeg.size), marker = true, ext = false)
        assertNull(a.offer(p1, p1.size))
        assertArrayEquals(jpeg, a.offer(p2, p2.size))
    }

    @Test
    fun dropsFrameOnSequenceGap() {
        val a = RtpJpegAssembler()
        val p1 = pkt(10, jpeg.copyOfRange(0, 5), marker = false, ext = true)
        val p3 = pkt(12, jpeg.copyOfRange(5, jpeg.size), marker = true, ext = false)
        a.offer(p1, p1.size)
        assertNull(a.offer(p3, p3.size))
        // Next full frame still comes through.
        val q = pkt(13, jpeg, marker = true, ext = true)
        assertArrayEquals(jpeg, a.offer(q, q.size))
    }

    @Test
    fun ignoresMidFrameStart() {
        val a = RtpJpegAssembler()
        val tail = pkt(5, jpeg.copyOfRange(5, jpeg.size), marker = true, ext = false)
        assertNull(a.offer(tail, tail.size))
    }

    @Test
    fun findsSoiWhenExtensionLengthIsWrong() {
        val a = RtpJpegAssembler()
        val p = pkt(1, byteArrayOf(7, 7, 7, 7) + jpeg, marker = true, ext = true)
        assertArrayEquals(jpeg, a.offer(p, p.size))
    }
}
