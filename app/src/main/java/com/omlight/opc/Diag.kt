package com.omlight.opc

import kotlinx.coroutines.CancellationException

/**
 * Where tolerated failures are reported. Nothing is dropped silently: a
 * fallback taken because something failed leaves a trace. The app routes
 * this to Logcat; JVM tests leave it quiet.
 */
object Diag {
    @Volatile
    var sink: (tag: String, message: String, error: Throwable?) -> Unit = { _, _, _ -> }

    fun warn(message: String, error: Throwable? = null) = sink(TAG, message, error)

    const val TAG = "OMLight"
}

/**
 * Run [block]; if it fails, report "[what] failed" and return null so the
 * caller can take its fallback. Unlike `runCatching` it never swallows
 * coroutine cancellation (or Errors).
 */
inline fun <T> tolerate(what: String, block: () -> T): T? = try {
    block()
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    Diag.warn("$what failed", e)
    null
}
