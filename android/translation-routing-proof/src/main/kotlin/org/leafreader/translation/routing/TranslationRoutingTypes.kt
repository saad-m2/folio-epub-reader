package org.leafreader.translation.routing

object TranslationLimits {
    const val MAX_SELECTION_CHARS: Int = 5_000
    const val MAX_OUTPUT_CHARS: Int = 20_000
    const val DIAGNOSTIC_PHRASE: String = "Guten Tag."
}

/**
 * Fixed cloud-provider order shared with Leaf's desktop coordinator.
 * Local providers (such as desktop Ollama) are intentionally excluded from the Android contract.
 */
enum class CloudProvider(
    val wireId: String,
    val label: String,
) {
    MICROSOFT("microsoft", "Microsoft Translator"),
    ZPK("zpk", "ZPK"),
    LARA("lara", "Lara Translate"),
    TRADUCK("traduck", "Traduck"),
    DEEPL("deepl", "DeepL"),
    ;

    companion object {
        val FIXED_ORDER: List<CloudProvider> = entries.toList()

        fun fromWireId(id: String): CloudProvider =
            entries.firstOrNull { it.wireId == id }
                ?: throw CloudTranslationFailure(CloudFailureCode.INVALID_REQUEST)
    }
}

enum class AvailabilityState(val wireId: String) {
    AVAILABLE("available"),
    EXHAUSTED("exhausted"),
    UNKNOWN("unknown"),
    ;

    companion object {
        fun fromWireId(id: String): AvailabilityState =
            entries.firstOrNull { it.wireId == id }
                ?: throw CloudTranslationFailure(CloudFailureCode.INVALID_REQUEST)
    }
}

data class ProviderAvailability(
    val state: AvailabilityState = AvailabilityState.UNKNOWN,
    val resetAt: Long? = null,
) {
    init {
        if (resetAt != null && resetAt < 0L) {
            throw CloudTranslationFailure(CloudFailureCode.INVALID_REQUEST)
        }
    }
}

enum class CloudFailureCode(val wireId: String) {
    EXHAUSTED("exhausted"),
    RATE_LIMITED("rate_limited"),
    AUTHENTICATION("authentication"),
    NETWORK("network"),
    TIMEOUT("timeout"),
    CANCELLED("cancelled"),
    INVALID_OUTPUT("invalid_output"),
    SERVICE_ERROR("service_error"),
    INVALID_REQUEST("invalid_request"),
    STORAGE("storage"),
    NOT_CONFIGURED("not_configured"),
    ;

    companion object {
        fun fromWireId(id: String): CloudFailureCode =
            entries.firstOrNull { it.wireId == id }
                ?: throw CloudTranslationFailure(CloudFailureCode.INVALID_REQUEST)
    }
}

/**
 * Normalized, privacy-safe failure type.
 * Its message is strictly the failure code wire ID—never selection text,
 * translated text, credentials, or raw provider payloads.
 */
class CloudTranslationFailure(
    val code: CloudFailureCode,
    val resetAt: Long? = null,
) : Exception(code.wireId)

enum class TranslationPhase {
    IDLE,
    TRANSLATING,
    FALLBACK,
    COMPLETE,
    ERROR,
}

data class TranslationProgress(
    val phase: TranslationPhase = TranslationPhase.IDLE,
    val provider: CloudProvider? = null,
)

data class TranslationResult(
    val text: String,
    val provider: CloudProvider,
)

data class ProviderStatusView(
    val provider: CloudProvider,
    val configured: Boolean,
    val availability: AvailabilityState,
    val resetAt: Long? = null,
    val credentialError: Boolean = false,
)

data class TranslationProvidersSnapshot(
    val current: CloudProvider?,
    val providers: List<ProviderStatusView>,
)
