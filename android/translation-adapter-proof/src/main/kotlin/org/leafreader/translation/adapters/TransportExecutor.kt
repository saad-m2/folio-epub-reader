package org.leafreader.translation.adapters

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeout

/**
 * Executes one formatted request through [transport] while enforcing the adapter's bounded
 * transport policy:
 *
 * - pre-dispatch, post-suspend, and pre-mapping cancellation checks (context invalidation wins;
 *   structured coroutine cancellation propagates as a fresh sanitized [CancellationException]),
 * - one finite timeout covering headers and the streamed body,
 * - case-insensitive `Content-Length` preflight (including whitespace and values beyond
 *   [Long.MAX_VALUE]) and overflow-safe streamed byte cap,
 * - strict UTF-8 decoding,
 * - idempotent response-body cleanup in `finally` with a non-masking safe close policy that never
 *   swallows JVM [Error],
 * - privacy-safe normalization (no raw exception causes or suppressed exceptions leak).
 *
 * Transport faults (I/O exceptions, redirects refused by the transport, TLS failures) normalize
 * to [AdapterFailureCode.NETWORK]. Only [ProviderProtocolFailure], sanitized coroutine
 * cancellation, and JVM [Error] pass through un-normalized.
 */
internal class TransportExecutor(
    private val transport: ProviderTransport,
    private val limits: AdapterLimits,
) {
    suspend fun execute(
        request: ProviderRequest,
        context: ProviderRequestContext,
    ): ProviderReply {
        val callerContext = coroutineContext
        checkActive(context, callerContext)
        try {
            return withTimeout(limits.timeoutMillis) {
                val response = transport.execute(request)
                try {
                    checkActive(context, callerContext)
                    coroutineContext.ensureActive()
                    // A conforming transport refuses redirects itself. This guard keeps the bounded
                    // layer from ever parsing or following one if a transport misbehaves.
                    if (response.status in 300..399) {
                        throw ProviderProtocolFailure(AdapterFailureCode.NETWORK)
                    }
                    val bytes = readBoundedBody(response, context, callerContext)
                    checkActive(context, callerContext)
                    coroutineContext.ensureActive()
                    ProviderReply(status = response.status, body = decodeStrictUtf8(bytes))
                } finally {
                    closeBodySafely(response.body)
                }
            }
        } catch (failure: ProviderProtocolFailure) {
            checkActive(context, callerContext)
            throw failure
        } catch (_: TimeoutCancellationException) {
            checkActive(context, callerContext)
            throw ProviderProtocolFailure(AdapterFailureCode.TIMEOUT)
        } catch (_: CancellationException) {
            if (isContextInvalidated(context)) throw ProviderProtocolFailure(AdapterFailureCode.CANCELLED)
            throw sanitizedCancellation()
        } catch (_: Exception) {
            checkActive(context, callerContext)
            // Cause is intentionally dropped: it can carry request text, URLs, or credentials.
            throw ProviderProtocolFailure(AdapterFailureCode.NETWORK)
        }
    }

    private suspend fun readBoundedBody(
        response: ProviderTransportResponse,
        context: ProviderRequestContext,
        callerContext: CoroutineContext,
    ): ByteArray {
        if (hasOversizedContentLength(response.headers, limits.maxResponseBytes)) {
            throw ProviderProtocolFailure(AdapterFailureCode.INVALID_OUTPUT)
        }
        val collected = ByteArrayOutputStream()
        var total = 0
        while (true) {
            checkActive(context, callerContext)
            coroutineContext.ensureActive()
            val chunk = response.body.readChunk() ?: break
            checkActive(context, callerContext)
            coroutineContext.ensureActive()
            val remaining = limits.maxResponseBytes - total
            if (chunk.size > remaining) {
                throw ProviderProtocolFailure(AdapterFailureCode.INVALID_OUTPUT)
            }
            total += chunk.size
            if (chunk.isNotEmpty()) {
                collected.write(chunk)
            }
        }
        return collected.toByteArray()
    }

    private fun checkActive(
        context: ProviderRequestContext,
        callerContext: CoroutineContext,
    ) {
        if (isContextInvalidated(context)) throw ProviderProtocolFailure(AdapterFailureCode.CANCELLED)
        if (!callerContext.isActive) throw sanitizedCancellation()
    }

    private fun isContextInvalidated(context: ProviderRequestContext): Boolean =
        context.isCancelled || !context.isCurrent()

    private fun sanitizedCancellation(): CancellationException = CancellationException("cancelled")

    private fun closeBodySafely(body: ProviderResponseBody) {
        try {
            body.close()
        } catch (_: Exception) {
            // Non-masking safe close policy: never mask a primary outcome or failure, and never
            // attach raw close exceptions as suppressed causes. JVM Errors are not caught.
        }
    }

    private fun hasOversizedContentLength(
        headers: Map<String, String>,
        maxBytes: Int,
    ): Boolean {
        val limitText = maxBytes.toString()
        for ((name, rawValue) in headers) {
            if (!name.equals("content-length", ignoreCase = true)) continue
            for (part in rawValue.split(',')) {
                val token = trimHttpOws(part)
                if (isDecimalExceedingLimit(token, limitText)) {
                    return true
                }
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
        for (index in 0 until token.length) {
            val ch = token[index]
            if (ch !in '0'..'9') return false
        }
        val normalized = token.trimStart('0')
        if (normalized.isEmpty()) return false
        if (normalized.length != limitText.length) {
            return normalized.length > limitText.length
        }
        return normalized > limitText
    }

    private fun decodeStrictUtf8(bytes: ByteArray): String {
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return try {
            decoder.decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: CharacterCodingException) {
            throw ProviderProtocolFailure(AdapterFailureCode.INVALID_OUTPUT)
        }
    }
}
