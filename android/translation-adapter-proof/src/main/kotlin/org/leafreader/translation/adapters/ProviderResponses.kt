package org.leafreader.translation.adapters

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.StringReader
import java.util.Locale

/**
 * Pure response classification for all five cloud translation adapters:
 * Microsoft Translator, DeepL, ZPK, Lara Translate, and Traduck.
 *
 * Every function takes an already bounded, decoded [ProviderReply] and either returns a normalized
 * value or throws [ProviderProtocolFailure] (or internal [UnclearProviderFailure] for ZPK/Lara
 * translation-stage ambiguous failures). No I/O, logging, credentials, or selection text is
 * involved. Classification matches `src/main/cloud-adapters.ts` exactly.
 */
internal class UnclearProviderFailure : Exception(AdapterFailureCode.SERVICE_ERROR.wireId)
internal object MicrosoftResponses {
    fun translate(reply: ProviderReply, limits: AdapterLimits): AdapterTranslation {
        if (reply.status !in 200..299) {
            val errorCode = (parseJson(reply.body) as? JsonObject)
                ?.get("error")
                ?.let { if (it.isJsonObject) it.asJsonObject.get("code") else null }
            if (reply.status == 403 && isNumeric(errorCode, 403001.0)) {
                throw ProviderProtocolFailure(AdapterFailureCode.EXHAUSTED)
            }
            if (reply.status == 401 || reply.status == 403) {
                throw ProviderProtocolFailure(AdapterFailureCode.AUTHENTICATION)
            }
            if (reply.status == 429) {
                throw ProviderProtocolFailure(AdapterFailureCode.RATE_LIMITED)
            }
            // Microsoft has no unclear-failure diagnostic: every other status is a service error.
            throw ProviderProtocolFailure(AdapterFailureCode.SERVICE_ERROR)
        }

        val root = parseJson(reply.body) as? JsonArray
            ?: throw ProviderProtocolFailure(AdapterFailureCode.INVALID_OUTPUT)
        if (root.size() != 1) throw ProviderProtocolFailure(AdapterFailureCode.INVALID_OUTPUT)
        val item = root[0] as? JsonObject
            ?: throw ProviderProtocolFailure(AdapterFailureCode.INVALID_OUTPUT)
        val translations = item.get("translations") as? JsonArray
            ?: throw ProviderProtocolFailure(AdapterFailureCode.INVALID_OUTPUT)
        if (translations.size() != 1) throw ProviderProtocolFailure(AdapterFailureCode.INVALID_OUTPUT)
        val translation = translations[0] as? JsonObject
            ?: throw ProviderProtocolFailure(AdapterFailureCode.INVALID_OUTPUT)
        if (!isEnglish(translation.get("to"))) {
            throw ProviderProtocolFailure(AdapterFailureCode.INVALID_OUTPUT)
        }
        return sanitizeText(translation.get("text"), limits)
    }
}

internal object DeepLResponses {
    fun translate(reply: ProviderReply, limits: AdapterLimits): AdapterTranslation {
        val data = checkedObject(reply)
        val translations = data.get("translations") as? JsonArray
            ?: throw ProviderProtocolFailure(AdapterFailureCode.INVALID_OUTPUT)
        if (translations.size() != 1) throw ProviderProtocolFailure(AdapterFailureCode.INVALID_OUTPUT)
        val translation = translations[0] as? JsonObject
            ?: throw ProviderProtocolFailure(AdapterFailureCode.INVALID_OUTPUT)
        return sanitizeText(translation.get("text"), limits)
    }

    /**
     * DeepL usage is text-free and reports availability, not translation success.
     * No calendar reset is inferred: the Developer allowance does not renew.
     */
    fun usage(reply: ProviderReply): ProviderAvailabilityState {
        val data = checkedObject(reply)
        val characterCount = finiteNonNegative(data.get("character_count"))
        val characterLimit = finiteNonNegative(data.get("character_limit"))
        if (characterCount == null || characterLimit == null) {
            return ProviderAvailabilityState.UNKNOWN
        }
        if (characterCount >= characterLimit) return ProviderAvailabilityState.EXHAUSTED

        val keyQuotaPresent = data.has("api_key_character_count") ||
            data.has("api_key_character_limit")
        if (keyQuotaPresent) {
            val keyCount = finiteNonNegative(data.get("api_key_character_count"))
            val keyLimit = finiteNonNegative(data.get("api_key_character_limit"))
            if (keyCount == null || keyLimit == null) return ProviderAvailabilityState.UNKNOWN
            if (keyCount >= keyLimit) return ProviderAvailabilityState.EXHAUSTED
        }
        return ProviderAvailabilityState.AVAILABLE
    }

    private fun checkedObject(reply: ProviderReply): JsonObject {
        when (reply.status) {
            456 -> throw ProviderProtocolFailure(AdapterFailureCode.EXHAUSTED)
            429, 529 -> throw ProviderProtocolFailure(AdapterFailureCode.RATE_LIMITED)
            401, 403 -> throw ProviderProtocolFailure(AdapterFailureCode.AUTHENTICATION)
        }
        if (reply.status !in 200..299) {
            throw ProviderProtocolFailure(AdapterFailureCode.SERVICE_ERROR)
        }
        return parseJson(reply.body) as? JsonObject
            ?: throw ProviderProtocolFailure(AdapterFailureCode.INVALID_OUTPUT)
    }
}

internal object ZpkResponses {
    private val AUTH_ERROR_CODES = Regex(
        "^(INVALID_API_KEY|INVALID_APPLICATION_ID|AUTHENTICATION_FAILED|UNAUTHORIZED|ACCESS_DENIED)$",
    )
    private val RATE_LIMIT_ERROR_CODES = Regex(
        "^(RATE_LIMITED|RATE_LIMIT_EXCEEDED|TOO_MANY_REQUESTS)$",
    )
    private val INVALID_REQUEST_ERROR_CODES = Regex(
        "^(MISSING_REQUIRED_PARAMETER|INVALID_PARAMETER|INVALID_LANGUAGE|TEXT_TOO_LONG)$",
    )

    fun translate(reply: ProviderReply, limits: AdapterLimits): AdapterTranslation {
        val parsed = parseJson(reply.body)
        if (parsed is JsonObject && isBoolean(parsed.get("success"), false)) {
            explicitZpkError(parsed)?.let { throw ProviderProtocolFailure(it) }
        }
        val data = checkNewProviderReply(reply.status, parsed, allowUnclear = true)
        if (isBoolean(data.get("success"), false)) {
            throw UnclearProviderFailure()
        }
        if (!isBoolean(data.get("success"), true)) {
            throw ProviderProtocolFailure(AdapterFailureCode.INVALID_OUTPUT)
        }
        val results = data.get("results") as? JsonArray
            ?: throw ProviderProtocolFailure(AdapterFailureCode.INVALID_OUTPUT)
        if (results.size() != 1) throw ProviderProtocolFailure(AdapterFailureCode.INVALID_OUTPUT)
        val first = results[0] as? JsonObject
            ?: throw ProviderProtocolFailure(AdapterFailureCode.INVALID_OUTPUT)
        val translations = first.get("translations") as? JsonObject
            ?: throw ProviderProtocolFailure(AdapterFailureCode.INVALID_OUTPUT)
        return sanitizeText(translations.get("en"), limits)
    }

    private fun explicitZpkError(data: JsonObject): AdapterFailureCode? {
        val errors = data.get("errors") as? JsonArray ?: return null
        val codes = buildList {
            for (element in errors) {
                val error = element as? JsonObject ?: continue
                val raw = error.get("id")?.takeIf { !it.isJsonNull }
                    ?: error.get("code")?.takeIf { !it.isJsonNull }
                val code = if (raw != null && raw.isJsonPrimitive) {
                    raw.asString.uppercase(Locale.ROOT)
                } else {
                    ""
                }
                add(code)
            }
        }
        if (codes.any { AUTH_ERROR_CODES.matches(it) }) return AdapterFailureCode.AUTHENTICATION
        if (codes.any { RATE_LIMIT_ERROR_CODES.matches(it) }) return AdapterFailureCode.RATE_LIMITED
        if (codes.any { INVALID_REQUEST_ERROR_CODES.matches(it) }) return AdapterFailureCode.INVALID_REQUEST
        return null
    }
}

internal object LaraResponses {
    private const val MAX_TOKEN_LENGTH = 16_384
    private val FORBIDDEN_TOKEN_CHARS = Regex("[\\s\\x00-\\x1F\\x7F]")
    private val LINE_BREAK = Regex("\r?\n")

    /**
     * Classifies `/v2/auth`. Unclear auth-stage failures always become `service_error` and never
     * authorize a translation diagnostic or inferred exhaustion.
     */
    fun auth(reply: ProviderReply): String {
        val parsed = parseJson(reply.body)
        val data = checkNewProviderReply(reply.status, parsed, allowUnclear = false)
        val tokenElement = data.get("token")
        if (tokenElement == null || !tokenElement.isJsonPrimitive || !tokenElement.asJsonPrimitive.isString) {
            throw ProviderProtocolFailure(AdapterFailureCode.INVALID_OUTPUT)
        }
        val token = tokenElement.asString
        if (token.isEmpty() || token.length > MAX_TOKEN_LENGTH || FORBIDDEN_TOKEN_CHARS.containsMatchIn(token)) {
            throw ProviderProtocolFailure(AdapterFailureCode.INVALID_OUTPUT)
        }
        return token
    }

    /**
     * Classifies `/v2/translate`, including NDJSON streaming frames on HTTP 2xx replies.
     */
    fun translate(reply: ProviderReply, limits: AdapterLimits): AdapterTranslation {
        if (reply.status !in 200..299) {
            checkNewProviderReply(reply.status, parseJson(reply.body), allowUnclear = true)
        }
        val frames = parseNdjsonFrames(reply.body)
        if (frames.isEmpty()) {
            throw ProviderProtocolFailure(AdapterFailureCode.INVALID_OUTPUT)
        }
        for (frame in frames) {
            if (frame !is JsonObject) {
                throw ProviderProtocolFailure(AdapterFailureCode.INVALID_OUTPUT)
            }
            val frameStatusElement = frame.get("status")
            if (frameStatusElement != null &&
                frameStatusElement.isJsonPrimitive &&
                frameStatusElement.asJsonPrimitive.isNumber
            ) {
                val numericStatus = frameStatusElement.asDouble
                if (numericStatus < 200.0 || numericStatus >= 300.0) {
                    val effectiveStatus = if (
                        numericStatus % 1.0 == 0.0 &&
                        numericStatus >= Int.MIN_VALUE.toDouble() &&
                        numericStatus <= Int.MAX_VALUE.toDouble()
                    ) {
                        numericStatus.toInt()
                    } else {
                        -1
                    }
                    val effectiveData = frame.get("data")?.takeIf { !it.isJsonNull } ?: frame
                    checkNewProviderReply(effectiveStatus, effectiveData, allowUnclear = true)
                }
            }
        }
        val last = frames.last() as JsonObject
        val payload = last.get("data")?.takeIf { !it.isJsonNull } ?: last
        val data = checkNewProviderReply(reply.status, payload, allowUnclear = true)
        return sanitizeText(data.get("translation"), limits)
    }

    private fun parseNdjsonFrames(raw: String): List<JsonElement> {
        val single = parseJson(raw)
        if (single != null) {
            return if (single is JsonArray) single.toList() else listOf(single)
        }
        val nonBlankLines = raw.split(LINE_BREAK).filter { it.isNotBlank() }
        if (nonBlankLines.isEmpty()) return emptyList()
        val parsed = ArrayList<JsonElement>(nonBlankLines.size)
        for (line in nonBlankLines) {
            val element = parseJson(line) ?: return emptyList()
            parsed += element
        }
        return parsed
    }
}

internal object TraduckResponses {
    fun translate(reply: ProviderReply, limits: AdapterLimits): AdapterTranslation {
        val parsed = parseJson(reply.body)
        if (reply.status == 429 && isQuotaExceeded(parsed)) {
            throw ProviderProtocolFailure(AdapterFailureCode.EXHAUSTED)
        }
        val data = checkNewProviderReply(reply.status, parsed, allowUnclear = false)
        return sanitizeText(data.get("translation"), limits)
    }

    private fun isQuotaExceeded(parsed: JsonElement?): Boolean {
        val error = (parsed as? JsonObject)?.get("error") as? JsonObject ?: return false
        val code = error.get("code") ?: return false
        return code.isJsonPrimitive && code.asJsonPrimitive.isString && code.asString == "quota_exceeded"
    }
}

private fun checkNewProviderReply(
    status: Int,
    data: JsonElement?,
    allowUnclear: Boolean,
): JsonObject {
    when (status) {
        401, 403 -> throw ProviderProtocolFailure(AdapterFailureCode.AUTHENTICATION)
        429 -> throw ProviderProtocolFailure(AdapterFailureCode.RATE_LIMITED)
        408, 504 -> throw ProviderProtocolFailure(AdapterFailureCode.TIMEOUT)
        400, 404, 405, 413, 415, 422 -> throw ProviderProtocolFailure(AdapterFailureCode.INVALID_REQUEST)
        502, 503 -> throw ProviderProtocolFailure(AdapterFailureCode.SERVICE_ERROR)
    }
    if (status !in 200..299) {
        if (allowUnclear) {
            throw UnclearProviderFailure()
        }
        throw ProviderProtocolFailure(AdapterFailureCode.SERVICE_ERROR)
    }
    return data as? JsonObject ?: throw ProviderProtocolFailure(AdapterFailureCode.INVALID_OUTPUT)
}

private val CONTROL_CHARACTERS = Regex("[\\x00-\\x08\\x0B\\x0C\\x0E-\\x1F\\x7F]")
private val CARRIAGE_RETURNS = Regex("\r\n?")
private val jsonAdapter = Gson().getAdapter(JsonElement::class.java)

/**
 * Parses with the same strictness as the desktop `JSON.parse`: strict JSON syntax and no trailing
 * tokens. A parse failure is not itself a verdict here; callers classify it per provider/status.
 */
private fun parseJson(body: String): JsonElement? =
    try {
        val reader = JsonReader(StringReader(body))
        reader.setStrictness(Strictness.STRICT)
        val element = jsonAdapter.read(reader)
        if (reader.peek() != JsonToken.END_DOCUMENT) error("trailing JSON tokens")
        element
    } catch (_: Exception) {
        null
    }

private fun isNumeric(element: JsonElement?, expected: Double): Boolean =
    element != null &&
        element.isJsonPrimitive &&
        element.asJsonPrimitive.isNumber &&
        element.asDouble == expected

private fun isBoolean(element: JsonElement?, expected: Boolean): Boolean =
    element != null &&
        element.isJsonPrimitive &&
        element.asJsonPrimitive.isBoolean &&
        element.asBoolean == expected

private fun isEnglish(element: JsonElement?): Boolean =
    element != null &&
        element.isJsonPrimitive &&
        element.asJsonPrimitive.isString &&
        element.asString == "en"

/**
 * Normalizes CRLF/CR to LF, strips C0 controls other than tab/newline (and DEL), trims, and
 * enforces the bounded plain-text output rule. Markup stays literal text; nothing is executed.
 */
private fun sanitizeText(value: JsonElement?, limits: AdapterLimits): AdapterTranslation {
    if (value == null || !value.isJsonPrimitive || !value.asJsonPrimitive.isString) {
        throw ProviderProtocolFailure(AdapterFailureCode.INVALID_OUTPUT)
    }
    val text = value.asString
        .replace(CARRIAGE_RETURNS, "\n")
        .replace(CONTROL_CHARACTERS, "")
        .trim()
    if (text.isEmpty() || text.length > limits.maxOutputCharacters) {
        throw ProviderProtocolFailure(AdapterFailureCode.INVALID_OUTPUT)
    }
    return AdapterTranslation(text)
}

private fun finiteNonNegative(element: JsonElement?): Double? {
    if (element == null || !element.isJsonPrimitive || !element.asJsonPrimitive.isNumber) {
        return null
    }
    val value = element.asDouble
    return if (value.isFinite() && value >= 0.0) value else null
}
