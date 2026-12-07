package org.leafreader.translation.adapters

/**
 * The one fixed German phrase an explicit availability check may send.
 * It is never mixed with, or substituted for, a reader selection.
 */
const val CLOUD_AVAILABILITY_PHRASE: String = "Guten Tag."

/**
 * Normalized provider failure identifiers shared with Leaf's desktop contract
 * (`CloudFailureCode`) and the language-neutral JSON fixtures.
 */
enum class AdapterFailureCode(val wireId: String) {
    EXHAUSTED("exhausted"),
    RATE_LIMITED("rate_limited"),
    AUTHENTICATION("authentication"),
    NETWORK("network"),
    TIMEOUT("timeout"),
    CANCELLED("cancelled"),
    INVALID_REQUEST("invalid_request"),
    INVALID_OUTPUT("invalid_output"),
    SERVICE_ERROR("service_error"),
}

/**
 * Privacy-safe failure. The message is only the wire identifier: never selection text,
 * translated text, credentials, request bodies, or raw provider payloads.
 */
class ProviderProtocolFailure(
    val code: AdapterFailureCode,
) : Exception(code.wireId)

enum class ProviderAvailabilityState(val wireId: String) {
    AVAILABLE("available"),
    EXHAUSTED("exhausted"),
    UNKNOWN("unknown"),
}

data class ProviderAvailability(
    val state: ProviderAvailabilityState,
)

data class AdapterTranslation(
    val text: String,
) {
    override fun toString(): String = "AdapterTranslation(length=${text.length})"
}

/**
 * Per-operation cancellation and freshness view handed to every adapter call.
 *
 * Mirrors the A14 `TranslationRequestContext` shape (`isCancelled` + `isCurrent()`).
 * Adapters check [isCancelled] and [isCurrent] before dispatch, between Lara auth and translate,
 * immediately before issuing the single fixed `Guten Tag.` diagnostic probe for ZPK/Lara, and
 * after a transport reply. A later Android transport (`A15` integration) must additionally wire
 * real socket/coroutine cancellation.
 */
interface ProviderRequestContext {
    val isCancelled: Boolean

    fun isCurrent(): Boolean = true
}

/** Context for an operation the caller did not make cancellable (tests, explicit checks). */
object ActiveProviderRequestContext : ProviderRequestContext {
    override val isCancelled: Boolean
        get() = false
}

/** Fixed, synthetic-only credential shapes. Secrets are never logged or embedded in failures. */
sealed interface ProviderCredentials {
    data class Microsoft(
        val apiKey: String,
        val region: String? = null,
    ) : ProviderCredentials {
        override fun toString(): String =
            "ProviderCredentials.Microsoft(apiKey=<redacted>, hasRegion=${region != null})"
    }

    data class DeepL(
        val apiKey: String,
    ) : ProviderCredentials {
        override fun toString(): String = "ProviderCredentials.DeepL(apiKey=<redacted>)"
    }

    data class Zpk(
        val applicationId: String,
        val apiKey: String,
    ) : ProviderCredentials {
        override fun toString(): String =
            "ProviderCredentials.Zpk(applicationId=<redacted>, apiKey=<redacted>)"
    }

    data class Lara(
        val accessKeyId: String,
        val accessKeySecret: String,
    ) : ProviderCredentials {
        override fun toString(): String =
            "ProviderCredentials.Lara(accessKeyId=<redacted>, accessKeySecret=<redacted>)"
    }

    data class Traduck(
        val apiKey: String,
    ) : ProviderCredentials {
        override fun toString(): String = "ProviderCredentials.Traduck(apiKey=<redacted>)"
    }
}

/**
 * Bounded-adapter limits mirroring the desktop constants.
 *
 * `timeoutMillis` bounds the whole operation (headers plus body); `maxResponseBytes` is the
 * preflight and streamed byte cap; output and selection bounds mirror the desktop adapter.
 */
data class AdapterLimits(
    val timeoutMillis: Long = 30_000L,
    val maxResponseBytes: Int = 256 * 1024,
    val maxOutputCharacters: Int = 20_000,
    val maxSelectionCharacters: Int = 5_000,
) {
    init {
        require(timeoutMillis > 0L) { "timeoutMillis must be positive" }
        require(maxResponseBytes > 0) { "maxResponseBytes must be positive" }
        require(maxOutputCharacters > 0) { "maxOutputCharacters must be positive" }
        require(maxSelectionCharacters > 0) { "maxSelectionCharacters must be positive" }
    }
}

/**
 * Provider boundary for the five cloud translation adapters.
 *
 * This intentionally mirrors the A14 `CloudTranslationAdapter` method shape
 * (`translate(text, context)` / `checkAvailability(context)`) with credentials injected at
 * construction, so A14 integration is a thin delegation instead of a rewrite.
 */
interface CloudProviderAdapter {
    suspend fun translate(
        text: String,
        context: ProviderRequestContext = ActiveProviderRequestContext,
    ): AdapterTranslation

    suspend fun checkAvailability(
        context: ProviderRequestContext = ActiveProviderRequestContext,
    ): ProviderAvailability
}

internal fun validateSelectionText(text: String, limits: AdapterLimits) {
    if (text.isBlank() || text.length > limits.maxSelectionCharacters) {
        throw ProviderProtocolFailure(AdapterFailureCode.INVALID_REQUEST)
    }
}

/** Mirrors the desktop configuration schema's refusal of unusable saved secrets. */
internal fun validateSecret(secret: String) {
    if (secret.isEmpty() || secret.length > 512 || !SECRET_PATTERN.matches(secret)) {
        throw ProviderProtocolFailure(AdapterFailureCode.INVALID_REQUEST)
    }
}

/** Mirrors the desktop configuration schema's refusal of unusable saved secrets. */
internal fun validateApiKey(apiKey: String) {
    validateSecret(apiKey)
}

/** Mirrors the desktop configuration schema's optional Microsoft region identifier. */
internal fun validateMicrosoftRegion(region: String?) {
    if (region == null) return
    if (region.length !in 1..40 || !REGION_PATTERN.matches(region)) {
        throw ProviderProtocolFailure(AdapterFailureCode.INVALID_REQUEST)
    }
}

private val SECRET_PATTERN = Regex("^[^\\s\\x00-\\x1F\\x7F]+$")
private val REGION_PATTERN = Regex("^[a-z][a-z0-9-]*[a-z0-9]$")
