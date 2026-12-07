package org.leafreader.translation.adapters

import java.net.URI
import java.net.URISyntaxException
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.Locale

/**
 * Validated vendor request ready for HTTPS dispatch.
 *
 * Redacts [toString] so URLs, headers, and request bodies are never exposed in logs or diagnostics.
 */
internal class ValidatedVendorRequest(
    val url: URL,
    val method: String,
    val headers: Map<String, String>,
    val bodyBytes: ByteArray?,
) {
    override fun toString(): String =
        "ValidatedVendorRequest(method=$method, headerCount=${headers.size}, bodyBytes=${bodyBytes?.size ?: 0})"
}

/**
 * Defense-in-depth allowlist for all fixed cloud translation vendor endpoints.
 *
 * Enforces HTTPS-only scheme, exact fixed vendor hostnames (with no userinfo, fragment, or
 * non-default port), exact raw paths and queries, allowed HTTP methods, body presence, redirect
 * denial, and strict header syntax before any socket or connection is opened.
 */
internal object VendorEndpointPolicy {
    private data class AllowedEndpoint(
        val method: String,
        val host: String,
        val rawPath: String,
        val rawQuery: String?,
        val requiresBody: Boolean,
    )

    private val ALLOWED_ENDPOINTS: List<AllowedEndpoint> = listOf(
        // Microsoft Translator
        AllowedEndpoint(
            method = "POST",
            host = "api.cognitive.microsofttranslator.com",
            rawPath = "/translate",
            rawQuery = "api-version=3.0&from=de&to=en&textType=plain",
            requiresBody = true,
        ),
        // DeepL Free
        AllowedEndpoint(
            method = "POST",
            host = "api-free.deepl.com",
            rawPath = "/v2/translate",
            rawQuery = null,
            requiresBody = true,
        ),
        AllowedEndpoint(
            method = "GET",
            host = "api-free.deepl.com",
            rawPath = "/v2/usage",
            rawQuery = null,
            requiresBody = false,
        ),
        // DeepL Standard
        AllowedEndpoint(
            method = "POST",
            host = "api.deepl.com",
            rawPath = "/v2/translate",
            rawQuery = null,
            requiresBody = true,
        ),
        AllowedEndpoint(
            method = "GET",
            host = "api.deepl.com",
            rawPath = "/v2/usage",
            rawQuery = null,
            requiresBody = false,
        ),
        // ZPK
        AllowedEndpoint(
            method = "POST",
            host = "zpk.systems",
            rawPath = "/api/translate/text",
            rawQuery = null,
            requiresBody = true,
        ),
        // Lara Translate v2
        AllowedEndpoint(
            method = "POST",
            host = "api.laratranslate.com",
            rawPath = "/v2/auth",
            rawQuery = null,
            requiresBody = true,
        ),
        AllowedEndpoint(
            method = "POST",
            host = "api.laratranslate.com",
            rawPath = "/v2/translate",
            rawQuery = null,
            requiresBody = true,
        ),
        // Traduck
        AllowedEndpoint(
            method = "POST",
            host = "traduck.com",
            rawPath = "/api/v1/translate",
            rawQuery = null,
            requiresBody = true,
        ),
    )

    private val FORBIDDEN_HEADER_NAMES: Set<String> = setOf(
        "host",
        "content-length",
        "transfer-encoding",
        "connection",
        "proxy-authorization",
        "proxy-connection",
        "te",
        "upgrade",
        "trailer",
        "accept-encoding",
    )

    fun validate(request: ProviderRequest): ValidatedVendorRequest {
        if (request.redirectPolicy != RedirectPolicy.DENY) {
            throw ProviderProtocolFailure(AdapterFailureCode.INVALID_REQUEST)
        }

        val uri = parseStrictUri(request.url)
        if (!uri.isAbsolute || uri.isOpaque) {
            throw ProviderProtocolFailure(AdapterFailureCode.INVALID_REQUEST)
        }
        if (uri.scheme != "https") {
            throw ProviderProtocolFailure(AdapterFailureCode.INVALID_REQUEST)
        }
        if (uri.rawUserInfo != null || uri.rawFragment != null) {
            throw ProviderProtocolFailure(AdapterFailureCode.INVALID_REQUEST)
        }
        if (uri.port != -1 && uri.port != 443) {
            throw ProviderProtocolFailure(AdapterFailureCode.INVALID_REQUEST)
        }

        val host = uri.host ?: throw ProviderProtocolFailure(AdapterFailureCode.INVALID_REQUEST)
        val rawAuthority = uri.rawAuthority ?: throw ProviderProtocolFailure(AdapterFailureCode.INVALID_REQUEST)
        if (rawAuthority != host && rawAuthority != "$host:443") {
            throw ProviderProtocolFailure(AdapterFailureCode.INVALID_REQUEST)
        }

        val endpoint = ALLOWED_ENDPOINTS.firstOrNull { candidate ->
            candidate.method == request.method &&
                candidate.host == host &&
                candidate.rawPath == uri.rawPath &&
                candidate.rawQuery == uri.rawQuery
        } ?: throw ProviderProtocolFailure(AdapterFailureCode.INVALID_REQUEST)

        if (endpoint.requiresBody && request.body == null) {
            throw ProviderProtocolFailure(AdapterFailureCode.INVALID_REQUEST)
        }
        if (!endpoint.requiresBody && request.body != null) {
            throw ProviderProtocolFailure(AdapterFailureCode.INVALID_REQUEST)
        }

        val validatedHeaders = validateHeaders(request.headers)
        val url = try {
            uri.toURL()
        } catch (_: Exception) {
            throw ProviderProtocolFailure(AdapterFailureCode.INVALID_REQUEST)
        }

        val bodyBytes = request.body?.toByteArray(StandardCharsets.UTF_8)
        return ValidatedVendorRequest(
            url = url,
            method = endpoint.method,
            headers = validatedHeaders,
            bodyBytes = bodyBytes,
        )
    }

    private fun parseStrictUri(rawUrl: String): URI {
        if (rawUrl.isEmpty() || rawUrl.any { it.code <= 0x20 || it.code == 0x7F }) {
            throw ProviderProtocolFailure(AdapterFailureCode.INVALID_REQUEST)
        }
        return try {
            URI(rawUrl)
        } catch (_: URISyntaxException) {
            throw ProviderProtocolFailure(AdapterFailureCode.INVALID_REQUEST)
        }
    }

    private fun validateHeaders(headers: Map<String, String>): Map<String, String> {
        val seenLowerNames = HashSet<String>(headers.size)
        val result = LinkedHashMap<String, String>(headers.size)
        for ((name, value) in headers) {
            if (!isValidHeaderName(name) || !isValidHeaderValue(value)) {
                throw ProviderProtocolFailure(AdapterFailureCode.INVALID_REQUEST)
            }
            val lower = name.lowercase(Locale.ROOT)
            if (lower in FORBIDDEN_HEADER_NAMES || !seenLowerNames.add(lower)) {
                throw ProviderProtocolFailure(AdapterFailureCode.INVALID_REQUEST)
            }
            result[name] = value
        }
        return result
    }

    private fun isValidHeaderName(name: String): Boolean {
        if (name.isEmpty()) return false
        for (i in 0 until name.length) {
            val ch = name[i]
            val valid = (ch in 'A'..'Z') ||
                (ch in 'a'..'z') ||
                (ch in '0'..'9') ||
                ch in "!#$%&'*+-.^_`|~"
            if (!valid) return false
        }
        return true
    }

    private fun isValidHeaderValue(value: String): Boolean {
        for (i in 0 until value.length) {
            val code = value[i].code
            if (code == 0x09) continue
            if (code < 0x20 || code == 0x7F) return false
        }
        return true
    }
}
