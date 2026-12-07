package org.leafreader.translation.adapters

import com.google.gson.Gson
import com.google.gson.JsonObject
import java.io.IOException
import java.nio.charset.StandardCharsets
import kotlinx.coroutines.awaitCancellation

/**
 * Scripted fake transport for the shared fixtures.
 *
 * It records every request (so exact request counts and no-silent-retry assertions are possible)
 * and replays HTTP-like replies or one of the transport faults the protocol fixture names:
 * `network`, `stall`, `stalled-body`, and `oversized-stream`.
 *
 * This is a controlled fake only. It does not model TLS, sockets, proxies, or vendor behavior.
 */
internal class ScriptedTransport(
    private val script: List<FakeTransportResponse>,
    private val onRequest: ((Int) -> Unit)? = null,
) : ProviderTransport {
    val requests: MutableList<ProviderRequest> = mutableListOf()
    private var index = 0

    override suspend fun execute(request: ProviderRequest): ProviderTransportResponse {
        requests += request
        val response = script.getOrNull(index)
            ?: throw AssertionError("Unexpected transport call #${requests.size}: the script is exhausted")
        index += 1
        onRequest?.invoke(index)
        return response.toTransportResponse()
    }
}

internal sealed interface FakeTransportResponse {
    data class Http(
        val status: Int,
        val body: ByteArray,
        val contentLength: Long? = body.size.toLong(),
    ) : FakeTransportResponse

    data object NetworkFailure : FakeTransportResponse

    data object Stall : FakeTransportResponse

    data object StalledBody : FakeTransportResponse

    data object OversizedStream : FakeTransportResponse

    suspend fun toTransportResponse(): ProviderTransportResponse = when (this) {
        is Http -> ProviderTransportResponse(
            status = status,
            headers = contentLength?.let { mapOf("content-length" to it.toString()) }.orEmpty(),
            body = ByteArrayBody(body),
        )

        NetworkFailure -> throw IOException("synthetic transport failure")
        Stall -> awaitCancellation()
        StalledBody -> ProviderTransportResponse(
            status = 200,
            body = object : ProviderResponseBody {
                override suspend fun readChunk(): ByteArray? = awaitCancellation()
            },
        )
        // No Content-Length on purpose: the byte cap must come from the stream itself.
        OversizedStream -> ProviderTransportResponse(
            status = 200,
            body = object : ProviderResponseBody {
                private var remainingChunks = 40

                override suspend fun readChunk(): ByteArray? {
                    if (remainingChunks == 0) return null
                    remainingChunks -= 1
                    return ByteArray(8 * 1024)
                }
            },
        )
    }
}

private class ByteArrayBody(
    private val bytes: ByteArray,
) : ProviderResponseBody {
    private var sent = false
    private var closed = false

    override suspend fun readChunk(): ByteArray? {
        if (closed || sent) return null
        sent = true
        return bytes
    }

    override fun close() {
        closed = true
    }
}

/** Reply body helper for local controlled tests. */
internal fun responseBody(bytes: ByteArray): ProviderResponseBody = ByteArrayBody(bytes)

/** HTTP-like reply helper for local controlled tests. */
internal fun httpResponse(
    status: Int,
    body: String,
    headers: Map<String, String>? = null,
): ProviderTransportResponse {
    val bytes = body.toByteArray(StandardCharsets.UTF_8)
    return ProviderTransportResponse(
        status = status,
        headers = headers ?: mapOf("content-length" to bytes.size.toString()),
        body = ByteArrayBody(bytes),
    )
}


/** Builds a fake reply from one `responses` entry of either shared fixture. */
internal fun parseFakeTransportResponse(gson: Gson, element: JsonObject): FakeTransportResponse {
    element.optString("transport")?.let { transport ->
        return when (transport) {
            "network" -> FakeTransportResponse.NetworkFailure
            "stall" -> FakeTransportResponse.Stall
            "stalled-body" -> FakeTransportResponse.StalledBody
            "oversized-stream" -> FakeTransportResponse.OversizedStream
            else -> throw AssertionError("Unknown fixture transport fault: $transport")
        }
    }

    val status = element.optInt("status")
        ?: throw AssertionError("Fixture response declares neither transport nor status: $element")
    val body = when {
        element.has("json") -> gson.toJson(element.get("json")).toByteArray(StandardCharsets.UTF_8)
        element.has("raw") -> requireNotNull(element.optString("raw")).toByteArray(StandardCharsets.UTF_8)
        element.has("bytes") -> {
            val array = requireNotNull(element.array("bytes"))
            ByteArray(array.size()) { i -> array[i].asInt.toByte() }
        }
        else -> ByteArray(0)
    }
    return FakeTransportResponse.Http(status = status, body = body)
}
