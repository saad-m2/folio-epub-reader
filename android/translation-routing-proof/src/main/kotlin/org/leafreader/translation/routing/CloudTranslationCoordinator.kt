package org.leafreader.translation.routing

import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.cancellation.CancellationException

/**
 * Host-independent cloud translation routing coordinator (A14).
 *
 * ## Routing & Privacy Invariants
 * - Unset initial current provider (no automatic local or cloud selection).
 * - Fixed exhaustion-only fallback scan (Microsoft -> ZPK -> Lara -> Traduck -> DeepL).
 * - Persistence of the next current provider before attempting it.
 * - At most one attempt per configured provider per explicit Translate call.
 * - Explicit manual availability checks as the only exhaustion recovery path.
 * - Bounded selection admission (<= 5,000 chars) and bounded output (<= 20,000 chars).
 * - Epoch, account-revision, configured-state, and per-request selection/session validity guards.
 * - Zero persistence or logging of selected or translated text.
 *
 * ## Concurrency & Linearization Model
 * All synchronous state transitions—epoch bumps, cancellations, account/provider mutations,
 * configuration/revision checks, store commits, progress updates, and logical result acceptance—
 * are linearized inside a single short critical section guarded by [lock].
 *
 * [lock] is **never** held across suspending [CloudTranslationAdapter] calls.
 * - **Logical dispatch:** Pre-dispatch guards run inside [lock] and again immediately before
 *   invoking the adapter, with a live [TranslationRequestContext] passed into the adapter
 *   (which ZPK/Lara adapters must check via [TranslationRequestContext.isCurrent] before issuing
 *   their single fixed `Guten Tag.` diagnostic probe). Once [lock] is released, preventing bytes
 *   already in flight on a real socket requires transport-level cancellation in Android (`A15`);
 *   cancellation cannot retract text already transmitted.
 * - **Logical commit / acceptance:** Post-adapter re-validation (epoch, active operation,
 *   selection validity, configured state, and store account revision—even if coordinator epoch
 *   did not change), conditional store write, progress transition, and result acceptance execute
 *   atomically in one short critical section. In Android (`A16`/`A17`), the UI layer must still
 *   guard main-thread rendering after this suspending call returns.
 *
 * ## Exception Normalization
 * - Unexpected [Exception]s from [TranslationStateStore] normalize to privacy-safe
 *   [CloudFailureCode.STORAGE] without raw causes; store [CloudTranslationFailure]s (such as
 *   [CloudFailureCode.NOT_CONFIGURED] or [CloudFailureCode.STORAGE]) are preserved.
 * - Unexpected [Exception]s from [CloudTranslationAdapter] normalize to privacy-safe
 *   [CloudFailureCode.SERVICE_ERROR] without raw causes; adapter [CloudTranslationFailure]s are
 *   preserved (or converted to [CloudFailureCode.CANCELLED] if the operation was invalidated).
 * - Coroutine [CancellationException] while the operation was already invalidated by coordinator,
 *   selection, or store-revision state surfaces as [CloudFailureCode.CANCELLED]; coroutine
 *   cancellation while the operation was still logically valid cleans up active state and
 *   propagates a privacy-safe [CancellationException] so structured concurrency is preserved.
 * - JVM [Error]s are never caught or suppressed.
 */
class CloudTranslationCoordinator(
    private val store: TranslationStateStore,
    adapters: Map<CloudProvider, CloudTranslationAdapter>,
) {
    private class ActiveOperation(
        val epoch: Long,
    ) {
        val cancelled = AtomicBoolean(false)

        fun cancel() {
            cancelled.set(true)
        }
    }

    private data class PreparedCheck(
        val operation: ActiveOperation,
        val accountRevision: Long,
        val adapter: CloudTranslationAdapter,
    )

    private data class PreparedAttempt(
        val provider: CloudProvider,
        val accountRevision: Long,
        val adapter: CloudTranslationAdapter,
    )

    private sealed interface AdapterTranslateOutcome {
        data class Success(val result: AdapterTranslationResult) : AdapterTranslateOutcome
        data class Failure(val failure: CloudTranslationFailure) : AdapterTranslateOutcome
    }

    private val adapters: Map<CloudProvider, CloudTranslationAdapter> = adapters.toMap()
    private val lock = Any()
    private var epoch: Long = 0L
    private var activeTranslate: ActiveOperation? = null
    private val activeChecks = mutableMapOf<CloudProvider, ActiveOperation>()
    private var progress: TranslationProgress = TranslationProgress()

    fun getProviders(): TranslationProvidersSnapshot =
        synchronized(lock) {
            runStore { store.getSnapshot() }
        }

    fun getProgress(): TranslationProgress = synchronized(lock) { progress }

    fun onAccountSaved(
        provider: CloudProvider,
        persistConfiguration: () -> Unit = { store.markConfigured(provider) },
    ): TranslationProvidersSnapshot =
        synchronized(lock) {
            cancelLocked()
            runStore {
                persistConfiguration()
                store.getSnapshot()
            }
        }

    fun onAccountRemoved(provider: CloudProvider): TranslationProvidersSnapshot =
        synchronized(lock) {
            cancelLocked()
            runStore {
                store.removeConfiguration(provider)
                store.getSnapshot()
            }
        }

    fun setCurrentProvider(provider: CloudProvider): TranslationProvidersSnapshot =
        synchronized(lock) {
            cancelLocked()
            runStore {
                store.setCurrent(provider)
                store.getSnapshot()
            }
        }

    fun cancel() {
        synchronized(lock) {
            cancelLocked()
        }
    }

    suspend fun checkAvailability(provider: CloudProvider): TranslationProvidersSnapshot {
        val prepared = synchronized(lock) {
            val configured = runStore { store.isConfigured(provider) }
            if (!configured) {
                throw CloudTranslationFailure(CloudFailureCode.NOT_CONFIGURED)
            }
            val accountRevision = runStore { store.getAccountRevision(provider) }
            val adapter = requireAdapter(provider)
            cancelLocked()
            val operation = ActiveOperation(epoch)
            activeChecks[provider] = operation
            PreparedCheck(
                operation = operation,
                accountRevision = accountRevision,
                adapter = adapter,
            )
        }

        val requestContext = createCheckContext(
            provider = provider,
            operation = prepared.operation,
            expectedAccountRevision = prepared.accountRevision,
        )

        try {
            // Guard immediately before logical dispatch outside the lock.
            ensureCheckValid(provider, prepared.operation, prepared.accountRevision)

            val availability = try {
                prepared.adapter.checkAvailability(requestContext)
            } catch (_: CancellationException) {
                handleCheckCancellation(provider, prepared.operation, prepared.accountRevision)
            } catch (failure: CloudTranslationFailure) {
                synchronized(lock) {
                    ensureCheckValidLocked(provider, prepared.operation, prepared.accountRevision)
                }
                throw failure
            } catch (_: Exception) {
                synchronized(lock) {
                    ensureCheckValidLocked(provider, prepared.operation, prepared.accountRevision)
                }
                throw CloudTranslationFailure(CloudFailureCode.SERVICE_ERROR)
            }

            return synchronized(lock) {
                ensureCheckValidLocked(provider, prepared.operation, prepared.accountRevision)
                val snapshot = runStore {
                    // Unknown is not evidence that a previously exhausted allowance recovered.
                    val shouldWrite = availability.state != AvailabilityState.UNKNOWN ||
                        store.getAvailability(provider).state != AvailabilityState.EXHAUSTED
                    if (shouldWrite) {
                        val committed = store.setAvailabilityIfRevisionMatches(
                            provider = provider,
                            expectedAccountRevision = prepared.accountRevision,
                            availability = availability,
                        )
                        if (!committed) {
                            prepared.operation.cancel()
                            throw CloudTranslationFailure(CloudFailureCode.CANCELLED)
                        }
                    }
                    store.getSnapshot()
                }
                if (activeChecks[provider] === prepared.operation) {
                    activeChecks.remove(provider)
                }
                snapshot
            }
        } finally {
            synchronized(lock) {
                prepared.operation.cancel()
                if (activeChecks[provider] === prepared.operation) {
                    activeChecks.remove(provider)
                }
            }
        }
    }

    suspend fun translate(
        text: String,
        validity: SelectionValidity = SelectionValidity { true },
    ): TranslationResult {
        var operation: ActiveOperation? = null
        var currentProvider: CloudProvider? = null
        val attempted = linkedSetOf<CloudProvider>()

        try {
            var nextAttempt: PreparedAttempt = synchronized(lock) {
                cancelLocked()
                val created = ActiveOperation(epoch)
                activeTranslate = created
                operation = created

                ensureTranslateValidLocked(created, validity)
                if (text.isBlank() || text.length > TranslationLimits.MAX_SELECTION_CHARS) {
                    throw CloudTranslationFailure(CloudFailureCode.INVALID_REQUEST)
                }
                val initial = runStore { store.getCurrent() }
                    ?: throw CloudTranslationFailure(CloudFailureCode.NOT_CONFIGURED)
                currentProvider = initial
                if (!runStore { store.isConfigured(initial) }) {
                    throw CloudTranslationFailure(CloudFailureCode.NOT_CONFIGURED)
                }
                if (runStore { store.getAvailability(initial).state } != AvailabilityState.EXHAUSTED) {
                    prepareAttemptLocked(
                        provider = initial,
                        attempted = attempted,
                        phase = TranslationPhase.TRANSLATING,
                    )
                } else {
                    attempted.add(initial)
                    val selected = selectAndPersistFallbackLocked(attempted)
                    currentProvider = selected
                    prepareAttemptLocked(
                        provider = selected,
                        attempted = attempted,
                        phase = TranslationPhase.FALLBACK,
                    )
                }
            }

            val activeOperation = requireNotNull(operation)

            while (true) {
                val step = nextAttempt
                val requestContext = createTranslateContext(
                    operation = activeOperation,
                    validity = validity,
                    provider = step.provider,
                    expectedAccountRevision = step.accountRevision,
                )

                // Guard immediately before logical dispatch outside the lock.
                ensureTranslateValid(activeOperation, validity, step.provider, step.accountRevision)

                val outcome: AdapterTranslateOutcome = try {
                    AdapterTranslateOutcome.Success(step.adapter.translate(text, requestContext))
                } catch (_: CancellationException) {
                    handleTranslateCancellation(activeOperation, validity, step.provider, step.accountRevision)
                } catch (failure: CloudTranslationFailure) {
                    AdapterTranslateOutcome.Failure(failure)
                } catch (_: Exception) {
                    AdapterTranslateOutcome.Failure(CloudTranslationFailure(CloudFailureCode.SERVICE_ERROR))
                }

                when (outcome) {
                    is AdapterTranslateOutcome.Success -> {
                        return synchronized(lock) {
                            ensureTranslateValidLocked(activeOperation, validity, step.provider, step.accountRevision)
                            val translatedText = outcome.result.text
                            if (translatedText.isBlank() || translatedText.length > TranslationLimits.MAX_OUTPUT_CHARS) {
                                throw CloudTranslationFailure(CloudFailureCode.INVALID_OUTPUT)
                            }
                            commitAvailabilityLocked(
                                operation = activeOperation,
                                provider = step.provider,
                                expectedAccountRevision = step.accountRevision,
                                availability = ProviderAvailability(AvailabilityState.AVAILABLE),
                            )
                            progress = TranslationProgress(phase = TranslationPhase.COMPLETE, provider = step.provider)
                            activeTranslate = null
                            TranslationResult(text = translatedText, provider = step.provider)
                        }
                    }

                    is AdapterTranslateOutcome.Failure -> {
                        nextAttempt = synchronized(lock) {
                            ensureTranslateValidLocked(activeOperation, validity, step.provider, step.accountRevision)
                            val failure = outcome.failure
                            if (failure.code != CloudFailureCode.EXHAUSTED) {
                                throw failure
                            }
                            commitAvailabilityLocked(
                                operation = activeOperation,
                                provider = step.provider,
                                expectedAccountRevision = step.accountRevision,
                                availability = ProviderAvailability(
                                    state = AvailabilityState.EXHAUSTED,
                                    resetAt = failure.resetAt,
                                ),
                            )
                            val selected = selectAndPersistFallbackLocked(attempted)
                            currentProvider = selected
                            prepareAttemptLocked(
                                provider = selected,
                                attempted = attempted,
                                phase = TranslationPhase.FALLBACK,
                            )
                        }
                    }
                }
            }
        } catch (error: Exception) {
            if (error is CancellationException) {
                throw error
            }
            val activeOperation = operation
            if (activeOperation != null) {
                synchronized(lock) {
                    val isCancelledFailure = error is CloudTranslationFailure && error.code == CloudFailureCode.CANCELLED
                    if (activeTranslate === activeOperation) {
                        val invalidated = isCancelledFailure ||
                            activeOperation.cancelled.get() ||
                            activeOperation.epoch != epoch ||
                            !checkSelectionValid(validity)
                        if (invalidated) {
                            activeOperation.cancel()
                            progress = TranslationProgress(phase = TranslationPhase.IDLE, provider = null)
                            activeTranslate = null
                            throw CloudTranslationFailure(CloudFailureCode.CANCELLED)
                        }
                        progress = TranslationProgress(phase = TranslationPhase.ERROR, provider = currentProvider)
                        activeTranslate = null
                    } else if (activeOperation.cancelled.get() || activeOperation.epoch != epoch) {
                        throw CloudTranslationFailure(CloudFailureCode.CANCELLED)
                    }
                }
            }
            throw error
        } finally {
            val activeOperation = operation
            if (activeOperation != null) {
                synchronized(lock) {
                    activeOperation.cancel()
                    if (activeTranslate === activeOperation) {
                        activeTranslate = null
                        progress = TranslationProgress(phase = TranslationPhase.IDLE, provider = null)
                    }
                }
            }
        }
    }

    private fun cancelLocked() {
        epoch += 1L
        activeTranslate?.cancel()
        activeTranslate = null
        for (check in activeChecks.values) {
            check.cancel()
        }
        activeChecks.clear()
        progress = TranslationProgress(phase = TranslationPhase.IDLE, provider = null)
    }

    private fun requireAdapter(provider: CloudProvider): CloudTranslationAdapter =
        adapters[provider] ?: throw CloudTranslationFailure(CloudFailureCode.SERVICE_ERROR)

    private inline fun <T> runStore(block: () -> T): T {
        try {
            return block()
        } catch (failure: CloudTranslationFailure) {
            throw failure
        } catch (_: Exception) {
            throw CloudTranslationFailure(CloudFailureCode.STORAGE)
        }
    }

    private fun checkSelectionValid(validity: SelectionValidity): Boolean =
        try {
            validity.isValid()
        } catch (failure: CloudTranslationFailure) {
            throw failure
        } catch (_: Exception) {
            false
        }

    private fun prepareAttemptLocked(
        provider: CloudProvider,
        attempted: MutableSet<CloudProvider>,
        phase: TranslationPhase,
    ): PreparedAttempt {
        val accountRevision = runStore { store.getAccountRevision(provider) }
        val adapter = requireAdapter(provider)
        attempted.add(provider)
        progress = TranslationProgress(phase = phase, provider = provider)
        return PreparedAttempt(
            provider = provider,
            accountRevision = accountRevision,
            adapter = adapter,
        )
    }

    private fun selectAndPersistFallbackLocked(attempted: Set<CloudProvider>): CloudProvider {
        val next = CloudProvider.FIXED_ORDER.firstOrNull { candidate ->
            candidate !in attempted &&
                runStore {
                    store.getAvailability(candidate).state != AvailabilityState.EXHAUSTED &&
                        store.isConfigured(candidate)
                }
        } ?: throw CloudTranslationFailure(CloudFailureCode.EXHAUSTED)
        runStore { store.setCurrent(next) }
        return next
    }

    private fun commitAvailabilityLocked(
        operation: ActiveOperation,
        provider: CloudProvider,
        expectedAccountRevision: Long,
        availability: ProviderAvailability,
    ) {
        val committed = runStore {
            store.setAvailabilityIfRevisionMatches(
                provider = provider,
                expectedAccountRevision = expectedAccountRevision,
                availability = availability,
            )
        }
        if (!committed) {
            operation.cancel()
            throw CloudTranslationFailure(CloudFailureCode.CANCELLED)
        }
    }

    private fun createCheckContext(
        provider: CloudProvider,
        operation: ActiveOperation,
        expectedAccountRevision: Long,
    ): TranslationRequestContext = object : TranslationRequestContext {
        override val isCancelled: Boolean
            get() = !isCheckValid(provider, operation, expectedAccountRevision)

        override fun isCurrent(): Boolean =
            isCheckValid(provider, operation, expectedAccountRevision)
    }

    private fun createTranslateContext(
        operation: ActiveOperation,
        validity: SelectionValidity,
        provider: CloudProvider,
        expectedAccountRevision: Long,
    ): TranslationRequestContext = object : TranslationRequestContext {
        override val isCancelled: Boolean
            get() = !isTranslateValid(operation, validity, provider, expectedAccountRevision)

        override fun isCurrent(): Boolean =
            isTranslateValid(operation, validity, provider, expectedAccountRevision)
    }

    private fun handleCheckCancellation(
        provider: CloudProvider,
        operation: ActiveOperation,
        expectedAccountRevision: Long,
    ): Nothing {
        val wasValid = synchronized(lock) {
            val valid = isCheckValidLocked(provider, operation, expectedAccountRevision)
            operation.cancel()
            if (activeChecks[provider] === operation) {
                activeChecks.remove(provider)
            }
            valid
        }
        if (!wasValid) {
            throw CloudTranslationFailure(CloudFailureCode.CANCELLED)
        }
        throw CancellationException(CloudFailureCode.CANCELLED.wireId)
    }

    private fun handleTranslateCancellation(
        operation: ActiveOperation,
        validity: SelectionValidity,
        provider: CloudProvider,
        expectedAccountRevision: Long,
    ): Nothing {
        val wasValid = synchronized(lock) {
            val valid = isTranslateValidLocked(operation, validity, provider, expectedAccountRevision)
            operation.cancel()
            if (activeTranslate === operation) {
                activeTranslate = null
                progress = TranslationProgress(phase = TranslationPhase.IDLE, provider = null)
            }
            valid
        }
        if (!wasValid) {
            throw CloudTranslationFailure(CloudFailureCode.CANCELLED)
        }
        throw CancellationException(CloudFailureCode.CANCELLED.wireId)
    }

    private fun isCheckValid(
        provider: CloudProvider,
        operation: ActiveOperation,
        expectedAccountRevision: Long,
    ): Boolean = synchronized(lock) {
        isCheckValidLocked(provider, operation, expectedAccountRevision)
    }

    private fun isCheckValidLocked(
        provider: CloudProvider,
        operation: ActiveOperation,
        expectedAccountRevision: Long,
    ): Boolean {
        if (operation.cancelled.get() || operation.epoch != epoch || activeChecks[provider] !== operation) {
            return false
        }
        val currentRevision = runStore { store.getAccountRevision(provider) }
        if (currentRevision != expectedAccountRevision) {
            operation.cancel()
            return false
        }
        if (!runStore { store.isConfigured(provider) }) {
            operation.cancel()
            return false
        }
        return true
    }

    private fun ensureCheckValid(
        provider: CloudProvider,
        operation: ActiveOperation,
        expectedAccountRevision: Long,
    ) {
        synchronized(lock) {
            ensureCheckValidLocked(provider, operation, expectedAccountRevision)
        }
    }

    private fun ensureCheckValidLocked(
        provider: CloudProvider,
        operation: ActiveOperation,
        expectedAccountRevision: Long,
    ) {
        if (!isCheckValidLocked(provider, operation, expectedAccountRevision)) {
            operation.cancel()
            throw CloudTranslationFailure(CloudFailureCode.CANCELLED)
        }
    }

    private fun isTranslateValid(
        operation: ActiveOperation,
        validity: SelectionValidity,
        provider: CloudProvider? = null,
        expectedAccountRevision: Long? = null,
    ): Boolean = synchronized(lock) {
        isTranslateValidLocked(operation, validity, provider, expectedAccountRevision)
    }

    private fun isTranslateValidLocked(
        operation: ActiveOperation,
        validity: SelectionValidity,
        provider: CloudProvider? = null,
        expectedAccountRevision: Long? = null,
    ): Boolean {
        if (operation.cancelled.get() || operation.epoch != epoch || activeTranslate !== operation) {
            return false
        }
        if (!checkSelectionValid(validity)) {
            operation.cancel()
            return false
        }
        if (provider != null && expectedAccountRevision != null) {
            val currentRevision = runStore { store.getAccountRevision(provider) }
            if (currentRevision != expectedAccountRevision) {
                operation.cancel()
                return false
            }
            if (!runStore { store.isConfigured(provider) }) {
                operation.cancel()
                return false
            }
        }
        return true
    }

    private fun ensureTranslateValid(
        operation: ActiveOperation,
        validity: SelectionValidity,
        provider: CloudProvider? = null,
        expectedAccountRevision: Long? = null,
    ) {
        synchronized(lock) {
            ensureTranslateValidLocked(operation, validity, provider, expectedAccountRevision)
        }
    }

    private fun ensureTranslateValidLocked(
        operation: ActiveOperation,
        validity: SelectionValidity,
        provider: CloudProvider? = null,
        expectedAccountRevision: Long? = null,
    ) {
        if (!isTranslateValidLocked(operation, validity, provider, expectedAccountRevision)) {
            operation.cancel()
            throw CloudTranslationFailure(CloudFailureCode.CANCELLED)
        }
    }
}
