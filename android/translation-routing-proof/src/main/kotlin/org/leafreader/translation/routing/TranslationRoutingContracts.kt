package org.leafreader.translation.routing

/**
 * Per-request selection/session validity predicate supplied by the caller.
 *
 * [isValid] is evaluated inside [CloudTranslationCoordinator]'s short critical section
 * before logical dispatch, before ZPK/Lara diagnostics (via [TranslationRequestContext.isCurrent]),
 * and before state commits and result acceptance. Implementations must be fast, synchronous,
 * non-blocking, and must not re-enter coordinator mutators or acquire locks that invert lock
 * ordering with the coordinator.
 */
fun interface SelectionValidity {
    fun isValid(): Boolean
}

/**
 * Per-operation cancellation and freshness view passed to [CloudTranslationAdapter].
 *
 * Adapters must check [isCancelled] before sending a request and must check [isCurrent]
 * immediately before issuing the single fixed `Guten Tag.` diagnostic probe for ZPK/Lara.
 *
 * Because the coordinator never holds its lock across suspending adapter I/O, logical
 * invalidation cannot retract bytes already written to a socket. Production Android (`A15`)
 * adapters must wire cancellation (both this context and coroutine cancellation) to real
 * HTTP/socket cancellation.
 */
interface TranslationRequestContext {
    val isCancelled: Boolean
    fun isCurrent(): Boolean
}

data class AdapterTranslationResult(
    val text: String,
)

/**
 * Transport- and credential-independent provider boundary.
 * Vendor HTTP formatting, TLS/redirect enforcement, Keystore credential lookup,
 * real socket cancellation, and the ZPK/Lara single diagnostic probe live behind this interface.
 *
 * Adapters are always invoked outside [CloudTranslationCoordinator]'s lock. Adapters should
 * throw [CloudTranslationFailure] for normalized domain/transport errors; unexpected
 * non-cancellation [Exception]s are normalized by the coordinator to privacy-safe
 * [CloudFailureCode.SERVICE_ERROR] without raw causes. JVM [Error]s are never caught or
 * suppressed.
 */
interface CloudTranslationAdapter {
    suspend fun translate(
        text: String,
        context: TranslationRequestContext,
    ): AdapterTranslationResult

    suspend fun checkAvailability(
        context: TranslationRequestContext,
    ): ProviderAvailability
}

/**
 * Injected persistence seam for non-secret routing state.
 * Implementations must never store selection text, translated text, book metadata,
 * or raw provider responses.
 *
 * ## Concurrency & Store Ownership Expectations (A14 Integration)
 * - **Recommended ownership model:** [CloudTranslationCoordinator] is the exclusive mutator
 *   of routing state (`onAccountSaved`, `onAccountRemoved`, `setCurrentProvider`, `translate`,
 *   `checkAvailability`). Under this model, all synchronous state checks, mutations, and
 *   snapshots execute within the coordinator's short critical section.
 * - **External/direct mutation model:** If another native component mutates account
 *   configuration directly in the store without going through the coordinator, every account
 *   save, replacement, or removal must atomically increment [getAccountRevision] alongside its
 *   configuration/availability change, and [setAvailabilityIfRevisionMatches] must execute as
 *   an atomic conditional write (for example, inside a single SQLite transaction verifying
 *   configured state and expected revision) returning `false` without modifying state on
 *   mismatch.
 * - **Blocking and error boundaries:** Store methods are called inside the coordinator's short
 *   critical section and must remain fast, synchronous local operations that do not perform
 *   network I/O or re-enter coordinator methods. Implementations may throw
 *   [CloudTranslationFailure] (such as [CloudFailureCode.STORAGE] or
 *   [CloudFailureCode.NOT_CONFIGURED]); any other [Exception] thrown by the store is normalized
 *   by the coordinator to privacy-safe [CloudFailureCode.STORAGE] without raw causes. JVM
 *   [Error]s are never caught or suppressed.
 */
interface TranslationStateStore {
    fun getCurrent(): CloudProvider?
    fun setCurrent(provider: CloudProvider?)

    /**
     * Returns whether [provider] currently has a usable saved account configuration.
     * Implementations may throw [CloudTranslationFailure] with [CloudFailureCode.STORAGE]
     * if encrypted storage is unavailable or unreadable; the coordinator propagates
     * that failure rather than silently skipping the provider.
     */
    fun isConfigured(provider: CloudProvider): Boolean

    /**
     * Records that a provider account was saved or replaced, resetting its availability
     * to [AvailabilityState.UNKNOWN] and advancing its account revision.
     */
    fun markConfigured(provider: CloudProvider)

    /**
     * Removes a provider's configuration and availability metadata, clearing [getCurrent]
     * to null if that provider was current, and advancing its account revision.
     */
    fun removeConfiguration(provider: CloudProvider)

    fun getAvailability(provider: CloudProvider): ProviderAvailability
    fun setAvailability(provider: CloudProvider, availability: ProviderAvailability)

    /**
     * Conditionally persists [availability] for [provider] only if [provider] is still
     * configured and its account revision still equals [expectedAccountRevision].
     *
     * Returns `true` if committed, or `false` without mutating state if the account was
     * removed or its revision advanced. Stores that allow external/direct account mutations
     * outside [CloudTranslationCoordinator] must override this method to enforce the check
     * and write atomically (for example, within one SQLite transaction).
     */
    fun setAvailabilityIfRevisionMatches(
        provider: CloudProvider,
        expectedAccountRevision: Long,
        availability: ProviderAvailability,
    ): Boolean {
        if (!isConfigured(provider) || getAccountRevision(provider) != expectedAccountRevision) {
            return false
        }
        setAvailability(provider, availability)
        return true
    }

    /**
     * Monotonic per-provider revision incremented whenever that provider's account
     * configuration is saved, replaced, or removed.
     */
    fun getAccountRevision(provider: CloudProvider): Long

    fun getSnapshot(): TranslationProvidersSnapshot
}
