package com.omlight.opc

import java.io.IOException

/**
 * The camera answered, but not with success. Anything that is NOT an
 * [OpcException] but still an [IOException] is a link failure (socket
 * timeout, refused, reset): see [isLinkFailure].
 */
open class OpcException(message: String, cause: Throwable? = null) : IOException(message, cause)

/** Non-2xx HTTP status. 503 means busy (capture/write in progress). */
class HttpStatusException(val cgi: String, val code: Int, val errorCode: String? = null) :
    OpcException("$cgi: HTTP $code" + (errorCode?.let { " (errorcode $it)" } ?: "")) {
    val isBusy: Boolean get() = code == 503
    val isNotFound: Boolean get() = code == 404
}

/** HTTP 200 with an `<errorcode>` / `<result>NG</result>` body. */
class CameraErrorException(val cgi: String, val code: String?, body: String) :
    OpcException("$cgi: camera error ${code ?: body.take(80)}")

/** Shot refused by the body (`<take>ng</take>`). */
class TakeFailedException(val focusFailed: Boolean) :
    OpcException(if (focusFailed) "take: focus failed" else "take: refused")

/** The camera answered with something that isn't the expected document. */
class MalformedReplyException(what: String, cause: Throwable? = null) :
    OpcException("$what: malformed reply", cause)

/** The body does not advertise the command. Never sent over the wire. */
class UnsupportedException(val what: String) : OpcException("unsupported: $what")

/** True for transport-level failures (the link, not the camera, failed). */
fun Throwable.isLinkFailure(): Boolean = this is IOException && this !is OpcException
