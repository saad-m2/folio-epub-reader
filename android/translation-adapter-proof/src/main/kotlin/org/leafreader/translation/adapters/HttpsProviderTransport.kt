package org.leafreader.translation.adapters

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.SocketTimeoutException
import java.net.URL
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.HttpsURLConnection
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeout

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
 * - Finite connect and read socket timeouts, plus an overall budget used to clamp them. The clamped
 *   socket read timeout bounds a single stalled platform read; the overall budget is not a hard
 *   wall for a slow-drip peer that keeps every read under its timeout.
 * - Bounded streamed response chunks with `Content-Length` preflight, downstream byte cap, and
 *   idempotent deterministic close/disconnect.
 * - Best-effort coroutine cancellation: `withTimeout` plus `runInterruptible` interrupt the worker
 *   thread and run cleanup after the blocking call returns. Thread interruption does not reliably
 *   unblock native TLS/socket reads (measured on JDK 21/Windows: a stalled handshake ignored
 *   interruption until its socket read timeout or the peer closed it), so cancellation of genuinely
 *   blocked native I/O is best effort. DNS and successive connection phases can overrun the budget.
 *   Cleanup itself is synchronous on the caller's context; a production transport must not run
 *   close/disconnect on a timer or UI thread without bounding or offloading it. The controlled
 *   [HttpsConnection] seam remains the testable JVM boundary; the production abort/watchdog decision
 *   is still open.
 * - Privacy-safe failures: raw exception causes, URLs, credentials, and payloads are never retained.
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

    override suspend fun execute(request: ProviderRequest): ProviderTransportResponse {
        coroutineContext.ensureActive()
        val validated = VendorEndpointPolicy.validate(request)
        val deadlineNanos = nanoTimeSource() + TimeUnit.MILLISECONDS.toNanos(config.overallTimeoutMillis)

        val connectionRef = AtomicReference<HttpsConnection?>(null)
        val responseStreamRef = AtomicReference<InputStream?>(null)
        val closedBeforeHandOff = AtomicBoolean(false)
        var ownershipTransferred = false

        fun abortBeforeHandOff() {
            if (ownershipTransferred) return
            if (!closedBeforeHandOff.compareAndSet(false, true)) return
            closeQuietly(responseStreamRef.get())
            disconnectQuietly(connectionRef.get())
        }

        try {
            val acquired = runCancellableIo(
                deadlineNanos = deadlineNanos,
                onAbort = ::abortBeforeHandOff,
            ) {
                val conn = connectionOpener.open(validated.url)
                connectionRef.set(conn)
                if (closedBeforeHandOff.get()) {
                    disconnectQuietly(conn)
                    throw sanitizedCancellation()
                }

                val remainingMs = remainingMillis(deadlineNanos)
                if (remainingMs <= 0L) {
                    throw ProviderProtocolFailure(AdapterFailureCode.TIMEOUT)
                }

                conn.instanceFollowRedirects = false
                conn.useCaches = false
                conn.doInput = true
                conn.requestMethod = validated.method
                conn.connectTimeout = clampTimeout(config.connectTimeoutMillis, remainingMs)
                conn.readTimeout = clampTimeout(config.readTimeoutMillis, remainingMs)
                conn.setRequestProperty("Connection", "close")
                conn.setRequestProperty("Accept-Encoding", "identity")
                for ((name, value) in validated.headers) {
                    conn.setRequestProperty(name, value)
                }

                val bodyBytes = validated.bodyBytes
                if (bodyBytes != null) {
                    conn.doOutput = true
                    conn.setFixedLengthStreamingMode(bodyBytes.size)
                    conn.openOutputStream().use { out ->
                        out.write(bodyBytes)
                        out.flush()
                    }
                } else {
                    conn.doOutput = false
                }

                val status = conn.getResponseCode()
                if (status !in 200..599) {
                    throw ProviderProtocolFailure(AdapterFailureCode.NETWORK)
                }
                if (status in 300..399) {
                    throw ProviderProtocolFailure(AdapterFailureCode.NETWORK)
                }

                val headers = normalizeResponseHeaders(conn.getHeaderFields())
                if (hasOversizedContentLength(headers, config.maxResponseBytes)) {
                    throw ProviderProtocolFailure(AdapterFailureCode.INVALID_OUTPUT)
                }

                val stream = if (status >= 400) {
                    conn.openErrorStream()
                } else {
                    conn.openInputStream()
                }
                responseStreamRef.set(stream)
                if (closedBeforeHandOff.get()) {
                    closeQuietly(stream)
                    disconnectQuietly(conn)
                    throw sanitizedCancellation()
                }

                Triple(conn, status, Pair(headers, stream))
            }

            if (!coroutineContext.isActive) {
                throw sanitizedCancellation()
            }
            val (conn, status, headersAndStream) = acquired
            val (headers, stream) = headersAndStream
            val body = HttpsResponseBody(
                connection = conn,
                stream = stream,
                deadlineNanos = deadlineNanos,
                chunkSizeBytes = config.chunkSizeBytes,
                maxResponseBytes = config.maxResponseBytes,
            )
            ownershipTransferred = true
            return ProviderTransportResponse(
                status = status,
                headers = headers,
                body = body,
            )
        } finally {
            if (!ownershipTransferred) {
                abortBeforeHandOff()
            }
        }
    }

    private inner class HttpsResponseBody(
        private val connection: HttpsConnection,
        private val stream: InputStream?,
        private val deadlineNanos: Long,
        private val chunkSizeBytes: Int,
        private val maxResponseBytes: Int,
    ) : ProviderResponseBody {
        private val closed = AtomicBoolean(false)
        private var totalBytesRead = 0

        override suspend fun readChunk(): ByteArray? {
            coroutineContext.ensureActive()
            if (closed.get()) return null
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

            val chunk = runCancellableIo(
                deadlineNanos = deadlineNanos,
                onAbort = ::close,
            ) {
                val buffer = ByteArray(maxToRead)
                val read = activeStream.read(buffer, 0, buffer.size)
                if (read < 0) {
                    null
                } else if (read == buffer.size) {
                    buffer
                } else {
                    buffer.copyOf(read)
                }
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
            closeQuietly(stream)
            disconnectQuietly(connection)
        }
    }

    /**
     * Runs [block] on [ioDispatcher] under the remaining budget.
     *
     * `withTimeout` cancels the child and `runInterruptible` interrupts the worker, but a native
     * socket read that ignores interruption only returns when its socket read timeout or the peer
     * unblocks it. The `catch` cleanup therefore runs *after* the blocking call returns; this is
     * deterministic cleanup, not a prompt native-I/O cancellation or a hard wall-clock deadline.
     * The controlled [HttpsConnection] seam is the JVM-testable boundary; the production abort
     * mechanism remains an open decision.
     */
    private suspend fun <T> runCancellableIo(
        deadlineNanos: Long,
        onAbort: () -> Unit,
        block: () -> T,
    ): T {
        coroutineContext.ensureActive()
        val remainingMs = remainingMillis(deadlineNanos)
        if (remainingMs <= 0L) {
            onAbort()
            throw ProviderProtocolFailure(AdapterFailureCode.TIMEOUT)
        }

        return try {
            withTimeout(remainingMs) {
                runInterruptible(ioDispatcher, block)
            }
        } catch (_: TimeoutCancellationException) {
            onAbort()
            if (!coroutineContext.isActive) {
                throw sanitizedCancellation()
            }
            throw ProviderProtocolFailure(AdapterFailureCode.TIMEOUT)
        } catch (_: CancellationException) {
            onAbort()
            throw sanitizedCancellation()
        } catch (_: SocketTimeoutException) {
            onAbort()
            if (!coroutineContext.isActive) {
                throw sanitizedCancellation()
            }
            throw ProviderProtocolFailure(AdapterFailureCode.TIMEOUT)
        } catch (failure: ProviderProtocolFailure) {
            onAbort()
            throw failure
        } catch (failure: IOException) {
            onAbort()
            if (!coroutineContext.isActive) {
                throw sanitizedCancellation()
            }
            if (remainingMillis(deadlineNanos) <= 0L) {
                throw ProviderProtocolFailure(AdapterFailureCode.TIMEOUT)
            }
            throw ProviderProtocolFailure(AdapterFailureCode.NETWORK)
        } catch (failure: Exception) {
            onAbort()
            if (!coroutineContext.isActive) {
                throw sanitizedCancellation()
            }
            throw ProviderProtocolFailure(AdapterFailureCode.NETWORK)
        }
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

    private fun sanitizedCancellation(): CancellationException = CancellationException("cancelled")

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
}
