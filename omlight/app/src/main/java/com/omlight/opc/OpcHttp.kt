package com.omlight.opc

import java.io.Closeable
import java.io.IOException
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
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

    /** Negotiated by [handshake]; never changes afterwards. */
    @Volatile var userAgent: String = Opc.UA_OISHARE
        private set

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

    fun url(cgi: String, params: List<Pair<String, String>> = emptyList()): HttpUrl {
        val b = HttpUrl.Builder().scheme("http").host(host).port(port)
            .addPathSegments(cgi.trimStart('/'))
        for ((k, v) in params) b.addQueryParameter(k, v)
        return b.build()
    }

    private fun request(url: HttpUrl) = Request.Builder()
        .url(url)
        .header("User-Agent", userAgent)

    /**
     * First contact. Shipping bodies drop unknown UAs silently (timeout)
     * or answer 4xx; flip to the spec UA once and pin whichever answers.
     * Returns the `get_connectmode.cgi` body.
     */
    suspend fun handshake(): String {
        val first = userAgent
        return try {
            text("get_connectmode.cgi")
        } catch (e: IOException) {
            val retry = e is SocketTimeoutException ||
                (e is HttpStatusException && e.code in 400..404)
            if (!retry) throw e
            userAgent = if (first == Opc.UA_OISHARE) Opc.UA_SPEC else Opc.UA_OISHARE
            try {
                text("get_connectmode.cgi")
            } catch (e2: IOException) {
                userAgent = first
                throw e2
            }
        }
    }

    /** Open response; caller must close. Throws on non-2xx. */
    suspend fun open(
        cgi: String,
        params: List<Pair<String, String>> = emptyList(),
        range: LongRange? = null,
        openEndedFrom: Long = -1,
    ): Response {
        val b = request(url(cgi, params))
        when {
            range != null -> b.header("Range", "bytes=${range.first}-${range.last}")
            openEndedFrom > 0 -> b.header("Range", "bytes=$openEndedFrom-")
        }
        val r = client.newCall(b.get().build()).await()
        if (!r.isSuccessful) {
            r.close()
            throw HttpStatusException(cgi, r.code)
        }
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
        open(cgi, params.toList()).use { it.bodyString() }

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
        client.newCall(req).await().use { r ->
            if (!r.isSuccessful) throw HttpStatusException(cgi, r.code)
            return r.bodyString()
        }
    }

    /**
     * Fire a request whose success kills the link (power off, reboot).
     * Transport errors are the expected outcome and are swallowed.
     */
    suspend fun fireAndForget(cgi: String) {
        try {
            open(cgi).close()
        } catch (_: IOException) {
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
        const val MAX_PARALLEL = 4
        private const val BUSY_RETRIES = 4
        const val TEXT_PLAIN = "text/plain;charset=utf-8"
    }
}

private suspend fun Response.bodyString(): String =
    withContext(Dispatchers.IO) { body?.string().orEmpty() }

/** Suspend until the call answers; cancellation cancels the call. */
suspend fun Call.await(): Response = suspendCancellableCoroutine { cont ->
    cont.invokeOnCancellation { runCatching { cancel() } }
    enqueue(object : Callback {
        override fun onResponse(call: Call, response: Response) {
            cont.resume(response) { _, r, _ -> r.close() }
        }

        override fun onFailure(call: Call, e: IOException) {
            if (!cont.isCancelled) cont.resumeWithException(e)
        }
    })
}
