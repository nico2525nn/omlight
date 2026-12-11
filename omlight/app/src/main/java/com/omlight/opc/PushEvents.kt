package com.omlight.opc

import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.job
import kotlin.coroutines.coroutineContext

/** One camera push event (spec §5). */
data class PushEvent(val appId: Int, val id: Int, val info: Map<String, String>) {
    companion object {
        const val AF_RESULT = 101
        const val CAPTURE_STARTED = 103
        const val CAPTURE_DONE = 107
        const val REC_VIEW = 108
        const val MOVIE_STOPPED = 110
        const val CARD_MOUNT = 132
        const val MOVIE_STARTED = 135
        const val PROP_CHANGED = 206
    }
}

/**
 * Event stream reader. The camera opens TCP [port] after
 * `start_pushevent.cgi?port=` and the app connects to it. Frames are
 * appID(2) event(2) length(2) big-endian, then an XML body.
 * Runs until cancelled or the camera closes the socket.
 */
internal fun pushEventFrames(host: String, port: Int, link: CameraLink): Flow<PushEvent> = flow {
    val sock = connectWithRetry(host, port, link)
    val ctx = coroutineContext
    // Closing the socket is the only way to unblock a parked read.
    val handle = ctx.job.invokeOnCompletion { runCatching { sock.close() } }
    try {
        val input = sock.getInputStream()
        val hdr = ByteArray(6)
        while (true) {
            ctx.ensureActive()
            input.readFully(hdr)
            val len = u16(hdr, 4)
            if (len > MAX_EVENT_BODY) throw IOException("event body too large: $len")
            val body = ByteArray(len).also { input.readFully(it) }
            emit(PushEvent(u16(hdr, 0), u16(hdr, 2), OpcParse.xmlFlat(String(body, Charsets.UTF_8))))
        }
    } catch (_: EOFException) {
        // Camera closed: normal on stop / mode change.
    } finally {
        handle.dispose()
        runCatching { sock.close() }
    }
}.flowOn(Dispatchers.IO)

/** The camera opens the port asynchronously after the ACK: retry the connect. */
private suspend fun connectWithRetry(host: String, port: Int, link: CameraLink): Socket {
    var last: IOException? = null
    repeat(10) { attempt ->
        val s = link.newSocket()
        try {
            s.tcpNoDelay = true
            s.connect(InetSocketAddress(host, port), 2_000)
            return s
        } catch (e: IOException) {
            runCatching { s.close() }
            last = e
            delay(300L * (attempt + 1))
        }
    }
    throw last ?: IOException("event port unreachable")
}

private const val MAX_EVENT_BODY = 64 * 1024

private fun u16(b: ByteArray, o: Int) = ((b[o].toInt() and 0xFF) shl 8) or (b[o + 1].toInt() and 0xFF)

private fun InputStream.readFully(b: ByteArray) {
    var off = 0
    while (off < b.size) {
        val n = read(b, off, b.size - off)
        if (n < 0) throw EOFException()
        off += n
    }
}
