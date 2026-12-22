package com.omlight.opc

import java.io.Closeable
import java.io.IOException
import java.net.InetSocketAddress
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Dispatcher
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

/**
 * HTTP transport to one camera.
 *
 * - Every socket comes from [CameraLink] (camera Wi-Fi only).
 * - Calls are suspend + cancellable: cancelling the coroutine cancels the
 *   OkHttp call, so a closed detail sheet never keeps the camera busy.
 * - Old camera HTTP stacks fall over under load: at most [MAX_PARALLEL]
 *   requests are in flight, enforced by the OkHttp dispatcher.
 * - 503 (busy while writing a capture) is retried for reads only.
 */
class OpcHttp(
    val host: String = Opc.HOST,
    val port: Int = Opc.PORT,
    val link: CameraLink = CameraLink.DIRECT,
    readTimeoutMs: Long = 15_000,
) : Closeable {

    /**
     * Version 2.20 bodies want DIR/utctime URL-encoded; every other body
     * gets query values verbatim (stock behaviour). Set after the command
     * list is known.
     */
    @Volatile var encodeQuery: Boolean = false

    private val client: OkHttpClient = OkHttpClient.Builder()
        .socketFactory(link.socketFactory)
        .dispatcher(Dispatcher().apply {
            maxRequests = MAX_PARALLEL
            maxRequestsPerHost = MAX_PARALLEL
        })
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(readTimeoutMs, TimeUnit.MILLISECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        // Only pre-request connection failures (stale keep-alive), never
        // HTTP statuses.
        .retryOnConnectionFailure(true)
        .build()

    /**
     * Same pool, but never silently re-sent: a stale keep-alive dropping a
     * `starttake` must not fire the shutter twice.
     */
    private val commandClient: OkHttpClient = client.newBuilder().retryOnConnectionFailure(false).build()

    /** For [fireAndForget]: don't wait long for a camera that is switching off. */
    private val farewellClient: OkHttpClient = commandClient.newBuilder().callTimeout(FAREWELL_TIMEOUT_S, TimeUnit.SECONDS).build()

    fun url(cgi: String, params: List<Pair<String, String>> = emptyList()): HttpUrl {
        val b = HttpUrl.Builder().scheme("http").host(host).port(port)
            .addPathSegments(cgi.trimStart('/'))
        for ((k, v) in params) {
            val value = if (encodeQuery) URLEncoder.encode(v, "UTF-8") else v
            b.addEncodedQueryParameter(k, value)
        }
        return b.build()
    }

    private fun request(url: HttpUrl) = Request.Builder()
        .url(url)
        .header("User-Agent", Opc.USER_AGENT)

    /** Open response; caller must close. Throws on non-2xx. */
    suspend fun open(
        cgi: String,
        params: List<Pair<String, String>> = emptyList(),
        range: LongRange? = null,
        openEndedFrom: Long = -1,
        once: Boolean = false,
    ): Response {
        val b = request(url(cgi, params))
        when {
            range != null -> b.header("Range", "bytes=${range.first}-${range.last}")
            openEndedFrom > 0 -> b.header("Range", "bytes=$openEndedFrom-")
        }
        val r = (if (once) commandClient else client).newCall(b.get().build()).await()
        if (!r.isSuccessful) throw statusError(cgi, r)
        return r
    }

    /** GET returning body text. Retries busy (503) for idempotent reads. */
    suspend fun text(cgi: String, vararg params: Pair<String, String>): String =
        busyRetry { open(cgi, params.toList()).use { it.bodyString() } }

    /** GET returning body bytes + selected headers. */
    suspend fun bytes(cgi: String, vararg params: Pair<String, String>): Pair<ByteArray, okhttp3.Headers> =
        busyRetry {
            open(cgi, params.toList()).use { r ->
                withContext(Dispatchers.IO) { r.body!!.bytes() } to r.headers
            }
        }

    /** Commands with side effects: no busy retry (the caller decides). */
    suspend fun command(cgi: String, vararg params: Pair<String, String>): String =
        open(cgi, params.toList(), once = true).use { it.bodyString() }

    /** POST with a text body (set_camprop and friends). */
    suspend fun post(
        cgi: String,
        body: ByteArray,
        contentType: String,
        vararg params: Pair<String, String>,
    ): String {
        val req = request(url(cgi, params.toList()))
            .post(body.toRequestBody(contentType.toMediaType()))
            .build()
        val r = commandClient.newCall(req).await()
        if (!r.isSuccessful) throw statusError(cgi, r)
        return r.use { it.bodyString() }
    }

    /**
     * Fire a request whose success kills the link (power off, reboot).
     * A dropped link, a reply cut off halfway or silence is the expected
     * outcome; a camera refusal (HTTP error, or an error document with
     * HTTP 200) is not, and propagates.
     */
    suspend fun fireAndForget(cgi: String, vararg params: Pair<String, String>) {
        try {
            val r = farewellClient.newCall(request(url(cgi, params.toList())).build()).await()
            if (!r.isSuccessful) throw statusError(cgi, r)
            OpcParse.checkOk(cgi, r.use { it.bodyString() })
        } catch (e: IOException) {
            if (!e.isLinkFailure() && e !is MalformedReplyException) throw e
            Diag.warn("$cgi: link dropped (expected)", e)
        }
    }

    /**
     * TCP reachability, with retries: the camera's HTTP server can lag the
     * Wi-Fi association by a few seconds.
     */
    suspend fun probe(timeoutMs: Int = 2_000, attempts: Int = 3): Boolean =
        withContext(Dispatchers.IO) {
            repeat(attempts) { i ->
                try {
                    link.newSocket().use {
                        it.connect(InetSocketAddress(host, port), timeoutMs)
                        return@withContext true
                    }
                } catch (_: IOException) {
                    if (i + 1 < attempts) delay(500L * (i + 1))
                }
            }
            false
        }

    /** Non-2xx: keep the `<errorcode>` the body may carry (stock reads it too). */
    private suspend fun statusError(cgi: String, r: Response): HttpStatusException = r.use {
        val body = withContext(Dispatchers.IO) { tolerate("$cgi error body read") { it.peekBody(4096).string() }.orEmpty() }
        // Error bodies may be HTML; a missing errorcode is fine.
        val code = if (body.isBlank()) null else tolerate("$cgi error body") { OpcParse.xmlFlat(body)["errorcode"] }
        HttpStatusException(cgi, it.code, code)
    }

    private suspend fun <T> busyRetry(block: suspend () -> T): T {
        var attempt = 0
        while (true) {
            try {
                return block()
            } catch (e: HttpStatusException) {
                if (!e.isBusy || ++attempt > BUSY_RETRIES) throw e
                delay(400L * attempt)
            }
        }
    }

    override fun close() {
        client.dispatcher.cancelAll()
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }

    companion object {
        private const val FAREWELL_TIMEOUT_S = 5L
        const val MAX_PARALLEL = 4
        private const val BUSY_RETRIES = 4
        const val TEXT_PLAIN = "text/plain;charset=utf-8"
    }
}

private suspend fun Response.bodyString(): String =
    withContext(Dispatchers.IO) { body?.string().orEmpty() }

/** Suspend until the call answers; cancellation cancels the call. */
suspend fun Call.await(): Response = suspendCancellableCoroutine { cont ->
    cont.invokeOnCancellation { cancel() }
    enqueue(object : Callback {
        override fun onResponse(call: Call, response: Response) {
            cont.resume(response) { _, r, _ -> r.close() }
        }

        override fun onFailure(call: Call, e: IOException) {
            if (!cont.isCancelled) cont.resumeWithException(e)
        }
    })
}
