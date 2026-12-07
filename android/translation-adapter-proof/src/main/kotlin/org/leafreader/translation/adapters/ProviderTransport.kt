package org.leafreader.translation.adapters

/** Redirect handling required of every adapter request. */
enum class RedirectPolicy(val wireValue: String) {
    /** Reject any redirect instead of following it off the fixed vendor host. */
    DENY("error"),
}

/**
 * A fully formatted vendor request.
 *
 * The URL always comes from a fixed adapter constant or the DeepL key-derived free/standard
 * host; callers cannot inject a host. Body is compact JSON text or `null` for text-free usage.
 */
data class ProviderRequest(
    val url: String,
    val method: String,
    val headers: Map<String, String>,
    val body: String?,
    val redirectPolicy: RedirectPolicy = RedirectPolicy.DENY,
) {
    override fun toString(): String =
        "ProviderRequest(method=$method, redirectPolicy=$redirectPolicy, headerCount=${headers.size}, hasBody=${body != null})"
}

/**
 * Streamed reply body. `readChunk` returns `null` at end of stream and may suspend.
 *
 * Implementations that hold underlying resources must override [close] so it is idempotent:
 * calling [close] more than once is a safe no-op. [TransportExecutor] always closes an acquired
 * response body in a `finally` block.
 */
interface ProviderResponseBody : AutoCloseable {
    suspend fun readChunk(): ByteArray?

    override fun close() {}
}

data class ProviderTransportResponse(
    val status: Int,
    val headers: Map<String, String> = emptyMap(),
    val body: ProviderResponseBody,
) {
    override fun toString(): String =
        "ProviderTransportResponse(status=$status, headerCount=${headers.size})"
}

/**
 * Injected HTTPS seam. The production Android transport (`A15`) owns TLS verification, redirect
 * denial, finite timeouts, byte caps, and socket cancellation; this proof owns the request
 * formatting, the bounded read/cap policy, and response classification above it.
 */
interface ProviderTransport {
    suspend fun execute(request: ProviderRequest): ProviderTransportResponse
}

/** Status plus decoded body text after bounded, strict-UTF-8 transport handling. */
internal data class ProviderReply(
    val status: Int,
    val body: String,
) {
    override fun toString(): String =
        "ProviderReply(status=$status, bodyLength=${body.length})"
}
