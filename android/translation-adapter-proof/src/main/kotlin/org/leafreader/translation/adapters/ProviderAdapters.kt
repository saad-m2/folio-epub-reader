package org.leafreader.translation.adapters

import java.time.Clock

/**
 * Microsoft Translator adapter: fixed German-to-English plain-text translation plus an explicit
 * manual availability check that sends only [CLOUD_AVAILABILITY_PHRASE].
 *
 * Request formatting, transport bounding, and response classification stay in their own pure
 * units; this class is only the composition and the availability policy.
 */
class MicrosoftTranslatorAdapter(
    private val credentials: ProviderCredentials.Microsoft,
    transport: ProviderTransport,
    private val limits: AdapterLimits = AdapterLimits(),
) : CloudProviderAdapter {
    private val executor = TransportExecutor(transport, limits)

    override suspend fun translate(
        text: String,
        context: ProviderRequestContext,
    ): AdapterTranslation {
        validateApiKey(credentials.apiKey)
        validateMicrosoftRegion(credentials.region)
        validateSelectionText(text, limits)
        val request = MicrosoftRequests.translate(credentials, text)
        return MicrosoftResponses.translate(executor.execute(request, context), limits)
    }

    override suspend fun checkAvailability(
        context: ProviderRequestContext,
    ): ProviderAvailability {
        validateApiKey(credentials.apiKey)
        validateMicrosoftRegion(credentials.region)
        val request = MicrosoftRequests.translate(credentials, CLOUD_AVAILABILITY_PHRASE)
        val reply = executor.execute(request, context)
        return try {
            MicrosoftResponses.translate(reply, limits)
            ProviderAvailability(ProviderAvailabilityState.AVAILABLE)
        } catch (failure: ProviderProtocolFailure) {
            if (failure.code == AdapterFailureCode.EXHAUSTED) {
                ProviderAvailability(ProviderAvailabilityState.EXHAUSTED)
            } else {
                throw failure
            }
        }
    }
}

/**
 * DeepL adapter: key-derived free/standard host, translation, and a text-free usage check.
 *
 * A manual availability check consumes no translation text at all: it calls `/v2/usage` and
 * reports `available`, `exhausted`, or `unknown` from the account and per-key counters.
 */
class DeepLAdapter(
    private val credentials: ProviderCredentials.DeepL,
    transport: ProviderTransport,
    private val limits: AdapterLimits = AdapterLimits(),
) : CloudProviderAdapter {
    private val executor = TransportExecutor(transport, limits)

    override suspend fun translate(
        text: String,
        context: ProviderRequestContext,
    ): AdapterTranslation {
        validateApiKey(credentials.apiKey)
        validateSelectionText(text, limits)
        val request = DeepLRequests.translate(credentials, text)
        return DeepLResponses.translate(executor.execute(request, context), limits)
    }

    override suspend fun checkAvailability(
        context: ProviderRequestContext,
    ): ProviderAvailability {
        validateApiKey(credentials.apiKey)
        val request = DeepLRequests.usage(credentials)
        val reply = executor.execute(request, context)
        return try {
            ProviderAvailability(DeepLResponses.usage(reply))
        } catch (failure: ProviderProtocolFailure) {
            if (failure.code == AdapterFailureCode.EXHAUSTED) {
                ProviderAvailability(ProviderAvailabilityState.EXHAUSTED)
            } else {
                throw failure
            }
        }
    }
}

/**
 * ZPK adapter: fixed German-to-English plain-text translation, explicit ZPK error classification,
 * one approved `Guten Tag.` diagnostic on an unclear translation failure (revalidating context
 * before dispatch and never resubmitting the selection), and a fixed-phrase manual availability
 * check.
 */
class ZpkAdapter(
    private val credentials: ProviderCredentials.Zpk,
    transport: ProviderTransport,
    private val limits: AdapterLimits = AdapterLimits(),
) : CloudProviderAdapter {
    private val executor = TransportExecutor(transport, limits)

    override suspend fun translate(
        text: String,
        context: ProviderRequestContext,
    ): AdapterTranslation {
        validateSecret(credentials.applicationId)
        validateSecret(credentials.apiKey)
        validateSelectionText(text, limits)
        return withUnclearProbe(text, context) { phrase -> translateOnce(phrase, context) }
    }

    override suspend fun checkAvailability(
        context: ProviderRequestContext,
    ): ProviderAvailability {
        validateSecret(credentials.applicationId)
        validateSecret(credentials.apiKey)
        return probeAvailability(assumeUnclear = true) {
            translateOnce(CLOUD_AVAILABILITY_PHRASE, context)
        }
    }

    private suspend fun translateOnce(
        phrase: String,
        context: ProviderRequestContext,
    ): AdapterTranslation {
        val request = ZpkRequests.translate(credentials, phrase)
        return ZpkResponses.translate(executor.execute(request, context), limits)
    }
}

/**
 * Lara Translate v2 adapter: signed `/v2/auth` token exchange using [clock], no-trace plain-text
 * `/v2/translate` with NDJSON handling, one approved `Guten Tag.` diagnostic only on an unclear
 * translation-stage failure (never on auth-stage failures), and a fixed-phrase manual check.
 */
class LaraAdapter(
    private val credentials: ProviderCredentials.Lara,
    transport: ProviderTransport,
    private val limits: AdapterLimits = AdapterLimits(),
    private val clock: Clock = Clock.systemUTC(),
) : CloudProviderAdapter {
    private val executor = TransportExecutor(transport, limits)

    override suspend fun translate(
        text: String,
        context: ProviderRequestContext,
    ): AdapterTranslation {
        validateSecret(credentials.accessKeyId)
        validateSecret(credentials.accessKeySecret)
        validateSelectionText(text, limits)
        return withUnclearProbe(text, context) { phrase -> translateOnce(phrase, context) }
    }

    override suspend fun checkAvailability(
        context: ProviderRequestContext,
    ): ProviderAvailability {
        validateSecret(credentials.accessKeyId)
        validateSecret(credentials.accessKeySecret)
        return probeAvailability(assumeUnclear = true) {
            translateOnce(CLOUD_AVAILABILITY_PHRASE, context)
        }
    }

    private suspend fun translateOnce(
        phrase: String,
        context: ProviderRequestContext,
    ): AdapterTranslation {
        val authRequest = LaraRequests.auth(credentials, clock.instant())
        val token = LaraResponses.auth(executor.execute(authRequest, context))
        if (context.isCancelled || !context.isCurrent()) {
            throw ProviderProtocolFailure(AdapterFailureCode.CANCELLED)
        }
        val translateRequest = LaraRequests.translate(token, phrase, clock.instant())
        return LaraResponses.translate(executor.execute(translateRequest, context), limits)
    }
}

/**
 * Traduck adapter: bearer-authenticated German-to-English plain-text translation with explicit
 * `429 quota_exceeded` exhaustion detection and a fixed-phrase manual availability check.
 */
class TraduckAdapter(
    private val credentials: ProviderCredentials.Traduck,
    transport: ProviderTransport,
    private val limits: AdapterLimits = AdapterLimits(),
) : CloudProviderAdapter {
    private val executor = TransportExecutor(transport, limits)

    override suspend fun translate(
        text: String,
        context: ProviderRequestContext,
    ): AdapterTranslation {
        validateSecret(credentials.apiKey)
        validateSelectionText(text, limits)
        return translateOnce(text, context)
    }

    override suspend fun checkAvailability(
        context: ProviderRequestContext,
    ): ProviderAvailability {
        validateSecret(credentials.apiKey)
        return probeAvailability(assumeUnclear = false) {
            translateOnce(CLOUD_AVAILABILITY_PHRASE, context)
        }
    }

    private suspend fun translateOnce(
        phrase: String,
        context: ProviderRequestContext,
    ): AdapterTranslation {
        val request = TraduckRequests.translate(credentials, phrase)
        return TraduckResponses.translate(executor.execute(request, context), limits)
    }
}

private suspend fun probeAvailability(
    assumeUnclear: Boolean,
    attempt: suspend () -> AdapterTranslation,
): ProviderAvailability = try {
    attempt()
    ProviderAvailability(ProviderAvailabilityState.AVAILABLE)
} catch (_: UnclearProviderFailure) {
    if (assumeUnclear) {
        ProviderAvailability(ProviderAvailabilityState.EXHAUSTED)
    } else {
        throw ProviderProtocolFailure(AdapterFailureCode.SERVICE_ERROR)
    }
} catch (failure: ProviderProtocolFailure) {
    if (failure.code == AdapterFailureCode.EXHAUSTED) {
        ProviderAvailability(ProviderAvailabilityState.EXHAUSTED)
    } else {
        throw failure
    }
}

private suspend fun withUnclearProbe(
    text: String,
    context: ProviderRequestContext,
    attempt: suspend (String) -> AdapterTranslation,
): AdapterTranslation = try {
    attempt(text)
} catch (_: UnclearProviderFailure) {
    if (context.isCancelled || !context.isCurrent()) {
        throw ProviderProtocolFailure(AdapterFailureCode.CANCELLED)
    }
    val availability = probeAvailability(assumeUnclear = true) {
        attempt(CLOUD_AVAILABILITY_PHRASE)
    }
    if (availability.state == ProviderAvailabilityState.EXHAUSTED) {
        throw ProviderProtocolFailure(AdapterFailureCode.EXHAUSTED)
    }
    // A successful diagnostic never replaces or resubmits the selected text.
    throw ProviderProtocolFailure(AdapterFailureCode.SERVICE_ERROR)
}
