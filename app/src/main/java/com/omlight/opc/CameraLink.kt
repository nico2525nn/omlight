package com.omlight.opc

import java.net.DatagramSocket
import java.net.Socket
import javax.net.SocketFactory

/**
 * How sockets reach the camera. On Android every socket must be bound to
 * the camera Wi-Fi [android.net.Network] (the AP has no internet, so the
 * system default route is usually mobile data). The protocol layer only
 * sees this interface, which keeps it plain JVM and unit-testable.
 */
interface CameraLink {
    /** Factory for HTTP / event TCP sockets. */
    val socketFactory: SocketFactory

    /** Bind a UDP socket (liveview) to the camera network before `bind()`. */
    fun bindDatagram(socket: DatagramSocket)

    /** Identity of the underlying network, for change detection. */
    val id: Long

    companion object {
        /** Default route, no binding (emulator / JVM tests). */
        val DIRECT: CameraLink = object : CameraLink {
            override val socketFactory: SocketFactory = SocketFactory.getDefault()
            override fun bindDatagram(socket: DatagramSocket) = Unit
            override val id: Long = 0L
        }
    }
}

/** Fresh unconnected TCP socket on the link. */
fun CameraLink.newSocket(): Socket = socketFactory.createSocket()
