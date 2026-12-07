package org.leafreader.translation.adapters

import com.google.gson.Gson
import com.google.gson.JsonObject
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory

/**
 * Executes all 64 cases across all five cloud providers (Microsoft Translator, DeepL, ZPK,
 * Lara Translate, and Traduck) from the shared, read-only
 * `tests/fixtures/cloud-protocol-responses.json` against the real Kotlin adapters using the
 * scripted fake transport.
 *
 * Coverage assertions pin the exact 64 case IDs, counts, and order so a fixture growth or
 * deletion fails loudly instead of silently reducing coverage.
 */
class ProviderProtocolConformanceTest {
    private val gson = Gson()

    @Test
    fun `covers the exact 13 Microsoft protocol cases`() {
        assertExactCoverage(
            provider = "microsoft",
            expectedIds = MICROSOFT_IDS,
            providerLabel = "Microsoft Translator",
        )
    }

    @Test
    fun `covers the exact 18 DeepL protocol cases`() {
        assertExactCoverage(
            provider = "deepl",
            expectedIds = DEEPL_IDS,
            providerLabel = "DeepL",
        )
    }

    @Test
    fun `covers the exact 17 ZPK protocol cases`() {
        assertExactCoverage(
            provider = "zpk",
            expectedIds = ZPK_IDS,
            providerLabel = "ZPK",
        )
    }

    @Test
    fun `covers the exact 7 Lara protocol cases`() {
        assertExactCoverage(
            provider = "lara",
            expectedIds = LARA_IDS,
            providerLabel = "Lara Translate",
        )
    }

    @Test
    fun `covers the exact 9 Traduck protocol cases`() {
        assertExactCoverage(
            provider = "traduck",
            expectedIds = TRADUCK_IDS,
            providerLabel = "Traduck",
        )
    }

    @Test
    fun `covers all 64 protocol cases in exact order and reads the shared fixture in place`() {
        val fixture = Fixtures.protocol
        assertEquals(1, fixture.optInt("schemaVersion") ?: -1)
        assertEquals("leaf.cloud-provider.protocol-response-conformance", fixture.optString("kind"))

        val moduleRoot = Path.of("").toAbsolutePath().normalize()
        assertFalse(
            Fixtures.protocolPath.startsWith(moduleRoot),
            "Shared protocol fixture must be read in place, never copied into $moduleRoot: ${Fixtures.protocolPath}",
        )

        val declaredProviders = requireNotNull(fixture.array("providers")).map { it.asJsonObject.optString("id") }
        assertEquals(listOf("microsoft", "zpk", "lara", "traduck", "deepl"), declaredProviders)

        val allIds = Fixtures.allProtocolCases().map { requireNotNull(it.optString("id")) }
        assertEquals(64, allIds.size, "Expected all 64 protocol conformance cases")
        assertEquals(ALL_CASE_IDS, allIds, "Global protocol case IDs and order must match the shared fixture")
        assertEquals(allIds.size, allIds.toSet().size, "Fixture case IDs must be unique")
        assertEquals(
            "Hallo",
            fixture.optString("syntheticTranslateText"),
            "The synthetic selection used by these cases must stay fixed",
        )
        assertEquals(CLOUD_AVAILABILITY_PHRASE, fixture.optString("syntheticProbePhrase"))
    }

    @TestFactory
    fun `executes every Microsoft protocol conformance case`(): List<DynamicTest> =
        dynamicCases("microsoft")

    @TestFactory
    fun `executes every DeepL protocol conformance case`(): List<DynamicTest> =
        dynamicCases("deepl")

    @TestFactory
    fun `executes every ZPK protocol conformance case`(): List<DynamicTest> =
        dynamicCases("zpk")

    @TestFactory
    fun `executes every Lara protocol conformance case`(): List<DynamicTest> =
        dynamicCases("lara")

    @TestFactory
    fun `executes every Traduck protocol conformance case`(): List<DynamicTest> =
        dynamicCases("traduck")

    private fun dynamicCases(provider: String): List<DynamicTest> {
        val fixture = Fixtures.protocol
        return Fixtures.protocolCases(provider).map { testCase ->
            DynamicTest.dynamicTest("${testCase.optString("id")} — ${testCase.optString("title")}") {
                runBlocking { executeProtocolCase(fixture, testCase) }
            }
        }
    }

    private suspend fun executeProtocolCase(fixture: JsonObject, testCase: JsonObject) {
        val caseId = requireNotNull(testCase.optString("id"))
        val provider = requireNotNull(testCase.optString("provider"))
        val operation = requireNotNull(testCase.optString("operation"))
        val responses = requireNotNull(testCase.array("responses"))
            .map { parseFakeTransportResponse(gson, it.asJsonObject) }
        val abortDuringRequest = testCase.optInt("abortDuringRequest")
        val context = object : ProviderRequestContext {
            override var isCancelled: Boolean = testCase.optString("abort") == "before"
        }
        val transport = ScriptedTransport(
            script = responses,
            onRequest = { callNumber ->
                if (abortDuringRequest == callNumber) {
                    context.isCancelled = true
                }
            },
        )
        val limits = AdapterLimits(timeoutMillis = testCase.optLong("timeoutMs") ?: 30_000L)
        val adapter = adapterFor(provider, transport, limits)
        val selectionText = requireNotNull(fixture.optString("syntheticTranslateText"))

        val outcome: Result<Any> = runCatching {
            when (operation) {
                "translate" -> adapter.translate(selectionText, context)
                "checkAvailability" -> adapter.checkAvailability(context)
                else -> throw AssertionError("Unknown fixture operation: $operation")
            }
        }

        val expect = requireNotNull(testCase.obj("expect")) { "$caseId has no expect block" }
        assertEquals(
            expect.optInt("requests"),
            transport.requests.size,
            "$caseId transport call count (silent retries and extra probes are failures)",
        )

        val expectedError = expect.optString("error")
        val expectedAvailability = expect.optString("availability")
        val expectedResult = expect.obj("result")
        when {
            expectedError != null -> {
                val failure = outcome.exceptionOrNull()
                if (failure !is ProviderProtocolFailure) {
                    throw AssertionError("$caseId expected failure $expectedError but outcome was ${describe(outcome)}")
                }
                assertEquals(expectedError, failure.code.wireId, "$caseId failure classification")
                assertEquals(
                    failure.code.wireId,
                    failure.message,
                    "$caseId failure message must stay a bare wire code",
                )
            }

            expectedAvailability != null -> {
                val value = outcome.getOrThrow() as? ProviderAvailability
                    ?: throw AssertionError("$caseId expected availability $expectedAvailability but was ${describe(outcome)}")
                assertEquals(expectedAvailability, value.state.wireId, "$caseId availability state")
            }

            expectedResult != null -> {
                val value = outcome.getOrThrow() as? AdapterTranslation
                    ?: throw AssertionError("$caseId expected a translation result but was ${describe(outcome)}")
                assertEquals(expectedResult.optString("text"), value.text, "$caseId normalized text")
            }

            else -> throw AssertionError("$caseId declares no expected result, error, or availability")
        }
    }

    private fun adapterFor(
        provider: String,
        transport: ProviderTransport,
        limits: AdapterLimits,
    ): CloudProviderAdapter = when (provider) {
        "microsoft" -> MicrosoftTranslatorAdapter(
            credentials = ProviderCredentials.Microsoft(apiKey = SYNTHETIC_MICROSOFT_KEY, region = SYNTHETIC_REGION),
            transport = transport,
            limits = limits,
        )

        "deepl" -> DeepLAdapter(
            credentials = ProviderCredentials.DeepL(apiKey = SYNTHETIC_DEEPL_KEY),
            transport = transport,
            limits = limits,
        )

        "zpk" -> ZpkAdapter(
            credentials = ProviderCredentials.Zpk(
                applicationId = SYNTHETIC_ZPK_APP_ID,
                apiKey = SYNTHETIC_ZPK_KEY,
            ),
            transport = transport,
            limits = limits,
        )

        "lara" -> LaraAdapter(
            credentials = ProviderCredentials.Lara(
                accessKeyId = SYNTHETIC_LARA_ID,
                accessKeySecret = SYNTHETIC_LARA_SECRET,
            ),
            transport = transport,
            limits = limits,
            clock = FIXED_CLOCK,
        )

        "traduck" -> TraduckAdapter(
            credentials = ProviderCredentials.Traduck(apiKey = SYNTHETIC_TRADUCK_KEY),
            transport = transport,
            limits = limits,
        )

        else -> throw AssertionError("No Kotlin adapter implements the $provider provider")
    }

    private fun assertExactCoverage(
        provider: String,
        expectedIds: List<String>,
        providerLabel: String,
    ) {
        val cases = Fixtures.protocolCases(provider)
        val ids = cases.map { requireNotNull(it.optString("id")) }
        assertEquals(expectedIds, ids, "$providerLabel protocol case IDs and order")
        assertEquals(expectedIds.size, cases.size)
        assertEquals(ids.size, ids.toSet().size, "$providerLabel case IDs must be unique")
        assertTrue(
            cases.all { it.optString("operation") in setOf("translate", "checkAvailability") },
            "$providerLabel cases must use only covered operations",
        )
    }

    private fun describe(outcome: Result<Any>): String =
        outcome.fold(
            onSuccess = { "success: $it" },
            onFailure = { failure -> "failure: ${failure::class.simpleName}/${failure.message}" },
        )

    private companion object {
        // Synthetic placeholders for protocol-only cases; the fixture carries no credentials.
        const val SYNTHETIC_MICROSOFT_KEY = "protocol-fixture-ms-key"
        const val SYNTHETIC_REGION = "westeurope"
        const val SYNTHETIC_DEEPL_KEY = "protocol-fixture-free-key:fx"
        const val SYNTHETIC_ZPK_APP_ID = "protocol-fixture-zpk-app"
        const val SYNTHETIC_ZPK_KEY = "protocol-fixture-zpk-key"
        const val SYNTHETIC_LARA_ID = "protocol-fixture-lara-id"
        const val SYNTHETIC_LARA_SECRET = "protocol-fixture-lara-secret"
        const val SYNTHETIC_TRADUCK_KEY = "protocol-fixture-traduck-key"
        val FIXED_CLOCK: Clock = Clock.fixed(Instant.parse("2026-01-15T12:34:56.000Z"), ZoneOffset.UTC)

        val MICROSOFT_IDS = listOf(
            "MS-001",
            "MS-002",
            "MS-003",
            "MS-004",
            "MS-005",
            "MS-006",
            "MS-007",
            "MS-008",
            "MS-009",
            "MS-010",
            "MS-011",
            "MS-012",
            "MS-013",
        )

        val DEEPL_IDS = listOf(
            "DL-001",
            "DL-002",
            "DL-003",
            "DL-004",
            "DL-005",
            "DL-006",
            "DL-007",
            "DL-008",
            "DL-009",
            "DL-010",
            "DL-011",
            "DL-012",
            "DL-013",
            "DL-014",
            "DL-015",
            "DL-016",
            "DL-017",
            "DL-018",
        )

        val ZPK_IDS = listOf(
            "ZPK-001",
            "ZPK-002",
            "ZPK-003",
            "ZPK-004",
            "ZPK-005",
            "ZPK-006",
            "ZPK-007",
            "ZPK-008",
            "ZPK-009",
            "ZPK-010",
            "ZPK-011",
            "ZPK-012",
            "ZPK-013",
            "ZPK-014",
            "ZPK-015",
            "ZPK-016",
            "ZPK-017",
        )

        val LARA_IDS = listOf(
            "LARA-001",
            "LARA-002",
            "LARA-003",
            "LARA-004",
            "LARA-005",
            "LARA-006",
            "LARA-007",
        )

        val TRADUCK_IDS = listOf(
            "TR-001",
            "TR-002",
            "TR-003",
            "TR-004",
            "TR-005",
            "TR-006",
            "TR-007",
            "TR-008",
            "TR-009",
        )

        val ALL_CASE_IDS = MICROSOFT_IDS + DEEPL_IDS + ZPK_IDS + LARA_IDS + TRADUCK_IDS
    }
}
