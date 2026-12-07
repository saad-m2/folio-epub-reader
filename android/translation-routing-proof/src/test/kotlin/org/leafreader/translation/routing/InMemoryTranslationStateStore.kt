package org.leafreader.translation.routing

/**
 * Temporary in-memory [TranslationStateStore] for JVM proof and conformance tests.
 * Stores only routing metadata (current provider, configured flags, availability, and
 * monotonic account revisions)—never selection text, translated text, or credentials.
 */
internal class InMemoryTranslationStateStore(
    private val configuredCheckOverride: ((CloudProvider) -> Boolean)? = null,
) : TranslationStateStore {
    private val lock = Any()
    private var current: CloudProvider? = null
    private val configured = linkedSetOf<CloudProvider>()
    private val availability = mutableMapOf<CloudProvider, ProviderAvailability>()
    private val accountRevisions = mutableMapOf<CloudProvider, Long>()

    override fun getCurrent(): CloudProvider? = synchronized(lock) { current }

    override fun setCurrent(provider: CloudProvider?) {
        synchronized(lock) {
            if (provider != null && provider !in configured) {
                throw CloudTranslationFailure(CloudFailureCode.NOT_CONFIGURED)
            }
            current = provider
        }
    }

    override fun isConfigured(provider: CloudProvider): Boolean {
        configuredCheckOverride?.let { return it(provider) }
        return synchronized(lock) { provider in configured }
    }

    override fun markConfigured(provider: CloudProvider) {
        synchronized(lock) {
            configured.add(provider)
            availability[provider] = ProviderAvailability(AvailabilityState.UNKNOWN)
            accountRevisions[provider] = (accountRevisions[provider] ?: 0L) + 1L
        }
    }

    override fun removeConfiguration(provider: CloudProvider) {
        synchronized(lock) {
            configured.remove(provider)
            availability.remove(provider)
            if (current == provider) {
                current = null
            }
            accountRevisions[provider] = (accountRevisions[provider] ?: 0L) + 1L
        }
    }

    override fun getAvailability(provider: CloudProvider): ProviderAvailability =
        synchronized(lock) {
            availability[provider] ?: ProviderAvailability(AvailabilityState.UNKNOWN)
        }

    override fun setAvailability(provider: CloudProvider, availability: ProviderAvailability) {
        synchronized(lock) {
            if (provider !in configured) {
                throw CloudTranslationFailure(CloudFailureCode.NOT_CONFIGURED)
            }
            this.availability[provider] = availability
        }
    }

    override fun setAvailabilityIfRevisionMatches(
        provider: CloudProvider,
        expectedAccountRevision: Long,
        availability: ProviderAvailability,
    ): Boolean =
        synchronized(lock) {
            if (provider !in configured || (accountRevisions[provider] ?: 0L) != expectedAccountRevision) {
                return@synchronized false
            }
            this.availability[provider] = availability
            true
        }

    override fun getAccountRevision(provider: CloudProvider): Long =
        synchronized(lock) { accountRevisions[provider] ?: 0L }

    override fun getSnapshot(): TranslationProvidersSnapshot =
        synchronized(lock) {
            TranslationProvidersSnapshot(
                current = current,
                providers = CloudProvider.FIXED_ORDER.map { provider ->
                    val providerAvailability = availability[provider]
                        ?: ProviderAvailability(AvailabilityState.UNKNOWN)
                    ProviderStatusView(
                        provider = provider,
                        configured = provider in configured,
                        availability = providerAvailability.state,
                        resetAt = providerAvailability.resetAt,
                    )
                },
            )
        }

    /**
     * Test-only serialization of everything retained in the store, used to assert
     * zero footprint of selected or translated text.
     */
    fun dumpStateForPrivacyAudit(): String =
        synchronized(lock) {
            buildString {
                append("current=").append(current?.wireId)
                append(";configured=").append(configured.joinToString(",") { it.wireId })
                append(";availability=").append(
                    availability.entries.joinToString(",") { (k, v) ->
                        "${k.wireId}:${v.state.wireId}:${v.resetAt}"
                    },
                )
                append(";revisions=").append(
                    accountRevisions.entries.joinToString(",") { (k, v) -> "${k.wireId}:$v" },
                )
            }
        }
}
