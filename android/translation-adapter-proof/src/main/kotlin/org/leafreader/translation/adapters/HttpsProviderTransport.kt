package org.leafreader.translation.adapters

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.SocketTimeoutException
import java.net.URL
import java.util.Locale
import java.util.concurrent.Executor
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.HttpsURLConnection
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.isActive
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * Finite bounds for [HttpsProviderTransport].
 *
 * Intentionally exposes no host overrides, proxy overrides, custom trust managers, or permissive
 * hostname verifiers. Platform defaults provide trust and hostname verification.
 * [VendorEndpointPolicy] checks the fixed endpoint before dispatch.
 */
internal data class HttpsTransportConfig(
    val connectTimeoutMillis: Int = 10_000,
    val readTimeoutMillis: Int = 15_000,
    val overallTimeoutMillis: Long = AdapterLimits().timeoutMillis,
    val chunkSizeBytes: Int = 8 * 1024,
    val maxResponseBytes: Int = AdapterLimits().maxResponseBytes,
) {
    init {
        require(connectTimeoutMillis > 0) { "connectTimeoutMillis must be positive" }
        require(readTimeoutMillis > 0) { "readTimeoutMillis must be positive" }
        require(overallTimeoutMillis > 0L) { "overallTimeoutMillis must be positive" }
        require(chunkSizeBytes in 1..(64 * 1024)) { "chunkSizeBytes must be between 1 and 65536" }
        require(maxResponseBytes > 0) { "maxResponseBytes must be positive" }
    }
}

/**
 * Internal seam over [HttpsURLConnection] so both production platform connections and controlled
 * tests (fake connection boundary and isolated loopback TLS) exercise the exact same policy,
 * timeout, cleanup, and stream-ownership logic.
 */
internal interface HttpsConnection {
    var instanceFollowRedirects: Boolean
    var useCaches: Boolean
    var connectTimeout: Int
    var readTimeout: Int
    var requestMethod: String
    var doInput: Boolean
    var doOutput: Boolean

    fun setFixedLengthStreamingMode(contentLength: Int)
    fun setRequestProperty(key: String, value: String)
    fun openOutputStream(): OutputStream
    fun getResponseCode(): Int
    fun getHeaderFields(): Map<String?, List<String>>
    fun openInputStream(): InputStream
    fun openErrorStream(): InputStream?
    fun disconnect()
}

internal fun interface HttpsConnectionOpener {
    fun open(url: URL): HttpsConnection
}

/**
 * Production connection opener backed by the platform [HttpsURLConnection].
 *
 * Never sets a custom [javax.net.ssl.SSLSocketFactory] or [javax.net.ssl.HostnameVerifier], so
 * the transport leaves JVM-wide trust and hostname defaults in effect.
 */
internal object PlatformHttpsConnectionOpener : HttpsConnectionOpener {
    override fun open(url: URL): HttpsConnection {
        if (url.protocol != "https") {
            throw ProviderProtocolFailure(AdapterFailureCode.INVALID_REQUEST)
        }
        val raw = url.openConnection()
        val https = raw as? HttpsURLConnection
            ?: throw ProviderProtocolFailure(AdapterFailureCode.NETWORK)
        return PlatformHttpsConnection(https)
    }
}

internal class PlatformHttpsConnection(
    private val delegate: HttpsURLConnection,
) : HttpsConnection {
    override var instanceFollowRedirects: Boolean
        get() = delegate.instanceFollowRedirects
        set(value) {
            delegate.instanceFollowRedirects = value
        }

    override var useCaches: Boolean
        get() = delegate.useCaches
        set(value) {
            delegate.useCaches = value
        }

    override var connectTimeout: Int
        get() = delegate.connectTimeout
        set(value) {
            delegate.connectTimeout = value
        }

    override var readTimeout: Int
        get() = delegate.readTimeout
        set(value) {
            delegate.readTimeout = value
        }

    override var requestMethod: String
        get() = delegate.requestMethod
        set(value) {
            delegate.requestMethod = value
        }

    override var doInput: Boolean
        get() = delegate.doInput
        set(value) {
            delegate.doInput = value
        }

    override var doOutput: Boolean
        get() = delegate.doOutput
        set(value) {
            delegate.doOutput = value
        }

    override fun setFixedLengthStreamingMode(contentLength: Int) {
        delegate.setFixedLengthStreamingMode(contentLength)
    }

    override fun setRequestProperty(key: String, value: String) {
        delegate.setRequestProperty(key, value)
    }

    override fun openOutputStream(): OutputStream = delegate.outputStream

    override fun getResponseCode(): Int = delegate.responseCode

    override fun getHeaderFields(): Map<String?, List<String>> = delegate.headerFields

    override fun openInputStream(): InputStream = delegate.inputStream

    override fun openErrorStream(): InputStream? = delegate.errorStream

    override fun disconnect() {
        delegate.disconnect()
    }
}

/**
 * JVM feasibility candidate backed by [HttpsURLConnection], intended to be portable and unverified on Android.
 *
 * Properties enforced on every call:
 * - Fixed vendor HTTPS scheme, host, path, query, method, and header defense in depth
 *   ([VendorEndpointPolicy]).
 * - Normal platform TLS certificate and hostname verification (no host overrides or custom trust
 *   options in the production API).
 * - Explicit redirect refusal (`instanceFollowRedirects = false` plus immediate 3xx rejection
 *   without reading the response body).
 * - No app-level retry: one opener call per request. `Connection: close` and fixed-length streaming
 *   mode for request bodies are mitigations, not a guarantee about platform-internal retries.
 * - Finite connect and read socket timeouts, plus a hard wall-clock overall budget. Every blocking
 *   phase (connect, TLS handshake, request body write, status/header read, stream open, and each
 *   body read) runs on [ioDispatcher] while two watchdogs race it: caller-coroutine cancellation
 *   and a wall-clock deadline. Either watchdog calls [ActiveAbortController.abort], which closes the
 *   attached stream and disconnects the connection from another thread. A stalled handshake, or a
 *   slow-drip peer that keeps every read under `readTimeoutMillis`, therefore cannot outlive
 *   `overallTimeoutMillis`; the caller is released as soon as the abort fires, not when the
 *   blocking call returns.
 * - Abort-triggered close/disconnect is offloaded to a two-thread daemon cleanup pool
 *   (thread-bounded, unbounded request-cleanup queue), so a call that is already cancelled or
 *   past its deadline never waits on a slow `close()`/`disconnect()`. Normal completion and
 *   non-abort failures still close deterministically and idempotently.
 * - Bounded streamed response chunks with `Content-Length` preflight, downstream byte cap, and
 *   idempotent deterministic close/disconnect.
 * - Privacy-safe failures: raw exception causes, URLs, credentials, and payloads are never retained.
 *
 * The measured JVM behavior behind this design is exercised in `HttpsProviderTransportTest`:
 * cancelling the coroutine or expiring the budget ends a stalled [HttpsURLConnection] handshake
 * through a cross-thread `disconnect()`. Android runtime behavior, OkHttp, live TLS sessions, and
 * proxy/DNS behavior remain unverified.
 */
internal class HttpsProviderTransport(
    private val config: HttpsTransportConfig,
    private val ioDispatcher: CoroutineDispatcher,
    private val connectionOpener: HttpsConnectionOpener,
    private val nanoTimeSource: () -> Long,
) : ProviderTransport {

    constructor(
        config: HttpsTransportConfig = HttpsTransportConfig(),
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    ) : this(
        config = config,
        ioDispatcher = ioDispatcher,
        connectionOpener = PlatformHttpsConnectionOpener,
        nanoTimeSource = System::nanoTime,
    )

    private val ioExecutor: Executor by lazy { ioDispatcher.asExecutor() }

    /**
     * Two-thread daemon dispatcher for abort-triggered cleanup.
     *
     * Concurrency is bounded to [CLEANUP_THREADS] worker threads while extra tasks wait in the
     * queue instead of blocking the cancelling coroutine, the deadline watchdog, or the blocked I/O
     * worker. Threads time out when idle and are daemons, so they never keep a JVM alive.
     */
    private val cleanupExecutor: ThreadPoolExecutor by lazy {
        ThreadPoolExecutor(
            CLEANUP_THREADS,
            CLEANUP_THREADS,
            CLEANUP_KEEP_ALIVE_SECONDS,
            TimeUnit.SECONDS,
            LinkedBlockingQueue<Runnable>(),
            daemonThreadFactory("leaf-https-cleanup"),
        ).apply { allowCoreThreadTimeOut(true) }
    }

    /**
     * Single daemon timer for hard wall-clock deadlines. Deliberately separate from
     * [cleanupExecutor]: a slow `disconnect()` must never delay the next deadline firing.
     */
    private val deadlineScheduler: ScheduledThreadPoolExecutor by lazy {
        ScheduledThreadPoolExecutor(1, daemonThreadFactory("leaf-https-deadline")).apply {
            removeOnCancelPolicy = true
        }
    }

    override suspend fun execute(request: ProviderRequest): ProviderTransportResponse {
        if (!coroutineContext.isActive) {
            throw sanitizedCancellation()
        }
        val validated = VendorEndpointPolicy.validate(request)
        val deadlineNanos = nanoTimeSource() + TimeUnit.MILLISECONDS.toNanos(config.overallTimeoutMillis)
        val controller = ActiveAbortController(cleanupExecutor)
        var handedOff = false

        try {
            val acquired = runAbortableIo(deadlineNanos, controller) {
                val connection = connectionOpener.open(validated.url)
                if (!controller.attachConnection(connection)) {
                    throw controller.abortFailure()
                }

                val remainingMs = remainingMillis(deadlineNanos)
                if (remainingMs <= 0L) {
                    throw ProviderProtocolFailure(AdapterFailureCode.TIMEOUT)
                }

                connection.instanceFollowRedirects = false
                connection.useCaches = false
                connection.doInput = true
                connection.requestMethod = validated.method
                connection.connectTimeout = clampTimeout(config.connectTimeoutMillis, remainingMs)
                connection.readTimeout = clampTimeout(config.readTimeoutMillis, remainingMs)
                connection.setRequestProperty("Connection", "close")
                connection.setRequestProperty("Accept-Encoding", "identity")
                for ((name, value) in validated.headers) {
                    connection.setRequestProperty(name, value)
                }

                val bodyBytes = validated.bodyBytes
                if (bodyBytes != null) {
                    connection.doOutput = true
                    connection.setFixedLengthStreamingMode(bodyBytes.size)
                    connection.openOutputStream().use { out ->
                        out.write(bodyBytes)
                        out.flush()
                    }
                } else {
                    connection.doOutput = false
                }

                val status = connection.getResponseCode()
                if (status !in 200..599) {
                    throw ProviderProtocolFailure(AdapterFailureCode.NETWORK)
                }
                if (status in 300..399) {
                    throw ProviderProtocolFailure(AdapterFailureCode.NETWORK)
                }

                val headers = normalizeResponseHeaders(connection.getHeaderFields())
                if (hasOversizedContentLength(headers, config.maxResponseBytes)) {
                    throw ProviderProtocolFailure(AdapterFailureCode.INVALID_OUTPUT)
                }

                val stream = if (status >= 400) {
                    connection.openErrorStream()
                } else {
                    connection.openInputStream()
                }
                if (!controller.attachStream(stream)) {
                    throw controller.abortFailure()
                }

                AcquiredResponse(status = status, headers = headers, stream = stream)
            }

            if (!coroutineContext.isActive) {
                throw sanitizedCancellation()
            }

            val body = HttpsResponseBody(
                controller = controller,
                stream = acquired.stream,
                deadlineNanos = deadlineNanos,
                chunkSizeBytes = config.chunkSizeBytes,
                maxResponseBytes = config.maxResponseBytes,
            )
            handedOff = true
            return ProviderTransportResponse(
                status = acquired.status,
                headers = acquired.headers,
                body = body,
            )
        } finally {
            if (!handedOff) {
                controller.closeNow()
            }
        }
    }

    private inner class HttpsResponseBody(
        private val controller: ActiveAbortController,
        private val stream: InputStream?,
        private val deadlineNanos: Long,
        private val chunkSizeBytes: Int,
        private val maxResponseBytes: Int,
    ) : ProviderResponseBody {
        private val closed = AtomicBoolean(false)
        private var totalBytesRead = 0

        override suspend fun readChunk(): ByteArray? {
            if (!coroutineContext.isActive) {
                controller.abort(AbortReason.CANCELLED)
                throw sanitizedCancellation()
            }
            if (closed.get()) return null
            if (controller.isAborted()) throw controller.abortFailure()
            val activeStream = stream
            if (activeStream == null) {
                close()
                return null
            }

            val remainingBudget = maxResponseBytes - totalBytesRead
            val maxToRead = if (remainingBudget < chunkSizeBytes) {
                // Read at most one byte past the remaining budget to detect overflow without
                // buffering an unbounded response.
                remainingBudget + 1
            } else {
                chunkSizeBytes
            }

            val chunk = try {
                runAbortableIo(deadlineNanos, controller) {
                    val buffer = ByteArray(maxToRead)
                    val read = activeStream.read(buffer, 0, buffer.size)
                    when {
                        read < 0 -> null
                        read == buffer.size -> buffer
                        else -> buffer.copyOf(read)
                    }
                }
            } catch (failure: Exception) {
                // Abort-owned cleanups are already scheduled; close() is a no-op for them and the
                // deterministic close for a non-abort failure.
                close()
                throw failure
            }

            if (chunk == null) {
                close()
                return null
            }

            if (chunk.size > remainingBudget) {
                close()
                throw ProviderProtocolFailure(AdapterFailureCode.INVALID_OUTPUT)
            }
            totalBytesRead += chunk.size
            return chunk
        }

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            controller.closeNow()
        }
    }

    /**
     * Runs [block] on [ioDispatcher] and races it against caller cancellation and the remaining
     * wall-clock budget.
     *
     * The blocking call is never awaited after an abort: the coroutine is resumed by the cancelling
     * job or by [raceWorker]'s deadline watchdog, while the abandoned worker thread unwinds only
     * when `abort()` unblocks it. Cleanup for abort paths is scheduled on [cleanupExecutor];
     * non-abort failures leave deterministic cleanup to the caller.
     */
    private suspend fun <T> runAbortableIo(
        deadlineNanos: Long,
        controller: ActiveAbortController,
        block: () -> T,
    ): T {
        if (!coroutineContext.isActive) {
            controller.abort(AbortReason.CANCELLED)
            throw sanitizedCancellation()
        }
        if (controller.isAborted()) {
            throw controller.abortFailure()
        }
        val remainingMs = remainingMillis(deadlineNanos)
        if (remainingMs <= 0L) {
            controller.abort(AbortReason.DEADLINE)
            throw ProviderProtocolFailure(AdapterFailureCode.TIMEOUT)
        }

        return try {
            raceWorker(remainingMs, controller, block)
        } catch (_: CancellationException) {
            controller.abort(AbortReason.CANCELLED)
            throw sanitizedCancellation()
        } catch (_: SocketTimeoutException) {
            controller.abort(AbortReason.DEADLINE)
            if (!coroutineContext.isActive) {
                throw sanitizedCancellation()
            }
            throw ProviderProtocolFailure(AdapterFailureCode.TIMEOUT)
        } catch (failure: ProviderProtocolFailure) {
            if (!coroutineContext.isActive) {
                controller.abort(AbortReason.CANCELLED)
                throw sanitizedCancellation()
            }
            throw failure
        } catch (_: IOException) {
            throwTransportFailure(deadlineNanos, controller)
        } catch (_: Exception) {
            throwTransportFailure(deadlineNanos, controller)
        }
    }

    /**
     * Submits [block] to the I/O executor and completes the continuation with the first of: the
     * worker result, caller cancellation, or the wall-clock deadline.
     */
    private suspend fun <T> raceWorker(
        remainingMs: Long,
        controller: ActiveAbortController,
        block: () -> T,
    ): T = suspendCancellableCoroutine { continuation ->
        val settled = AtomicBoolean(false)

        val watchdog = deadlineScheduler.schedule(
            {
                if (settled.compareAndSet(false, true)) {
                    controller.abort(AbortReason.DEADLINE)
                    continuation.resumeWith(
                        Result.failure(ProviderProtocolFailure(AdapterFailureCode.TIMEOUT)),
                    )
                }
            },
            remainingMs,
            TimeUnit.MILLISECONDS,
        )

        continuation.invokeOnCancellation {
            watchdog.cancel(false)
            if (settled.compareAndSet(false, true)) {
                controller.abort(AbortReason.CANCELLED)
            }
        }

        val worker = Runnable {
            if (settled.get()) return@Runnable
            try {
                val value = block()
                if (settled.compareAndSet(false, true)) {
                    watchdog.cancel(false)
                    continuation.resumeWith(Result.success(value))
                }
            } catch (failure: Throwable) {
                if (settled.compareAndSet(false, true)) {
                    watchdog.cancel(false)
                    continuation.resumeWith(Result.failure(failure))
                } else if (failure is Error) {
                    throw failure
                }
            }
        }

        try {
            ioExecutor.execute(worker)
        } catch (_: RejectedExecutionException) {
            if (settled.compareAndSet(false, true)) {
                watchdog.cancel(false)
                continuation.resumeWith(
                    Result.failure(ProviderProtocolFailure(AdapterFailureCode.NETWORK)),
                )
            }
        }
    }

    /**
     * Normalizes a worker-thrown I/O failure and aborts when the deadline or caller cancellation
     * actually explains it. Re-checks state so a cancellation that raced the worker still surfaces
     * as a sanitized cancellation rather than a network error.
     */
    private suspend fun throwTransportFailure(
        deadlineNanos: Long,
        controller: ActiveAbortController,
    ): Nothing {
        if (!coroutineContext.isActive) {
            controller.abort(AbortReason.CANCELLED)
            throw sanitizedCancellation()
        }
        if (remainingMillis(deadlineNanos) <= 0L) {
            controller.abort(AbortReason.DEADLINE)
            throw controller.abortFailure()
        }
        throw ProviderProtocolFailure(AdapterFailureCode.NETWORK)
    }

    private fun remainingMillis(deadlineNanos: Long): Long {
        val remainingNanos = deadlineNanos - nanoTimeSource()
        if (remainingNanos <= 0L) return 0L
        return TimeUnit.NANOSECONDS.toMillis(remainingNanos).coerceAtLeast(1L)
    }

    private fun clampTimeout(configuredMillis: Int, remainingMillis: Long): Int {
        val clamped = minOf(configuredMillis.toLong(), remainingMillis)
        return clamped.coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
    }

    private fun normalizeResponseHeaders(raw: Map<String?, List<String>>): Map<String, String> {
        val merged = LinkedHashMap<String, MutableList<String>>()
        for ((key, values) in raw) {
            if (key == null || values.isEmpty()) continue
            val lower = key.lowercase(Locale.ROOT)
            merged.getOrPut(lower) { ArrayList(values.size) }.addAll(values)
        }
        val result = LinkedHashMap<String, String>(merged.size)
        for ((key, values) in merged) {
            result[key] = values.joinToString(", ")
        }
        return result
    }

    private fun hasOversizedContentLength(
        headers: Map<String, String>,
        maxBytes: Int,
    ): Boolean {
        val limitText = maxBytes.toString()
        val rawValue = headers["content-length"] ?: return false
        for (part in rawValue.split(',')) {
            val token = trimHttpOws(part)
            if (isDecimalExceedingLimit(token, limitText)) {
                return true
            }
        }
        return false
    }

    private fun trimHttpOws(value: String): String {
        var start = 0
        var end = value.length
        while (start < end && (value[start] == ' ' || value[start] == '\t')) {
            start += 1
        }
        while (end > start && (value[end - 1] == ' ' || value[end - 1] == '\t')) {
            end -= 1
        }
        return value.substring(start, end)
    }

    private fun isDecimalExceedingLimit(token: String, limitText: String): Boolean {
        if (token.isEmpty()) return false
        for (i in 0 until token.length) {
            if (token[i] !in '0'..'9') return false
        }
        val normalized = token.trimStart('0')
        if (normalized.isEmpty()) return false
        if (normalized.length != limitText.length) {
            return normalized.length > limitText.length
        }
        return normalized > limitText
    }
}

private const val CLEANUP_THREADS = 2
private const val CLEANUP_KEEP_ALIVE_SECONDS = 15L

private fun daemonThreadFactory(name: String): ThreadFactory = ThreadFactory { runnable ->
    Thread(runnable, name).apply {
        isDaemon = true
        priority = Thread.NORM_PRIORITY
    }
}

private fun sanitizedCancellation(): CancellationException = CancellationException("cancelled")

/**
 * Which watchdog caused an abort. Keeps the normalized failure deterministic: caller cancellation
 * always surfaces as a fresh sanitized [CancellationException], an expired hard deadline as a
 * [ProviderProtocolFailure] with [AdapterFailureCode.TIMEOUT].
 */
private enum class AbortReason { CANCELLED, DEADLINE }

/**
 * Thread-safe owner of the single connection and response stream one request has attached.
 *
 * Exactly one terminal transition can win, at most once: [abort] (asynchronous cleanup for
 * cancellation or a hard deadline) or [closeNow] (deterministic synchronous cleanup for normal
 * completion and non-abort failures). Because both transitions capture and clear the references
 * under the same lock that [attachConnection] and [attachStream] use, `closeQuietly(stream)` and
 * `disconnectQuietly(connection)` run at most once per attached resource.
 *
 * An attach that loses the race against a terminal transition never installs its resource: it hands
 * that resource to the same bounded cleanup pool instead, so an open-after-cancel or
 * open-after-timeout cannot leak a socket, and the late caller fails cleanly through
 * [abortFailure]. Cleanup for abort paths is never run on the cancelling thread or the watchdog.
 */
private class ActiveAbortController(
    private val cleanupExecutor: Executor,
) {
    private val lock = Any()
    private var completed = false
    private var abortReason: AbortReason? = null
    private var connection: HttpsConnection? = null
    private var stream: InputStream? = null

    /** Returns `false` when the controller already completed and the resource was disposed. */
    fun attachConnection(connection: HttpsConnection): Boolean {
        val attached = synchronized(lock) {
            if (completed) {
                false
            } else {
                this.connection = connection
                true
            }
        }
        if (!attached) {
            scheduleCleanup(stream = null, connection = connection)
        }
        return attached
    }

    /** Returns `false` when the controller already completed and the stream was disposed. */
    fun attachStream(stream: InputStream?): Boolean {
        val attached = synchronized(lock) {
            if (completed) {
                false
            } else {
                this.stream = stream
                true
            }
        }
        if (!attached) {
            scheduleCleanup(stream = stream, connection = null)
        }
        return attached
    }

    /** Idempotent abort: schedules close/disconnect at most once and never blocks the caller. */
    fun abort(reason: AbortReason): Boolean {
        val captured = synchronized(lock) {
            if (completed) return false
            completed = true
            abortReason = reason
            val resources = stream to connection
            stream = null
            connection = null
            resources
        }
        scheduleCleanup(captured.first, captured.second)
        return true
    }

    /** Idempotent deterministic cleanup for non-abort completion and failure paths. */
    fun closeNow(): Boolean {
        val captured = synchronized(lock) {
            if (completed) return false
            completed = true
            val resources = stream to connection
            stream = null
            connection = null
            resources
        }
        closeQuietly(captured.first)
        disconnectQuietly(captured.second)
        return true
    }

    fun isAborted(): Boolean = synchronized(lock) { abortReason != null }

    fun abortFailure(): Exception = synchronized(lock) {
        if (abortReason == AbortReason.DEADLINE) {
            ProviderProtocolFailure(AdapterFailureCode.TIMEOUT)
        } else {
            sanitizedCancellation()
        }
    }

    private fun scheduleCleanup(stream: InputStream?, connection: HttpsConnection?) {
        if (stream == null && connection == null) return
        val cleanup = Runnable {
            closeQuietly(stream)
            disconnectQuietly(connection)
        }
        try {
            cleanupExecutor.execute(cleanup)
        } catch (_: RejectedExecutionException) {
            // The executor has an unbounded queue and is never shut down; this defensive fallback
            // still keeps cleanup off the cancelling thread and still runs it once.
            Thread(cleanup, "leaf-https-cleanup-fallback").apply { isDaemon = true }.start()
        }
    }
}

private fun closeQuietly(stream: InputStream?) {
    if (stream == null) return
    try {
        stream.close()
    } catch (_: Exception) {
        // Non-masking safe close policy; JVM Errors are not caught.
    }
}

private fun disconnectQuietly(connection: HttpsConnection?) {
    if (connection == null) return
    try {
        connection.disconnect()
    } catch (_: Exception) {
        // Non-masking safe close policy; JVM Errors are not caught.
    }
}

private data class AcquiredResponse(
    val status: Int,
    val headers: Map<String, String>,
    val stream: InputStream?,
)
