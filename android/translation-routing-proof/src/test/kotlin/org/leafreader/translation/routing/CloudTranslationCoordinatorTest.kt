package org.leafreader.translation.routing

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.fail
import org.junit.jupiter.api.Test

/**
 * Supplemental A14 core unit tests covering invariants beyond the 19-case shared routing matrix:
 * bounded selection/output admission, local-provider rejection, concurrency/superseding races,
 * account-revision guards, storage-error propagation, and privacy/zero-footprint guarantees.
 */
class CloudTranslationCoordinatorTest {

    private class StubAdapter(
        var onTranslate: suspend (String, TranslationRequestContext) -> AdapterTranslationResult = { _, _ ->
            AdapterTranslationResult("Synthetic English: ok")
        },
        var onCheck: suspend (TranslationRequestContext) -> ProviderAvailability = {
            ProviderAvailability(AvailabilityState.AVAILABLE)
        },
    ) : CloudTranslationAdapter {
        var translateCalls = 0
        var checkCalls = 0

        override suspend fun translate(
            text: String,
            context: TranslationRequestContext,
        ): AdapterTranslationResult {
            translateCalls += 1
            return onTranslate(text, context)
        }

        override suspend fun checkAvailability(
            context: TranslationRequestContext,
        ): ProviderAvailability {
            checkCalls += 1
            return onCheck(context)
        }
    }

    private fun setup(
        configured: List<CloudProvider> = listOf(CloudProvider.MICROSOFT, CloudProvider.DEEPL),
        store: InMemoryTranslationStateStore = InMemoryTranslationStateStore(),
    ): Triple<CloudTranslationCoordinator, InMemoryTranslationStateStore, Map<CloudProvider, StubAdapter>> {
        val adapters = CloudProvider.FIXED_ORDER.associateWith { StubAdapter() }
        val coordinator = CloudTranslationCoordinator(store = store, adapters = adapters)
        for (provider in configured) {
            coordinator.onAccountSaved(provider)
        }
        if (configured.isNotEmpty()) {
            coordinator.setCurrentProvider(configured.first())
        }
        return Triple(coordinator, store, adapters)
    }

    @Test
    fun `rejects local and retired provider IDs at the Android contract boundary`() {
        for (rejected in listOf("ollama", "aws", "", "unknown")) {
            val failure = try {
                CloudProvider.fromWireId(rejected)
                fail("Expected CloudProvider.fromWireId('$rejected') to throw")
            } catch (e: CloudTranslationFailure) {
                e
            }
            assertEquals(CloudFailureCode.INVALID_REQUEST, failure.code)
        }
    }

    @Test
    fun `enforces 5000-char selection admission and 20000-char output bounds`() = runBlocking {
        val (coordinator, store, adapters) = setup()

        val blankFailure = assertThrowsFailure { coordinator.translate("   \n\t  ") }
        assertEquals(CloudFailureCode.INVALID_REQUEST, blankFailure.code)

        val oversizedFailure = assertThrowsFailure {
            coordinator.translate("a".repeat(TranslationLimits.MAX_SELECTION_CHARS + 1))
        }
        assertEquals(CloudFailureCode.INVALID_REQUEST, oversizedFailure.code)
        assertEquals(0, adapters.getValue(CloudProvider.MICROSOFT).translateCalls)

        // Exact 5,000-char selection is admitted.
        val exactSelection = "a".repeat(TranslationLimits.MAX_SELECTION_CHARS)
        val exactOutput = "b".repeat(TranslationLimits.MAX_OUTPUT_CHARS)
        adapters.getValue(CloudProvider.MICROSOFT).onTranslate = { _, _ ->
            AdapterTranslationResult(exactOutput)
        }
        val admitted = coordinator.translate(exactSelection)
        assertEquals(CloudProvider.MICROSOFT, admitted.provider)
        assertEquals(TranslationLimits.MAX_OUTPUT_CHARS, admitted.text.length)

        // Blank and oversized (> 20,000 chars) outputs fail without fallback.
        store.setAvailability(CloudProvider.MICROSOFT, ProviderAvailability(AvailabilityState.UNKNOWN))
        adapters.getValue(CloudProvider.MICROSOFT).onTranslate = { _, _ ->
            AdapterTranslationResult("   ")
        }
        assertEquals(
            CloudFailureCode.INVALID_OUTPUT,
            assertThrowsFailure { coordinator.translate("Hallo") }.code,
        )
        assertEquals(AvailabilityState.UNKNOWN, store.getAvailability(CloudProvider.MICROSOFT).state)
        assertEquals(0, adapters.getValue(CloudProvider.DEEPL).translateCalls)

        adapters.getValue(CloudProvider.MICROSOFT).onTranslate = { _, _ ->
            AdapterTranslationResult("x".repeat(TranslationLimits.MAX_OUTPUT_CHARS + 1))
        }
        assertEquals(
            CloudFailureCode.INVALID_OUTPUT,
            assertThrowsFailure { coordinator.translate("Hallo") }.code,
        )
        assertEquals(0, adapters.getValue(CloudProvider.DEEPL).translateCalls)
    }

    @Test
    fun `repeated translate supersedes an in-flight translation and discards stale result`() = runBlocking {
        val (coordinator, _, adapters) = setup()
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<AdapterTranslationResult>()
        var firstContext: TranslationRequestContext? = null

        var call = 0
        adapters.getValue(CloudProvider.MICROSOFT).onTranslate = { _, context ->
            call += 1
            if (call == 1) {
                firstContext = context
                started.complete(Unit)
                gate.await()
            } else {
                AdapterTranslationResult("Synthetic English: second")
            }
        }

        val first = async { runCatching { coordinator.translate("Hallo") } }
        started.await()

        val second = coordinator.translate("Hallo")
        assertEquals("Synthetic English: second", second.text)
        assertTrue(requireNotNull(firstContext).isCancelled)

        gate.complete(AdapterTranslationResult("Synthetic English: stale"))
        val firstFailure = first.await().exceptionOrNull() as? CloudTranslationFailure
            ?: throw AssertionError("Expected CloudTranslationFailure")
        assertEquals(CloudFailureCode.CANCELLED, firstFailure.code)
        assertEquals(
            TranslationProgress(TranslationPhase.COMPLETE, CloudProvider.MICROSOFT),
            coordinator.getProgress(),
        )
    }

    @Test
    fun `manual provider switch wins over delayed exhaustion without fallback`() = runBlocking {
        val (coordinator, store, adapters) = setup()
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        var capturedContext: TranslationRequestContext? = null

        adapters.getValue(CloudProvider.MICROSOFT).onTranslate = { _, context ->
            capturedContext = context
            started.complete(Unit)
            gate.await()
            throw CloudTranslationFailure(CloudFailureCode.EXHAUSTED)
        }

        val translating = async { runCatching { coordinator.translate("Hallo") } }
        started.await()

        coordinator.setCurrentProvider(CloudProvider.DEEPL)
        assertTrue(requireNotNull(capturedContext).isCancelled)

        gate.complete(Unit)
        val failure = translating.await().exceptionOrNull() as? CloudTranslationFailure
            ?: throw AssertionError("Expected CloudTranslationFailure")
        assertEquals(CloudFailureCode.CANCELLED, failure.code)
        assertEquals(CloudProvider.DEEPL, store.getCurrent())
        assertEquals(AvailabilityState.UNKNOWN, store.getAvailability(CloudProvider.MICROSOFT).state)
        assertEquals(0, adapters.getValue(CloudProvider.DEEPL).translateCalls)
        assertEquals(TranslationProgress(TranslationPhase.IDLE, null), coordinator.getProgress())
    }

    @Test
    fun `account replacement and removal invalidate in-flight checks and translations via revision guards`() = runBlocking {
        val (coordinator, store, adapters) = setup()
        val checkStarted = CompletableDeferred<Unit>()
        val checkGate = CompletableDeferred<ProviderAvailability>()

        adapters.getValue(CloudProvider.DEEPL).onCheck = {
            checkStarted.complete(Unit)
            checkGate.await()
        }

        val checking = async { runCatching { coordinator.checkAvailability(CloudProvider.DEEPL) } }
        checkStarted.await()

        // Replacing credentials bumps account revision and resets availability to UNKNOWN.
        coordinator.onAccountSaved(CloudProvider.DEEPL)
        checkGate.complete(ProviderAvailability(AvailabilityState.EXHAUSTED))

        val checkFailure = checking.await().exceptionOrNull() as? CloudTranslationFailure
            ?: throw AssertionError("Expected CloudTranslationFailure")
        assertEquals(CloudFailureCode.CANCELLED, checkFailure.code)
        assertEquals(AvailabilityState.UNKNOWN, store.getAvailability(CloudProvider.DEEPL).state)

        // Removing the current provider cancels an in-flight translation and clears current to null.
        val translateStarted = CompletableDeferred<Unit>()
        val translateGate = CompletableDeferred<AdapterTranslationResult>()
        adapters.getValue(CloudProvider.MICROSOFT).onTranslate = { _, _ ->
            translateStarted.complete(Unit)
            translateGate.await()
        }

        val translating = async { runCatching { coordinator.translate("Hallo") } }
        translateStarted.await()

        coordinator.onAccountRemoved(CloudProvider.MICROSOFT)
        translateGate.complete(AdapterTranslationResult("Synthetic English: old"))

        val translateFailure = translating.await().exceptionOrNull() as? CloudTranslationFailure
            ?: throw AssertionError("Expected CloudTranslationFailure")
        assertEquals(CloudFailureCode.CANCELLED, translateFailure.code)
        assertNull(store.getCurrent())
    }

    @Test
    fun `translation invalidates an older in-flight availability check so it cannot undo new exhaustion`() = runBlocking {
        val (coordinator, store, adapters) = setup()
        val checkStarted = CompletableDeferred<Unit>()
        val checkGate = CompletableDeferred<ProviderAvailability>()

        adapters.getValue(CloudProvider.MICROSOFT).onCheck = {
            checkStarted.complete(Unit)
            checkGate.await()
        }
        adapters.getValue(CloudProvider.MICROSOFT).onTranslate = { _, _ ->
            throw CloudTranslationFailure(CloudFailureCode.EXHAUSTED)
        }
        adapters.getValue(CloudProvider.DEEPL).onTranslate = { _, _ ->
            AdapterTranslationResult("Synthetic English: recovered via fallback")
        }

        val checking = async { runCatching { coordinator.checkAvailability(CloudProvider.MICROSOFT) } }
        checkStarted.await()

        val result = coordinator.translate("Hallo")
        assertEquals(CloudProvider.DEEPL, result.provider)

        checkGate.complete(ProviderAvailability(AvailabilityState.AVAILABLE))
        val checkFailure = checking.await().exceptionOrNull() as? CloudTranslationFailure
            ?: throw AssertionError("Expected CloudTranslationFailure")
        assertEquals(CloudFailureCode.CANCELLED, checkFailure.code)
        assertEquals(AvailabilityState.EXHAUSTED, store.getAvailability(CloudProvider.MICROSOFT).state)
    }

    @Test
    fun `propagates storage failure during fallback scan without skipping or switching current`() = runBlocking {
        var failDeepLStorage = false
        val baseStore = InMemoryTranslationStateStore()
        val store = object : TranslationStateStore by baseStore {
            override fun isConfigured(provider: CloudProvider): Boolean {
                if (failDeepLStorage && provider == CloudProvider.DEEPL) {
                    throw CloudTranslationFailure(CloudFailureCode.STORAGE)
                }
                return baseStore.isConfigured(provider)
            }
        }

        val adapters = CloudProvider.FIXED_ORDER.associateWith { StubAdapter() }
        val coordinator = CloudTranslationCoordinator(store = store, adapters = adapters)
        coordinator.onAccountSaved(CloudProvider.MICROSOFT)
        coordinator.onAccountSaved(CloudProvider.DEEPL)
        coordinator.setCurrentProvider(CloudProvider.MICROSOFT)

        adapters.getValue(CloudProvider.MICROSOFT).onTranslate = { _, _ ->
            throw CloudTranslationFailure(CloudFailureCode.EXHAUSTED)
        }
        failDeepLStorage = true

        val failure = assertThrowsFailure { coordinator.translate("Hallo") }
        assertEquals(CloudFailureCode.STORAGE, failure.code)
        assertEquals(CloudProvider.MICROSOFT, baseStore.getCurrent())
        assertEquals(0, adapters.getValue(CloudProvider.DEEPL).translateCalls)
    }

    @Test
    fun `leaves zero footprint of selected or translated text in store, snapshot, progress, or exceptions`() = runBlocking {
        val (coordinator, store, adapters) = setup()
        val secretSelection = "Private German passage sentinel 9f3c2a"
        val secretTranslation = "Synthetic English: private output sentinel 7d4e1b"

        adapters.getValue(CloudProvider.MICROSOFT).onTranslate = { _, _ ->
            AdapterTranslationResult(secretTranslation)
        }
        val result = coordinator.translate(secretSelection)
        assertEquals(secretTranslation, result.text)

        val surfaces = listOf(
            store.dumpStateForPrivacyAudit(),
            coordinator.getProviders().toString(),
            coordinator.getProgress().toString(),
        )
        for (surface in surfaces) {
            assertFalse(surface.contains(secretSelection))
            assertFalse(surface.contains(secretTranslation))
        }

        // Unhandled adapter errors are normalized to a bare failure code without leaking messages.
        adapters.getValue(CloudProvider.MICROSOFT).onTranslate = { _, _ ->
            throw IllegalStateException("raw vendor payload containing $secretSelection")
        }
        val failure = assertThrowsFailure { coordinator.translate(secretSelection) }
        assertEquals(CloudFailureCode.SERVICE_ERROR, failure.code)
        assertEquals("service_error", failure.message)
        assertNull(failure.cause)
        assertFalse(failure.message.orEmpty().contains(secretSelection))
    }

    @Test
    fun `onAccountSaved linearizes cancel and store mutation against completing translate`() = runBlocking {
        val baseStore = InMemoryTranslationStateStore()
        val enteredMarkConfigured = CountDownLatch(1)
        val releaseMarkConfigured = CountDownLatch(1)
        val gateMarkConfigured = AtomicBoolean(false)

        val store = object : TranslationStateStore by baseStore {
            override fun markConfigured(provider: CloudProvider) {
                if (provider == CloudProvider.MICROSOFT && gateMarkConfigured.compareAndSet(true, false)) {
                    enteredMarkConfigured.countDown()
                    assertTrue(releaseMarkConfigured.await(5, TimeUnit.SECONDS))
                }
                baseStore.markConfigured(provider)
            }
        }

        val adapters = CloudProvider.FIXED_ORDER.associateWith { StubAdapter() }
        val coordinator = CloudTranslationCoordinator(store = store, adapters = adapters)
        coordinator.onAccountSaved(CloudProvider.MICROSOFT)
        coordinator.setCurrentProvider(CloudProvider.MICROSOFT)

        val translateStarted = CompletableDeferred<Unit>()
        val translateGate = CompletableDeferred<AdapterTranslationResult>()
        val adapterReturning = CountDownLatch(1)
        adapters.getValue(CloudProvider.MICROSOFT).onTranslate = { _, _ ->
            translateStarted.complete(Unit)
            val result = translateGate.await()
            adapterReturning.countDown()
            result
        }

        val executor = Executors.newFixedThreadPool(2)
        val dispatcher = executor.asCoroutineDispatcher()
        try {
            val translating = async(dispatcher) { runCatching { coordinator.translate("Hallo Welt.") } }
            translateStarted.await()

            gateMarkConfigured.set(true)
            val saving = async(dispatcher) { coordinator.onAccountSaved(CloudProvider.MICROSOFT) }
            assertTrue(enteredMarkConfigured.await(5, TimeUnit.SECONDS))

            // Adapter resumes and races toward commit while onAccountSaved holds the coordinator critical section.
            translateGate.complete(AdapterTranslationResult("Synthetic English: stale"))
            assertTrue(adapterReturning.await(5, TimeUnit.SECONDS))
            releaseMarkConfigured.countDown()

            val snapshot = saving.await()
            val failure = translating.await().exceptionOrNull() as? CloudTranslationFailure
                ?: throw AssertionError("Expected CloudTranslationFailure")
            assertEquals(CloudFailureCode.CANCELLED, failure.code)
            assertEquals(
                AvailabilityState.UNKNOWN,
                snapshot.providers.first { it.provider == CloudProvider.MICROSOFT }.availability,
            )
            assertEquals(AvailabilityState.UNKNOWN, baseStore.getAvailability(CloudProvider.MICROSOFT).state)
            assertEquals(TranslationProgress(TranslationPhase.IDLE, null), coordinator.getProgress())
        } finally {
            releaseMarkConfigured.countDown()
            dispatcher.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun `setCurrentProvider linearizes cancel and switch against exhausting translate fallback`() = runBlocking {
        val baseStore = InMemoryTranslationStateStore()
        val enteredSetCurrent = CountDownLatch(1)
        val releaseSetCurrent = CountDownLatch(1)
        val gateSetCurrent = AtomicBoolean(false)

        val store = object : TranslationStateStore by baseStore {
            override fun setCurrent(provider: CloudProvider?) {
                if (provider == CloudProvider.DEEPL && gateSetCurrent.compareAndSet(true, false)) {
                    enteredSetCurrent.countDown()
                    assertTrue(releaseSetCurrent.await(5, TimeUnit.SECONDS))
                }
                baseStore.setCurrent(provider)
            }
        }

        val adapters = CloudProvider.FIXED_ORDER.associateWith { StubAdapter() }
        val coordinator = CloudTranslationCoordinator(store = store, adapters = adapters)
        coordinator.onAccountSaved(CloudProvider.MICROSOFT)
        coordinator.onAccountSaved(CloudProvider.ZPK)
        coordinator.onAccountSaved(CloudProvider.DEEPL)
        coordinator.setCurrentProvider(CloudProvider.MICROSOFT)

        val translateStarted = CompletableDeferred<Unit>()
        val translateGate = CompletableDeferred<Unit>()
        val adapterThrowing = CountDownLatch(1)
        adapters.getValue(CloudProvider.MICROSOFT).onTranslate = { _, _ ->
            translateStarted.complete(Unit)
            translateGate.await()
            adapterThrowing.countDown()
            throw CloudTranslationFailure(CloudFailureCode.EXHAUSTED)
        }

        val executor = Executors.newFixedThreadPool(2)
        val dispatcher = executor.asCoroutineDispatcher()
        try {
            val translating = async(dispatcher) { runCatching { coordinator.translate("Hallo Welt.") } }
            translateStarted.await()

            gateSetCurrent.set(true)
            val switching = async(dispatcher) { coordinator.setCurrentProvider(CloudProvider.DEEPL) }
            assertTrue(enteredSetCurrent.await(5, TimeUnit.SECONDS))

            translateGate.complete(Unit)
            assertTrue(adapterThrowing.await(5, TimeUnit.SECONDS))
            releaseSetCurrent.countDown()

            val snapshot = switching.await()
            val failure = translating.await().exceptionOrNull() as? CloudTranslationFailure
                ?: throw AssertionError("Expected CloudTranslationFailure")
            assertEquals(CloudFailureCode.CANCELLED, failure.code)
            assertEquals(CloudProvider.DEEPL, snapshot.current)
            assertEquals(CloudProvider.DEEPL, baseStore.getCurrent())
            assertEquals(AvailabilityState.UNKNOWN, baseStore.getAvailability(CloudProvider.MICROSOFT).state)
            assertEquals(0, adapters.getValue(CloudProvider.ZPK).translateCalls)
            assertEquals(0, adapters.getValue(CloudProvider.DEEPL).translateCalls)
            assertEquals(TranslationProgress(TranslationPhase.IDLE, null), coordinator.getProgress())
        } finally {
            releaseSetCurrent.countDown()
            dispatcher.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun `onAccountRemoved linearizes against initial checkAvailability dispatch and prevents adapter call`() = runBlocking {
        val baseStore = InMemoryTranslationStateStore()
        val enteredRemove = CountDownLatch(1)
        val releaseRemove = CountDownLatch(1)
        val gateRemove = AtomicBoolean(false)

        val store = object : TranslationStateStore by baseStore {
            override fun removeConfiguration(provider: CloudProvider) {
                if (provider == CloudProvider.DEEPL && gateRemove.compareAndSet(true, false)) {
                    enteredRemove.countDown()
                    assertTrue(releaseRemove.await(5, TimeUnit.SECONDS))
                }
                baseStore.removeConfiguration(provider)
            }
        }

        val adapters = CloudProvider.FIXED_ORDER.associateWith { StubAdapter() }
        val coordinator = CloudTranslationCoordinator(store = store, adapters = adapters)
        coordinator.onAccountSaved(CloudProvider.DEEPL)

        val executor = Executors.newFixedThreadPool(2)
        val dispatcher = executor.asCoroutineDispatcher()
        try {
            gateRemove.set(true)
            val removing = async(dispatcher) { coordinator.onAccountRemoved(CloudProvider.DEEPL) }
            assertTrue(enteredRemove.await(5, TimeUnit.SECONDS))

            val checkDispatched = CountDownLatch(1)
            val checking = async(dispatcher) {
                checkDispatched.countDown()
                runCatching { coordinator.checkAvailability(CloudProvider.DEEPL) }
            }
            assertTrue(checkDispatched.await(5, TimeUnit.SECONDS))

            releaseRemove.countDown()

            val removeSnapshot = removing.await()
            assertFalse(removeSnapshot.providers.first { it.provider == CloudProvider.DEEPL }.configured)

            val failure = checking.await().exceptionOrNull() as? CloudTranslationFailure
                ?: throw AssertionError("Expected CloudTranslationFailure")
            assertEquals(CloudFailureCode.NOT_CONFIGURED, failure.code)
            assertEquals(0, adapters.getValue(CloudProvider.DEEPL).checkCalls)
        } finally {
            releaseRemove.countDown()
            dispatcher.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun `onAccountRemoved linearizes against in-flight checkAvailability commit`() = runBlocking {
        val baseStore = InMemoryTranslationStateStore()
        val enteredRemove = CountDownLatch(1)
        val releaseRemove = CountDownLatch(1)
        val gateRemove = AtomicBoolean(false)

        val store = object : TranslationStateStore by baseStore {
            override fun removeConfiguration(provider: CloudProvider) {
                if (provider == CloudProvider.DEEPL && gateRemove.compareAndSet(true, false)) {
                    enteredRemove.countDown()
                    assertTrue(releaseRemove.await(5, TimeUnit.SECONDS))
                }
                baseStore.removeConfiguration(provider)
            }
        }

        val adapters = CloudProvider.FIXED_ORDER.associateWith { StubAdapter() }
        val coordinator = CloudTranslationCoordinator(store = store, adapters = adapters)
        coordinator.onAccountSaved(CloudProvider.DEEPL)

        val checkStarted = CompletableDeferred<Unit>()
        val checkGate = CompletableDeferred<ProviderAvailability>()
        val adapterReturning = CountDownLatch(1)
        adapters.getValue(CloudProvider.DEEPL).onCheck = {
            checkStarted.complete(Unit)
            val result = checkGate.await()
            adapterReturning.countDown()
            result
        }

        val executor = Executors.newFixedThreadPool(2)
        val dispatcher = executor.asCoroutineDispatcher()
        try {
            val checking = async(dispatcher) { runCatching { coordinator.checkAvailability(CloudProvider.DEEPL) } }
            checkStarted.await()

            gateRemove.set(true)
            val removing = async(dispatcher) { coordinator.onAccountRemoved(CloudProvider.DEEPL) }
            assertTrue(enteredRemove.await(5, TimeUnit.SECONDS))

            checkGate.complete(ProviderAvailability(AvailabilityState.AVAILABLE))
            assertTrue(adapterReturning.await(5, TimeUnit.SECONDS))
            releaseRemove.countDown()

            removing.await()
            val failure = checking.await().exceptionOrNull() as? CloudTranslationFailure
                ?: throw AssertionError("Expected CloudTranslationFailure")
            assertEquals(CloudFailureCode.CANCELLED, failure.code)
            assertFalse(baseStore.isConfigured(CloudProvider.DEEPL))
            assertEquals(AvailabilityState.UNKNOWN, baseStore.getAvailability(CloudProvider.DEEPL).state)
        } finally {
            releaseRemove.countDown()
            dispatcher.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun `coordinator never holds lock across suspending translate or checkAvailability adapter calls`() = runBlocking {
        val (coordinator, store, adapters) = setup()

        val translateStarted = CompletableDeferred<Unit>()
        val translateGate = CompletableDeferred<AdapterTranslationResult>()
        adapters.getValue(CloudProvider.MICROSOFT).onTranslate = { _, _ ->
            translateStarted.complete(Unit)
            translateGate.await()
        }

        val executor = Executors.newFixedThreadPool(2)
        val dispatcher = executor.asCoroutineDispatcher()
        try {
            val translating = async(dispatcher) { runCatching { coordinator.translate("Hallo Welt.") } }
            translateStarted.await()

            // Synchronous coordinator queries and mutations must complete immediately while adapter is suspended.
            val syncCompleted = CountDownLatch(1)
            val syncTask = async(dispatcher) {
                assertEquals(TranslationPhase.TRANSLATING, coordinator.getProgress().phase)
                assertEquals(CloudProvider.MICROSOFT, coordinator.getProviders().current)
                coordinator.setCurrentProvider(CloudProvider.DEEPL)
                coordinator.onAccountSaved(CloudProvider.ZPK)
                coordinator.cancel()
                syncCompleted.countDown()
            }
            assertTrue(syncCompleted.await(5, TimeUnit.SECONDS))
            syncTask.await()

            translateGate.complete(AdapterTranslationResult("Synthetic English: stale"))
            val translateFailure = translating.await().exceptionOrNull() as? CloudTranslationFailure
                ?: throw AssertionError("Expected CloudTranslationFailure")
            assertEquals(CloudFailureCode.CANCELLED, translateFailure.code)
            assertEquals(CloudProvider.DEEPL, store.getCurrent())

            // Same non-blocking guarantee during suspended checkAvailability.
            val checkStarted = CompletableDeferred<Unit>()
            val checkGate = CompletableDeferred<ProviderAvailability>()
            adapters.getValue(CloudProvider.DEEPL).onCheck = {
                checkStarted.complete(Unit)
                checkGate.await()
            }
            val checking = async(dispatcher) { runCatching { coordinator.checkAvailability(CloudProvider.DEEPL) } }
            checkStarted.await()

            val checkSyncCompleted = CountDownLatch(1)
            val checkSyncTask = async(dispatcher) {
                coordinator.getProviders()
                coordinator.cancel()
                checkSyncCompleted.countDown()
            }
            assertTrue(checkSyncCompleted.await(5, TimeUnit.SECONDS))
            checkSyncTask.await()

            checkGate.complete(ProviderAvailability(AvailabilityState.AVAILABLE))
            val checkFailure = checking.await().exceptionOrNull() as? CloudTranslationFailure
                ?: throw AssertionError("Expected CloudTranslationFailure")
            assertEquals(CloudFailureCode.CANCELLED, checkFailure.code)
            assertEquals(AvailabilityState.UNKNOWN, store.getAvailability(CloudProvider.DEEPL).state)
        } finally {
            dispatcher.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun `direct pre-commit store revision change cancels translate and checkAvailability without epoch change`() = runBlocking {
        val (coordinator, store, adapters) = setup()

        // 1. Direct store revision bump during translate success (epoch unchanged).
        val translateStarted = CompletableDeferred<Unit>()
        val translateGate = CompletableDeferred<AdapterTranslationResult>()
        adapters.getValue(CloudProvider.MICROSOFT).onTranslate = { _, _ ->
            translateStarted.complete(Unit)
            translateGate.await()
        }

        val translating = async { runCatching { coordinator.translate("Hallo Welt.") } }
        translateStarted.await()
        store.markConfigured(CloudProvider.MICROSOFT) // Direct store write: coordinator epoch does not change.
        translateGate.complete(AdapterTranslationResult("Synthetic English: stale direct rev"))

        val translateFailure = translating.await().exceptionOrNull() as? CloudTranslationFailure
            ?: throw AssertionError("Expected CloudTranslationFailure")
        assertEquals(CloudFailureCode.CANCELLED, translateFailure.code)
        assertEquals(AvailabilityState.UNKNOWN, store.getAvailability(CloudProvider.MICROSOFT).state)
        assertEquals(TranslationProgress(TranslationPhase.IDLE, null), coordinator.getProgress())

        // 2. Direct store revision bump during translate exhaustion prevents persisting exhaustion or fallback.
        val exhaustStarted = CompletableDeferred<Unit>()
        val exhaustGate = CompletableDeferred<Unit>()
        adapters.getValue(CloudProvider.MICROSOFT).onTranslate = { _, _ ->
            exhaustStarted.complete(Unit)
            exhaustGate.await()
            throw CloudTranslationFailure(CloudFailureCode.EXHAUSTED)
        }

        val exhausting = async { runCatching { coordinator.translate("Hallo Welt.") } }
        exhaustStarted.await()
        store.markConfigured(CloudProvider.MICROSOFT) // Direct store write: epoch unchanged.
        exhaustGate.complete(Unit)

        val exhaustFailure = exhausting.await().exceptionOrNull() as? CloudTranslationFailure
            ?: throw AssertionError("Expected CloudTranslationFailure")
        assertEquals(CloudFailureCode.CANCELLED, exhaustFailure.code)
        assertEquals(AvailabilityState.UNKNOWN, store.getAvailability(CloudProvider.MICROSOFT).state)
        assertEquals(CloudProvider.MICROSOFT, store.getCurrent())
        assertEquals(0, adapters.getValue(CloudProvider.DEEPL).translateCalls)

        // 3. Direct store revision bump during checkAvailability prevents writing stale availability.
        val checkStarted = CompletableDeferred<Unit>()
        val checkGate = CompletableDeferred<ProviderAvailability>()
        adapters.getValue(CloudProvider.DEEPL).onCheck = {
            checkStarted.complete(Unit)
            checkGate.await()
        }

        val checking = async { runCatching { coordinator.checkAvailability(CloudProvider.DEEPL) } }
        checkStarted.await()
        store.markConfigured(CloudProvider.DEEPL) // Direct store write: epoch unchanged.
        checkGate.complete(ProviderAvailability(AvailabilityState.EXHAUSTED))

        val checkFailure = checking.await().exceptionOrNull() as? CloudTranslationFailure
            ?: throw AssertionError("Expected CloudTranslationFailure")
        assertEquals(CloudFailureCode.CANCELLED, checkFailure.code)
        assertEquals(AvailabilityState.UNKNOWN, store.getAvailability(CloudProvider.DEEPL).state)
    }

    @Test
    fun `conditional store write rejection aborts commit and suppresses result delivery`() = runBlocking {
        val baseStore = InMemoryTranslationStateStore()
        val rejectConditionalWrite = AtomicBoolean(false)
        val store = object : TranslationStateStore by baseStore {
            override fun setAvailabilityIfRevisionMatches(
                provider: CloudProvider,
                expectedAccountRevision: Long,
                availability: ProviderAvailability,
            ): Boolean {
                if (rejectConditionalWrite.get()) {
                    return false
                }
                return baseStore.setAvailabilityIfRevisionMatches(provider, expectedAccountRevision, availability)
            }
        }

        val adapters = CloudProvider.FIXED_ORDER.associateWith { StubAdapter() }
        val coordinator = CloudTranslationCoordinator(store = store, adapters = adapters)
        coordinator.onAccountSaved(CloudProvider.MICROSOFT)
        coordinator.setCurrentProvider(CloudProvider.MICROSOFT)

        rejectConditionalWrite.set(true)
        val translateFailure = assertThrowsFailure { coordinator.translate("Hallo Welt.") }
        assertEquals(CloudFailureCode.CANCELLED, translateFailure.code)
        assertEquals(AvailabilityState.UNKNOWN, baseStore.getAvailability(CloudProvider.MICROSOFT).state)
        assertEquals(TranslationProgress(TranslationPhase.IDLE, null), coordinator.getProgress())

        val checkFailure = assertThrowsFailure { coordinator.checkAvailability(CloudProvider.MICROSOFT) }
        assertEquals(CloudFailureCode.CANCELLED, checkFailure.code)
        assertEquals(AvailabilityState.UNKNOWN, baseStore.getAvailability(CloudProvider.MICROSOFT).state)
    }

    @Test
    fun `concurrent cancel and direct account revision guard ZPK diagnostic before probe is sent`() = runBlocking {
        val (coordinator, store, adapters) = setup(
            configured = listOf(CloudProvider.ZPK, CloudProvider.TRADUCK),
        )
        val diagnosticCount = AtomicInteger(0)

        // 1. Concurrent cancel before ZPK diagnostic probe.
        val beforeDiagnostic1 = CompletableDeferred<Unit>()
        val proceedDiagnostic1 = CompletableDeferred<Unit>()
        adapters.getValue(CloudProvider.ZPK).onTranslate = { _, context ->
            beforeDiagnostic1.complete(Unit)
            proceedDiagnostic1.await()
            if (!context.isCurrent()) {
                throw CloudTranslationFailure(CloudFailureCode.CANCELLED)
            }
            diagnosticCount.incrementAndGet()
            throw CloudTranslationFailure(CloudFailureCode.EXHAUSTED)
        }

        val first = async { runCatching { coordinator.translate("Hallo Welt.") } }
        beforeDiagnostic1.await()
        coordinator.cancel()
        proceedDiagnostic1.complete(Unit)

        val firstFailure = first.await().exceptionOrNull() as? CloudTranslationFailure
            ?: throw AssertionError("Expected CloudTranslationFailure")
        assertEquals(CloudFailureCode.CANCELLED, firstFailure.code)
        assertEquals(0, diagnosticCount.get())
        assertEquals(AvailabilityState.UNKNOWN, store.getAvailability(CloudProvider.ZPK).state)
        assertEquals(0, adapters.getValue(CloudProvider.TRADUCK).translateCalls)

        // 2. Direct store revision bump (epoch unchanged) before ZPK diagnostic probe.
        val beforeDiagnostic2 = CompletableDeferred<Unit>()
        val proceedDiagnostic2 = CompletableDeferred<Unit>()
        adapters.getValue(CloudProvider.ZPK).onTranslate = { _, context ->
            beforeDiagnostic2.complete(Unit)
            proceedDiagnostic2.await()
            if (!context.isCurrent()) {
                throw CloudTranslationFailure(CloudFailureCode.CANCELLED)
            }
            diagnosticCount.incrementAndGet()
            throw CloudTranslationFailure(CloudFailureCode.EXHAUSTED)
        }

        val second = async { runCatching { coordinator.translate("Hallo Welt.") } }
        beforeDiagnostic2.await()
        store.markConfigured(CloudProvider.ZPK)
        proceedDiagnostic2.complete(Unit)

        val secondFailure = second.await().exceptionOrNull() as? CloudTranslationFailure
            ?: throw AssertionError("Expected CloudTranslationFailure")
        assertEquals(CloudFailureCode.CANCELLED, secondFailure.code)
        assertEquals(0, diagnosticCount.get())
        assertEquals(AvailabilityState.UNKNOWN, store.getAvailability(CloudProvider.ZPK).state)
        assertEquals(0, adapters.getValue(CloudProvider.TRADUCK).translateCalls)
    }

    @Test
    fun `atomic commit linearizes accepted result strictly before a subsequent cancel`() = runBlocking {
        val baseStore = InMemoryTranslationStateStore()
        val enteredCommit = CountDownLatch(1)
        val releaseCommit = CountDownLatch(1)
        val gateCommit = AtomicBoolean(false)

        val store = object : TranslationStateStore by baseStore {
            override fun setAvailabilityIfRevisionMatches(
                provider: CloudProvider,
                expectedAccountRevision: Long,
                availability: ProviderAvailability,
            ): Boolean {
                if (provider == CloudProvider.MICROSOFT &&
                    availability.state == AvailabilityState.AVAILABLE &&
                    gateCommit.compareAndSet(true, false)
                ) {
                    enteredCommit.countDown()
                    assertTrue(releaseCommit.await(5, TimeUnit.SECONDS))
                }
                return baseStore.setAvailabilityIfRevisionMatches(provider, expectedAccountRevision, availability)
            }
        }

        val adapters = CloudProvider.FIXED_ORDER.associateWith { StubAdapter() }
        val coordinator = CloudTranslationCoordinator(store = store, adapters = adapters)
        coordinator.onAccountSaved(CloudProvider.MICROSOFT)
        coordinator.setCurrentProvider(CloudProvider.MICROSOFT)

        val executor = Executors.newFixedThreadPool(2)
        val dispatcher = executor.asCoroutineDispatcher()
        try {
            gateCommit.set(true)
            val translating = async(dispatcher) { coordinator.translate("Hallo Welt.") }
            assertTrue(enteredCommit.await(5, TimeUnit.SECONDS))

            val cancelEntered = CountDownLatch(1)
            val cancelling = async(dispatcher) {
                cancelEntered.countDown()
                coordinator.cancel()
            }
            assertTrue(cancelEntered.await(5, TimeUnit.SECONDS))

            releaseCommit.countDown()

            val result = translating.await()
            cancelling.await()

            assertEquals(CloudProvider.MICROSOFT, result.provider)
            assertEquals("Synthetic English: ok", result.text)
            assertEquals(AvailabilityState.AVAILABLE, baseStore.getAvailability(CloudProvider.MICROSOFT).state)
            assertEquals(TranslationProgress(TranslationPhase.IDLE, null), coordinator.getProgress())
        } finally {
            releaseCommit.countDown()
            dispatcher.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun `unexpected store exceptions normalize to privacy-safe STORAGE across all coordinator paths`() = runBlocking {
        val secretSelection = "Synthetic private German passage 4a9e1f"
        val secretKey = "synthetic-secret-token-8821"
        val rawMessage = "SQLite/Keystore failure leaking $secretKey and $secretSelection"

        fun assertStorageFailure(failure: CloudTranslationFailure) {
            assertEquals(CloudFailureCode.STORAGE, failure.code)
            assertEquals("storage", failure.message)
            assertNull(failure.cause)
            assertTrue(failure.suppressed.isEmpty())
            assertFalse(failure.toString().contains(secretSelection))
            assertFalse(failure.toString().contains(secretKey))
        }

        // Synchronous entry points: getProviders, onAccountSaved, onAccountRemoved, setCurrentProvider.
        run {
            val baseStore = InMemoryTranslationStateStore()
            val failOp = AtomicReference<String?>(null)
            val store = object : TranslationStateStore by baseStore {
                override fun getSnapshot(): TranslationProvidersSnapshot {
                    if (failOp.get() == "getSnapshot") throw IllegalStateException(rawMessage)
                    return baseStore.getSnapshot()
                }

                override fun markConfigured(provider: CloudProvider) {
                    if (failOp.get() == "markConfigured") throw RuntimeException(rawMessage)
                    baseStore.markConfigured(provider)
                }

                override fun removeConfiguration(provider: CloudProvider) {
                    if (failOp.get() == "removeConfiguration") throw RuntimeException(rawMessage)
                    baseStore.removeConfiguration(provider)
                }

                override fun setCurrent(provider: CloudProvider?) {
                    if (failOp.get() == "setCurrent") throw IllegalStateException(rawMessage)
                    baseStore.setCurrent(provider)
                }
            }
            val coordinator = CloudTranslationCoordinator(
                store = store,
                adapters = CloudProvider.FIXED_ORDER.associateWith { StubAdapter() },
            )

            failOp.set("getSnapshot")
            assertStorageFailure(assertThrowsFailure { coordinator.getProviders() })

            failOp.set("markConfigured")
            assertStorageFailure(assertThrowsFailure { coordinator.onAccountSaved(CloudProvider.MICROSOFT) })

            failOp.set("removeConfiguration")
            assertStorageFailure(assertThrowsFailure { coordinator.onAccountRemoved(CloudProvider.MICROSOFT) })

            failOp.set("setCurrent")
            assertStorageFailure(assertThrowsFailure { coordinator.setCurrentProvider(CloudProvider.MICROSOFT) })
        }

        // checkAvailability store failure points (never misclassified as SERVICE_ERROR).
        for (stage in listOf("isConfigured", "getAccountRevision", "getAvailability", "setAvailability", "getSnapshot")) {
            val baseStore = InMemoryTranslationStateStore()
            baseStore.markConfigured(CloudProvider.DEEPL)
            baseStore.setAvailability(CloudProvider.DEEPL, ProviderAvailability(AvailabilityState.EXHAUSTED))
            val armFailure = AtomicBoolean(true)

            val store = object : TranslationStateStore by baseStore {
                override fun isConfigured(provider: CloudProvider): Boolean {
                    if (stage == "isConfigured" && armFailure.get()) throw RuntimeException(rawMessage)
                    return baseStore.isConfigured(provider)
                }

                override fun getAccountRevision(provider: CloudProvider): Long {
                    if (stage == "getAccountRevision" && armFailure.get()) throw IllegalStateException(rawMessage)
                    return baseStore.getAccountRevision(provider)
                }

                override fun getAvailability(provider: CloudProvider): ProviderAvailability {
                    if (stage == "getAvailability" && armFailure.get()) throw RuntimeException(rawMessage)
                    return baseStore.getAvailability(provider)
                }

                override fun setAvailabilityIfRevisionMatches(
                    provider: CloudProvider,
                    expectedAccountRevision: Long,
                    availability: ProviderAvailability,
                ): Boolean {
                    if (stage == "setAvailability" && armFailure.get()) throw RuntimeException(rawMessage)
                    return baseStore.setAvailabilityIfRevisionMatches(provider, expectedAccountRevision, availability)
                }

                override fun getSnapshot(): TranslationProvidersSnapshot {
                    if (stage == "getSnapshot" && armFailure.get()) throw RuntimeException(rawMessage)
                    return baseStore.getSnapshot()
                }
            }

            val adapters = CloudProvider.FIXED_ORDER.associateWith { StubAdapter() }
            adapters.getValue(CloudProvider.DEEPL).onCheck = {
                if (stage == "getAvailability") {
                    ProviderAvailability(AvailabilityState.UNKNOWN)
                } else {
                    ProviderAvailability(AvailabilityState.AVAILABLE)
                }
            }
            val coordinator = CloudTranslationCoordinator(store = store, adapters = adapters)
            assertStorageFailure(assertThrowsFailure { coordinator.checkAvailability(CloudProvider.DEEPL) })
        }

        // translate store failure points (pre-dispatch, context.isCurrent, post-success commit, exhaustion commit, fallback scan/commit).
        for (stage in listOf(
            "getCurrent",
            "isConfigured",
            "getAvailability",
            "getAccountRevision",
            "contextIsCurrent",
            "commitAvailable",
            "commitExhausted",
            "fallbackAvailability",
            "fallbackScan",
            "fallbackSetCurrent",
        )) {
            val baseStore = InMemoryTranslationStateStore()
            baseStore.markConfigured(CloudProvider.MICROSOFT)
            baseStore.markConfigured(CloudProvider.DEEPL)
            baseStore.setCurrent(CloudProvider.MICROSOFT)
            val failNextRevision = AtomicBoolean(false)

            val store = object : TranslationStateStore by baseStore {
                override fun getCurrent(): CloudProvider? {
                    if (stage == "getCurrent") throw RuntimeException(rawMessage)
                    return baseStore.getCurrent()
                }

                override fun isConfigured(provider: CloudProvider): Boolean {
                    if (stage == "isConfigured" && provider == CloudProvider.MICROSOFT) throw RuntimeException(rawMessage)
                    if (stage == "fallbackScan" && provider == CloudProvider.DEEPL) throw RuntimeException(rawMessage)
                    return baseStore.isConfigured(provider)
                }

                override fun getAvailability(provider: CloudProvider): ProviderAvailability {
                    if (stage == "getAvailability" && provider == CloudProvider.MICROSOFT) {
                        throw RuntimeException(rawMessage)
                    }
                    if (stage == "fallbackAvailability" && provider == CloudProvider.DEEPL) {
                        throw RuntimeException(rawMessage)
                    }
                    return baseStore.getAvailability(provider)
                }

                override fun getAccountRevision(provider: CloudProvider): Long {
                    if (stage == "getAccountRevision" && provider == CloudProvider.MICROSOFT) {
                        throw IllegalStateException(rawMessage)
                    }
                    if (stage == "contextIsCurrent" && provider == CloudProvider.MICROSOFT && failNextRevision.get()) {
                        throw IllegalStateException(rawMessage)
                    }
                    return baseStore.getAccountRevision(provider)
                }

                override fun setAvailabilityIfRevisionMatches(
                    provider: CloudProvider,
                    expectedAccountRevision: Long,
                    availability: ProviderAvailability,
                ): Boolean {
                    if (stage == "commitAvailable" && availability.state == AvailabilityState.AVAILABLE) {
                        throw RuntimeException(rawMessage)
                    }
                    if (stage == "commitExhausted" && availability.state == AvailabilityState.EXHAUSTED) {
                        throw RuntimeException(rawMessage)
                    }
                    return baseStore.setAvailabilityIfRevisionMatches(provider, expectedAccountRevision, availability)
                }

                override fun setCurrent(provider: CloudProvider?) {
                    if (stage == "fallbackSetCurrent" && provider == CloudProvider.DEEPL) {
                        throw RuntimeException(rawMessage)
                    }
                    baseStore.setCurrent(provider)
                }
            }

            val adapters = CloudProvider.FIXED_ORDER.associateWith { StubAdapter() }
            if (stage == "contextIsCurrent") {
                adapters.getValue(CloudProvider.MICROSOFT).onTranslate = { _, context ->
                    failNextRevision.set(true)
                    context.isCurrent()
                    AdapterTranslationResult("Synthetic English: unreachable")
                }
            } else if (stage in setOf("commitExhausted", "fallbackAvailability", "fallbackScan", "fallbackSetCurrent")) {
                adapters.getValue(CloudProvider.MICROSOFT).onTranslate = { _, _ ->
                    throw CloudTranslationFailure(CloudFailureCode.EXHAUSTED)
                }
            }
            val coordinator = CloudTranslationCoordinator(store = store, adapters = adapters)
            assertStorageFailure(assertThrowsFailure { coordinator.translate(secretSelection) })
        }
    }

    @Test
    fun `unexpected adapter exceptions normalize to privacy-safe SERVICE_ERROR while domain failures are preserved`() = runBlocking {
        val (coordinator, store, adapters) = setup()
        val secretSelection = "Synthetic German secret 2b7c9d"
        val secretTranslation = "Synthetic English secret 8e1a4c"
        val secretHeader = "Authorization: Bearer synthetic-token-555"

        // Store domain failure NOT_CONFIGURED is preserved (never turned into STORAGE).
        val unconfiguredFailure = assertThrowsFailure { coordinator.setCurrentProvider(CloudProvider.LARA) }
        assertEquals(CloudFailureCode.NOT_CONFIGURED, unconfiguredFailure.code)
        assertNull(unconfiguredFailure.cause)

        // Unexpected adapter checkAvailability exception normalizes to SERVICE_ERROR and preserves EXHAUSTED.
        store.setAvailability(CloudProvider.DEEPL, ProviderAvailability(AvailabilityState.EXHAUSTED))
        adapters.getValue(CloudProvider.DEEPL).onCheck = {
            throw IllegalArgumentException("raw vendor check failure: $secretHeader $secretTranslation")
        }
        val checkFailure = assertThrowsFailure { coordinator.checkAvailability(CloudProvider.DEEPL) }
        assertEquals(CloudFailureCode.SERVICE_ERROR, checkFailure.code)
        assertEquals("service_error", checkFailure.message)
        assertNull(checkFailure.cause)
        assertFalse(checkFailure.toString().contains(secretHeader))
        assertFalse(checkFailure.toString().contains(secretTranslation))
        assertEquals(AvailabilityState.EXHAUSTED, store.getAvailability(CloudProvider.DEEPL).state)

        // Unexpected adapter translate exception normalizes to SERVICE_ERROR without fallback or leak.
        adapters.getValue(CloudProvider.MICROSOFT).onTranslate = { _, _ ->
            throw IllegalStateException("raw vendor translate failure: $secretSelection / $secretHeader")
        }
        val translateFailure = assertThrowsFailure { coordinator.translate(secretSelection) }
        assertEquals(CloudFailureCode.SERVICE_ERROR, translateFailure.code)
        assertEquals("service_error", translateFailure.message)
        assertNull(translateFailure.cause)
        assertFalse(translateFailure.toString().contains(secretSelection))
        assertFalse(translateFailure.toString().contains(secretHeader))
        assertEquals(0, adapters.getValue(CloudProvider.DEEPL).translateCalls)

        // If invalidated concurrently, unexpected adapter exception still resolves to CANCELLED.
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        adapters.getValue(CloudProvider.MICROSOFT).onTranslate = { _, _ ->
            started.complete(Unit)
            gate.await()
            throw IllegalStateException("late failure with $secretSelection")
        }
        val stale = async { runCatching { coordinator.translate(secretSelection) } }
        started.await()
        coordinator.cancel()
        gate.complete(Unit)
        val staleFailure = stale.await().exceptionOrNull() as? CloudTranslationFailure
            ?: throw AssertionError("Expected CloudTranslationFailure")
        assertEquals(CloudFailureCode.CANCELLED, staleFailure.code)
        assertEquals("cancelled", staleFailure.message)
        assertNull(staleFailure.cause)
    }

    private class SyntheticJvmError(message: String) : Error(message)

    @Test
    fun `never catches or suppresses JVM Error from store or adapter and leaves coordinator unwedged`() = runBlocking {
        val baseStore = InMemoryTranslationStateStore()
        val storeError = AtomicReference<Error?>(null)
        val store = object : TranslationStateStore by baseStore {
            override fun getSnapshot(): TranslationProvidersSnapshot {
                storeError.getAndSet(null)?.let { throw it }
                return baseStore.getSnapshot()
            }

            override fun setAvailabilityIfRevisionMatches(
                provider: CloudProvider,
                expectedAccountRevision: Long,
                availability: ProviderAvailability,
            ): Boolean {
                storeError.getAndSet(null)?.let { throw it }
                return baseStore.setAvailabilityIfRevisionMatches(provider, expectedAccountRevision, availability)
            }
        }
        val adapters = CloudProvider.FIXED_ORDER.associateWith { StubAdapter() }
        val coordinator = CloudTranslationCoordinator(store = store, adapters = adapters)
        coordinator.onAccountSaved(CloudProvider.MICROSOFT)
        coordinator.setCurrentProvider(CloudProvider.MICROSOFT)

        // 1. Store JVM Error in synchronous method propagates unaltered.
        val syncError = SyntheticJvmError("synthetic-store-error-1")
        storeError.set(syncError)
        val caughtSync = try {
            coordinator.getProviders()
            fail("Expected SyntheticJvmError")
        } catch (err: SyntheticJvmError) {
            err
        }
        assertSame(syncError, caughtSync)

        // 2. Store JVM Error during translate commit propagates unaltered.
        val commitError = SyntheticJvmError("synthetic-store-commit-error")
        storeError.set(commitError)
        val caughtCommit = try {
            coordinator.translate("Hallo Welt.")
            fail("Expected SyntheticJvmError")
        } catch (err: SyntheticJvmError) {
            err
        }
        assertSame(commitError, caughtCommit)
        assertEquals(TranslationProgress(TranslationPhase.IDLE, null), coordinator.getProgress())

        // 3. Adapter JVM Error during translate propagates unaltered even if operation was cancelled.
        val adapterTranslateError = SyntheticJvmError("synthetic-adapter-translate-error")
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        adapters.getValue(CloudProvider.MICROSOFT).onTranslate = { _, _ ->
            started.complete(Unit)
            gate.await()
            throw adapterTranslateError
        }
        val translating = async(Dispatchers.Default) {
            try {
                coordinator.translate("Hallo Welt.")
                null
            } catch (err: SyntheticJvmError) {
                err
            }
        }
        started.await()
        coordinator.cancel()
        gate.complete(Unit)
        assertSame(adapterTranslateError, translating.await())

        // 4. Adapter JVM Error during checkAvailability propagates unaltered.
        val adapterCheckError = SyntheticJvmError("synthetic-adapter-check-error")
        adapters.getValue(CloudProvider.MICROSOFT).onCheck = { throw adapterCheckError }
        val caughtCheck = try {
            coordinator.checkAvailability(CloudProvider.MICROSOFT)
            fail("Expected SyntheticJvmError")
        } catch (err: SyntheticJvmError) {
            err
        }
        assertSame(adapterCheckError, caughtCheck)

        // 5. Coordinator remains unwedged and operational after Error cleanup.
        adapters.getValue(CloudProvider.MICROSOFT).onTranslate = { _, _ ->
            AdapterTranslationResult("Synthetic English: recovered")
        }
        val recovered = coordinator.translate("Hallo Welt.")
        assertEquals("Synthetic English: recovered", recovered.text)
        assertEquals(TranslationProgress(TranslationPhase.COMPLETE, CloudProvider.MICROSOFT), coordinator.getProgress())
    }

    @Test
    fun `coroutine cancellation preserves structured concurrency and sanitizes cancellation messages`() = runBlocking {
        val (coordinator, store, adapters) = setup()
        val secretSelection = "Synthetic private cancellation passage 6f1d2e"

        // 1. Cancelling caller coroutine job during translate does not fail parent scope or write store.
        val translateStarted = CompletableDeferred<Unit>()
        val neverCompletes = CompletableDeferred<AdapterTranslationResult>()
        var capturedContext: TranslationRequestContext? = null
        adapters.getValue(CloudProvider.MICROSOFT).onTranslate = { _, context ->
            capturedContext = context
            translateStarted.complete(Unit)
            neverCompletes.await()
        }

        val translateJob = launch {
            coordinator.translate(secretSelection)
        }
        translateStarted.await()
        translateJob.cancel()
        translateJob.join()

        assertTrue(translateJob.isCancelled)
        assertTrue(requireNotNull(capturedContext).isCancelled)
        assertEquals(AvailabilityState.UNKNOWN, store.getAvailability(CloudProvider.MICROSOFT).state)
        assertEquals(TranslationProgress(TranslationPhase.IDLE, null), coordinator.getProgress())

        // 2. Cancelling caller coroutine job during checkAvailability does not fail parent scope or write store.
        val checkStarted = CompletableDeferred<Unit>()
        val neverChecks = CompletableDeferred<ProviderAvailability>()
        adapters.getValue(CloudProvider.DEEPL).onCheck = {
            checkStarted.complete(Unit)
            neverChecks.await()
        }

        val checkJob = launch {
            coordinator.checkAvailability(CloudProvider.DEEPL)
        }
        checkStarted.await()
        checkJob.cancel()
        checkJob.join()

        assertTrue(checkJob.isCancelled)
        assertEquals(AvailabilityState.UNKNOWN, store.getAvailability(CloudProvider.DEEPL).state)

        // 3. Adapter CancellationException while still valid propagates privacy-safe CancellationException.
        adapters.getValue(CloudProvider.MICROSOFT).onTranslate = { _, _ ->
            throw CancellationException("raw abort containing $secretSelection")
        }
        val directCancel = try {
            coordinator.translate(secretSelection)
            fail("Expected CancellationException")
        } catch (cancelled: CancellationException) {
            cancelled
        }
        assertEquals("cancelled", directCancel.message)
        assertNull(directCancel.cause)
        assertFalse(directCancel.toString().contains(secretSelection))
        assertEquals(TranslationProgress(TranslationPhase.IDLE, null), coordinator.getProgress())

        // 4. Adapter CancellationException after coordinator invalidation surfaces as CloudTranslationFailure(CANCELLED).
        val staleStarted = CompletableDeferred<Unit>()
        val staleGate = CompletableDeferred<Unit>()
        adapters.getValue(CloudProvider.MICROSOFT).onTranslate = { _, _ ->
            staleStarted.complete(Unit)
            staleGate.await()
            throw CancellationException("aborted after cancel with $secretSelection")
        }
        val staleTranslate = async { runCatching { coordinator.translate(secretSelection) } }
        staleStarted.await()
        coordinator.cancel()
        staleGate.complete(Unit)
        val staleFailure = staleTranslate.await().exceptionOrNull() as? CloudTranslationFailure
            ?: throw AssertionError("Expected CloudTranslationFailure")
        assertEquals(CloudFailureCode.CANCELLED, staleFailure.code)
        assertEquals("cancelled", staleFailure.message)
        assertNull(staleFailure.cause)

        // 5. Coordinator remains usable for a normal translate after coroutine cancellation.
        adapters.getValue(CloudProvider.MICROSOFT).onTranslate = { _, _ ->
            AdapterTranslationResult("Synthetic English: after cancel")
        }
        val afterCancel = coordinator.translate("Hallo Welt.")
        assertEquals("Synthetic English: after cancel", afterCancel.text)
    }

    private suspend fun assertThrowsFailure(block: suspend () -> Unit): CloudTranslationFailure {
        try {
            block()
        } catch (failure: CloudTranslationFailure) {
            return failure
        }
        throw AssertionError("Expected CloudTranslationFailure")
    }
}
