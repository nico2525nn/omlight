package com.omlight.opc

import java.io.ByteArrayOutputStream

/**
 * RTP/JPEG liveview reassembly (spec §4), transport-free so it is unit
 * testable. One UDP datagram = one RTP packet; the first packet of a frame
 * carries an extension header (camera settings) that is skipped; the
 * marker bit ends the JPEG. A sequence gap drops the partial frame and
 * resyncs at the next SOI (FFD8).
 */
class RtpJpegAssembler(private val maxFrame: Int = 4 * 1024 * 1024) {

    private val frame = ByteArrayOutputStream(256 * 1024)
    private var expectSeq = -1

    /** Feed one datagram; returns a complete JPEG when this packet ends one. */
    fun offer(b: ByteArray, len: Int): ByteArray? {
        if (len < 12) return null
        if ((b[0].toInt() shr 6) and 0x03 != 2) return null // RTP v2 only
        val seq = ((b[2].toInt() and 0xFF) shl 8) or (b[3].toInt() and 0xFF)
        val marker = (b[1].toInt() and 0x80) != 0
        var off = 12 + 4 * (b[0].toInt() and 0x0F) // CSRC list
        val hasExt = (b[0].toInt() and 0x10) != 0
        if (hasExt) { // extension header (first packet of a frame)
            if (len < off + 4) return null
            val words = ((b[off + 2].toInt() and 0xFF) shl 8) or (b[off + 3].toInt() and 0xFF)
            off += 4 + words * 4
        }
        if (off >= len) return null
        var isStart = isSoi(b, off, len)
        if (hasExt && !isStart) {
            // Some bodies mis-state the extension length: find the SOI.
            val from = 12
            val to = minOf(len - 1, off + 512)
            for (i in from until to) {
                if (isSoi(b, i, len)) {
                    off = i
                    isStart = true
                    break
                }
            }
        }
        if (isStart) frame.reset()
        if (expectSeq >= 0 && seq != expectSeq && !isStart) {
            // Lost a packet mid-frame: drop it and wait for the next SOI.
            frame.reset()
            expectSeq = -1
            return null
        }
        if (frame.size() == 0 && !isStart) return null
        expectSeq = (seq + 1) and 0xFFFF
        frame.write(b, off, len - off)
        if (frame.size() > maxFrame) {
            frame.reset()
            expectSeq = -1
            return null
        }
        if (!marker) return null
        val jpeg = frame.toByteArray()
        frame.reset()
        expectSeq = -1
        val n = jpeg.size
        return if (n >= 4 && jpeg[n - 2] == 0xFF.toByte() && jpeg[n - 1] == 0xD9.toByte()) jpeg else null
    }

    private fun isSoi(b: ByteArray, at: Int, len: Int) =
        len - at >= 3 && b[at] == 0xFF.toByte() && b[at + 1] == 0xD8.toByte() && b[at + 2] == 0xFF.toByte()
}
