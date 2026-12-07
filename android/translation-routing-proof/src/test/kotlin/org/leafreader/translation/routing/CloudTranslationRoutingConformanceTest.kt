package org.leafreader.translation.routing

import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.fail
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory

/**
 * Executes all 19 cases from the shared, read-only `tests/fixtures/cloud-translation-routing.json`
 * fixture against [CloudTranslationCoordinator] using scripted fake adapters and temporary
 * in-memory state.
 *
 * The fixture is referenced via `-PcloudTranslationRoutingFixture=<path>` (forwarded as
 * `-Dleaf.routing.fixture=<path>`) or `CLOUD_TRANSLATION_ROUTING_FIXTURE`—never copied or forked.
 */
class CloudTranslationRoutingConformanceTest {

    private data class ProviderInfo(
        val id: String,
        val label: String,
    )

    private data class AttemptRecord(
        val provider: String,
        val currentBeforeAttempt: String?,
    )

    private data class DiagnosticRecord(
        val provider: String,
        val phrase: String,
    )

    private data class CaseSetup(
        val current: String?,
        val configured: List<String>,
        val availability: Map<String, String>?,
    )

    private data class TranslateOutcomeScript(
        val outcome: String,
        val text: String? = null,
        val diagnostic: String? = null,
    )

    private data class ProviderScript(
        val translate: List<TranslateOutcomeScript>? = null,
        val checkAvailability: List<JsonElement>? = null,
    )

    private data class StepAction(
        val type: String,
        val text: String? = null,
        val provider: String? = null,
        val invalidateSelectionDuringAttempt: String? = null,
        val invalidateBeforeDiagnostic: String? = null,
    )

    private data class ExpectedResult(
        val provider: String,
        val text: String,
    )

    private data class StepExpect(
        val result: ExpectedResult? = null,
        val error: String? = null,
        val state: String? = null,
        val availability: Map<String, String>? = null,
    )

    private data class FixtureStep(
        val action: StepAction,
        val expect: StepExpect,
    )

    private data class CaseExpect(
        val attempts: List<AttemptRecord>,
        val diagnostics: List<DiagnosticRecord>,
        val current: String?,
        val availability: Map<String, String>? = null,
        val silent: List<String>? = null,
    )

    private data class FixtureCase(
        val id: String,
        val title: String,
        val setup: CaseSetup,
        val adapterScript: Map<String, ProviderScript>,
        val steps: List<FixtureStep>,
        val expect: CaseExpect,
    )

    private data class RoutingFixture(
        val schemaVersion: Int,
        val kind: String,
        val providerOrder: List<String>,
        val providers: List<ProviderInfo>,
        val diagnosticPhrase: String,
        val cases: List<FixtureCase>,
    )

    private data class ConsumptionCounter(
        val declared: Int,
        var used: Int = 0,
    )

    private class Harness(
        val store: InMemoryTranslationStateStore,
        val coordinator: CloudTranslationCoordinator,
        val attempts: MutableList<AttemptRecord>,
        val diagnostics: MutableList<DiagnosticRecord>,
        val translateConsumption: Map<CloudProvider, ConsumptionCounter>,
        val checkConsumption: Map<CloudProvider, ConsumptionCounter>,
        var valid: Boolean = true,
        var invalidateDuring: CloudProvider? = null,
        var invalidateBeforeDiagnostic: CloudProvider? = null,
    )

    companion object {
        private val AMBIGUOUS_PROVIDERS: Set<CloudProvider> = setOf(CloudProvider.ZPK, CloudProvider.LARA)
        private val SECRET_PATTERN = Regex(
            "cfi|apiKey|accessKey|accessKeySecret|secret|authorization|bearer|token",
            RegexOption.IGNORE_CASE,
        )
        private val CASE_ID_PATTERN = Regex("^RT-\\d{3}$")

        private val loadedFixture: Pair<Path, RoutingFixture> by lazy {
            val path = resolveFixturePath()
            val raw = Files.readString(path)
            val parsed = Gson().fromJson(raw, RoutingFixture::class.java)
            path to parsed
        }

        private fun resolveFixturePath(): Path {
            val explicit = System.getProperty("leaf.routing.fixture")
                ?.takeIf { it.isNotBlank() }
                ?: System.getenv("CLOUD_TRANSLATION_ROUTING_FIXTURE")
                    ?.takeIf { it.isNotBlank() }

            if (explicit != null) {
                val path = Path.of(explicit).toAbsolutePath().normalize()
                require(Files.isRegularFile(path)) {
                    "Configured cloud-translation-routing fixture does not exist: $path"
                }
                return path
            }

            // Fallback only when the shared fixture already exists in the same repository checkout.
            val repoRelative = Path.of("..", "..", "tests", "fixtures", "cloud-translation-routing.json")
                .toAbsolutePath()
                .normalize()
            if (Files.isRegularFile(repoRelative)) {
                return repoRelative
            }

            error(
                "Missing shared routing fixture path. Pass " +
                    "-PcloudTranslationRoutingFixture=<path-to-cloud-translation-routing.json> " +
                    "or set CLOUD_TRANSLATION_ROUTING_FIXTURE (do not copy or fork the fixture).",
            )
        }
    }

    @Test
    fun `declares stable unique case IDs, fixed five-provider order, and 19 cases`() {
        val (_, fixture) = loadedFixture
        assertEquals(1, fixture.schemaVersion)
        assertEquals("leaf.cloud-translation.routing-conformance", fixture.kind)
        assertEquals(CloudProvider.FIXED_ORDER.map { it.wireId }, fixture.providerOrder)
        assertEquals(CloudProvider.FIXED_ORDER.map { it.wireId }, fixture.providers.map { it.id })
        assertEquals(TranslationLimits.DIAGNOSTIC_PHRASE, fixture.diagnosticPhrase)
        assertEquals(19, fixture.cases.size)

        val ids = fixture.cases.map { it.id }
        assertEquals(ids.size, ids.toSet().size, "Case IDs must be unique")
        assertTrue(ids.all { CASE_ID_PATTERN.matches(it) }, "All case IDs must match RT-###")
    }

    @Test
    fun `covers every provider ID and contains no credentials, CFI, or book text`() {
        val (_, fixture) = loadedFixture
        val covered = mutableSetOf<String>()
        for (testCase in fixture.cases) {
            covered.addAll(testCase.setup.configured)
            for (attempt in testCase.expect.attempts) {
                covered.add(attempt.provider)
            }
        }
        assertTrue(
            CloudProvider.FIXED_ORDER.all { it.wireId in covered },
            "Every provider ID must be covered by the shared fixture",
        )

        val serializedCases = Gson().toJson(fixture.cases)
        assertFalse(
            SECRET_PATTERN.containsMatchIn(serializedCases),
            "Fixture cases must not contain credentials, tokens, or CFI strings",
        )
        for (testCase in fixture.cases) {
            for (step in testCase.steps) {
                if (step.action.type == "translate") {
                    assertEquals("Hallo Welt.", step.action.text)
                }
            }
        }
    }

    @Test
    fun `only scripts ambiguous probes for ZPK or Lara and keeps translations visibly distinct from diagnostic`() {
        val (_, fixture) = loadedFixture
        val successTexts = mutableListOf<String>()
        for (testCase in fixture.cases) {
            for ((providerId, script) in testCase.adapterScript) {
                val provider = CloudProvider.fromWireId(providerId)
                for (outcome in script.translate.orEmpty()) {
                    if (outcome.outcome == "ambiguous") {
                        assertTrue(provider in AMBIGUOUS_PROVIDERS)
                    }
                    if (outcome.outcome == "success") {
                        successTexts.add(requireNotNull(outcome.text))
                    }
                }
            }
            for (diagnostic in testCase.expect.diagnostics) {
                assertTrue(CloudProvider.fromWireId(diagnostic.provider) in AMBIGUOUS_PROVIDERS)
            }
        }
        assertTrue(successTexts.isNotEmpty())
        for (text in successTexts) {
            assertNotEquals(fixture.diagnosticPhrase, text)
            assertNotEquals("Hallo Welt.", text)
            assertTrue(text.startsWith("Synthetic English: "))
        }
    }

    @Test
    fun `declares silent providers without scripts or attempts and availability only for configured providers`() {
        val (_, fixture) = loadedFixture
        for (testCase in fixture.cases) {
            for (silentId in testCase.expect.silent.orEmpty()) {
                assertTrue(silentId in testCase.setup.configured)
                assertTrue(testCase.adapterScript[silentId]?.translate.orEmpty().isEmpty())
                assertTrue(testCase.adapterScript[silentId]?.checkAvailability.orEmpty().isEmpty())
                assertFalse(testCase.expect.attempts.any { it.provider == silentId })
            }
            for (providerId in testCase.setup.availability.orEmpty().keys) {
                assertTrue(providerId in testCase.setup.configured)
            }
            for (providerId in testCase.adapterScript.keys) {
                assertTrue(providerId in testCase.setup.configured)
            }
        }
    }

    @TestFactory
    fun `executes all 19 shared routing conformance cases`(): List<DynamicTest> {
        val (_, fixture) = loadedFixture
        return fixture.cases.map { testCase ->
            DynamicTest.dynamicTest("${testCase.id} — ${testCase.title}") {
                runBlocking {
                    executeFixtureCase(fixture, testCase)
                }
            }
        }
    }

    private suspend fun executeFixtureCase(
        fixture: RoutingFixture,
        testCase: FixtureCase,
    ) {
        val harness = createHarness(fixture, testCase)
        val observedTexts = mutableSetOf<String>()

        for (step in testCase.steps) {
            // Validity and invalidation are per request: every step starts fresh so
            // earlier cancellation cannot leak into a subsequent request.
            harness.valid = true
            harness.invalidateDuring = null
            harness.invalidateBeforeDiagnostic = null

            when (step.action.type) {
                "translate" -> {
                    val text = requireNotNull(step.action.text)
                    observedTexts.add(text)
                    harness.invalidateDuring = step.action.invalidateSelectionDuringAttempt?.let(CloudProvider::fromWireId)
                    harness.invalidateBeforeDiagnostic = step.action.invalidateBeforeDiagnostic?.let(CloudProvider::fromWireId)

                    if (step.expect.result != null) {
                        val actual = harness.coordinator.translate(text) { harness.valid }
                        observedTexts.add(actual.text)
                        assertEquals(CloudProvider.fromWireId(step.expect.result.provider), actual.provider)
                        assertEquals(step.expect.result.text, actual.text)
                    } else if (step.expect.error != null) {
                        val failure = assertThrowsCloudFailure {
                            harness.coordinator.translate(text) { harness.valid }
                        }
                        assertEquals(CloudFailureCode.fromWireId(step.expect.error), failure.code)
                    } else {
                        fail("Translate step ${testCase.id} must expect either result or error")
                    }
                    assertAvailability(harness.store, step.expect.availability)
                }

                "checkAvailability" -> {
                    val provider = CloudProvider.fromWireId(requireNotNull(step.action.provider))
                    if (step.expect.state != null) {
                        harness.coordinator.checkAvailability(provider)
                        assertEquals(
                            AvailabilityState.fromWireId(step.expect.state),
                            harness.store.getAvailability(provider).state,
                        )
                    } else if (step.expect.error != null) {
                        val failure = assertThrowsCloudFailure {
                            harness.coordinator.checkAvailability(provider)
                        }
                        assertEquals(CloudFailureCode.fromWireId(step.expect.error), failure.code)
                    } else {
                        fail("checkAvailability step ${testCase.id} must expect either state or error")
                    }
                    assertAvailability(harness.store, step.expect.availability)
                }

                else -> fail("Unknown fixture action type: ${step.action.type}")
            }
        }

        assertEquals(testCase.expect.attempts, harness.attempts)
        assertEquals(testCase.expect.diagnostics, harness.diagnostics)
        assertEquals(
            testCase.expect.current?.let(CloudProvider::fromWireId),
            harness.store.getCurrent(),
        )
        assertAvailability(harness.store, testCase.expect.availability)

        // Every declared adapter outcome must be consumed. Unscripted operations
        // fail loudly inside the adapter.
        for (provider in CloudProvider.FIXED_ORDER) {
            val translateCounter = harness.translateConsumption.getValue(provider)
            val checkCounter = harness.checkConsumption.getValue(provider)
            assertEquals(
                translateCounter.declared,
                translateCounter.used,
                "${testCase.id}: translate script consumption mismatch for ${provider.wireId}",
            )
            assertEquals(
                checkCounter.declared,
                checkCounter.used,
                "${testCase.id}: checkAvailability script consumption mismatch for ${provider.wireId}",
            )
        }

        for (silentId in testCase.expect.silent.orEmpty()) {
            val silentProvider = CloudProvider.fromWireId(silentId)
            assertFalse(
                harness.attempts.any { it.provider == silentId },
                "${testCase.id}: silent provider $silentId received a translate attempt",
            )
            assertEquals(
                0,
                harness.translateConsumption.getValue(silentProvider).used,
                "${testCase.id}: silent provider $silentId should have 0 translate calls",
            )
            assertEquals(
                0,
                harness.checkConsumption.getValue(silentProvider).used,
                "${testCase.id}: silent provider $silentId should have 0 checkAvailability calls",
            )
        }

        // Verify zero footprint of selected or translated text in persisted state.
        val auditDump = harness.store.dumpStateForPrivacyAudit()
        for (sensitiveText in observedTexts) {
            assertFalse(
                auditDump.contains(sensitiveText),
                "${testCase.id}: persisted store must never retain selected/translated text",
            )
        }
    }

    private fun createHarness(
        fixture: RoutingFixture,
        testCase: FixtureCase,
    ): Harness {
        val store = InMemoryTranslationStateStore()
        for (providerId in testCase.setup.configured) {
            store.markConfigured(CloudProvider.fromWireId(providerId))
        }
        for ((providerId, stateId) in testCase.setup.availability.orEmpty()) {
            store.setAvailability(
                CloudProvider.fromWireId(providerId),
                ProviderAvailability(AvailabilityState.fromWireId(stateId)),
            )
        }
        if (testCase.setup.current != null) {
            store.setCurrent(CloudProvider.fromWireId(testCase.setup.current))
        }

        val attempts = mutableListOf<AttemptRecord>()
        val diagnostics = mutableListOf<DiagnosticRecord>()
        val translateConsumption = CloudProvider.FIXED_ORDER.associateWith { provider ->
            ConsumptionCounter(declared = testCase.adapterScript[provider.wireId]?.translate?.size ?: 0)
        }
        val checkConsumption = CloudProvider.FIXED_ORDER.associateWith { provider ->
            ConsumptionCounter(declared = testCase.adapterScript[provider.wireId]?.checkAvailability?.size ?: 0)
        }

        lateinit var harness: Harness
        val adapters = CloudProvider.FIXED_ORDER.associateWith { provider ->
            val script = testCase.adapterScript[provider.wireId]
            val translateQueue = ArrayDeque(script?.translate.orEmpty())
            val checkQueue = ArrayDeque(script?.checkAvailability.orEmpty())

            object : CloudTranslationAdapter {
                override suspend fun translate(
                    text: String,
                    context: TranslationRequestContext,
                ): AdapterTranslationResult {
                    if (context.isCancelled) {
                        throw CloudTranslationFailure(CloudFailureCode.CANCELLED)
                    }
                    attempts.add(
                        AttemptRecord(
                            provider = provider.wireId,
                            currentBeforeAttempt = store.getCurrent()?.wireId,
                        ),
                    )
                    translateConsumption.getValue(provider).used += 1

                    if (harness.invalidateDuring == provider) {
                        harness.valid = false
                        harness.invalidateDuring = null
                    }

                    val outcome = translateQueue.removeFirstOrNull()
                        ?: error("Unexpected translate attempt for ${provider.wireId} in ${testCase.id}")

                    return when (outcome.outcome) {
                        "success" -> AdapterTranslationResult(text = requireNotNull(outcome.text))
                        "ambiguous" -> {
                            require(provider in AMBIGUOUS_PROVIDERS) {
                                "Ambiguous outcome is only valid for ZPK/Lara, not ${provider.wireId}"
                            }
                            if (harness.invalidateBeforeDiagnostic == provider) {
                                harness.valid = false
                                harness.invalidateBeforeDiagnostic = null
                            }
                            // Model the real adapters: the single fixed diagnostic probe runs only
                            // while this operation is still current.
                            if (!context.isCurrent()) {
                                throw CloudTranslationFailure(CloudFailureCode.CANCELLED)
                            }
                            diagnostics.add(
                                DiagnosticRecord(
                                    provider = provider.wireId,
                                    phrase = fixture.diagnosticPhrase,
                                ),
                            )
                            when (val diagnostic = requireNotNull(outcome.diagnostic)) {
                                "unclear" -> throw CloudTranslationFailure(CloudFailureCode.EXHAUSTED)
                                "success" -> throw CloudTranslationFailure(CloudFailureCode.SERVICE_ERROR)
                                else -> throw CloudTranslationFailure(CloudFailureCode.fromWireId(diagnostic))
                            }
                        }
                        else -> throw CloudTranslationFailure(CloudFailureCode.fromWireId(outcome.outcome))
                    }
                }

                override suspend fun checkAvailability(
                    context: TranslationRequestContext,
                ): ProviderAvailability {
                    if (context.isCancelled) {
                        throw CloudTranslationFailure(CloudFailureCode.CANCELLED)
                    }
                    checkConsumption.getValue(provider).used += 1
                    val element = checkQueue.removeFirstOrNull()
                        ?: error("Unexpected checkAvailability call for ${provider.wireId} in ${testCase.id}")

                    if (element.isJsonPrimitive && element.asJsonPrimitive.isString) {
                        throw CloudTranslationFailure(CloudFailureCode.fromWireId(element.asString))
                    }
                    val obj: JsonObject = element.asJsonObject
                    val state = AvailabilityState.fromWireId(obj.get("state").asString)
                    val resetAt = if (obj.has("resetAt") && !obj.get("resetAt").isJsonNull) {
                        obj.get("resetAt").asLong
                    } else {
                        null
                    }
                    return ProviderAvailability(state = state, resetAt = resetAt)
                }
            }
        }

        val coordinator = CloudTranslationCoordinator(store = store, adapters = adapters)
        harness = Harness(
            store = store,
            coordinator = coordinator,
            attempts = attempts,
            diagnostics = diagnostics,
            translateConsumption = translateConsumption,
            checkConsumption = checkConsumption,
        )
        return harness
    }

    private fun assertAvailability(
        store: InMemoryTranslationStateStore,
        expected: Map<String, String>?,
    ) {
        for ((providerId, stateId) in expected.orEmpty()) {
            assertEquals(
                AvailabilityState.fromWireId(stateId),
                store.getAvailability(CloudProvider.fromWireId(providerId)).state,
                "Unexpected availability for $providerId",
            )
        }
    }

    private suspend fun assertThrowsCloudFailure(
        block: suspend () -> Unit,
    ): CloudTranslationFailure {
        try {
            block()
        } catch (failure: CloudTranslationFailure) {
            return failure
        }
        throw AssertionError("Expected CloudTranslationFailure to be thrown")
    }
}
