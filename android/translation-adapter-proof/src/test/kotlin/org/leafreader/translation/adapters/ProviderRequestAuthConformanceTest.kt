package org.leafreader.translation.adapters

import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory

/**
 * Executes all 15 cases across all five cloud providers (Microsoft Translator, DeepL, ZPK,
 * Lara Translate, and Traduck) from the shared, read-only
 * `tests/fixtures/cloud-provider-request-auth.json` against the real Kotlin request formatters
 * and adapters using the scripted fake transport and the fixture's fixed UTC clock.
 *
 * Every outbound request is asserted exactly: URL, method, redirect policy, headers, parsed JSON
 * body, and whether it carries the selection, the fixed probe phrase, or no text at all.
 */
class ProviderRequestAuthConformanceTest {
    private val gson = Gson()

    @Test
    fun `covers the exact 3 Microsoft request-auth cases`() {
        assertExactCoverage("microsoft", MICROSOFT_IDS, "Microsoft Translator")
    }

    @Test
    fun `covers the exact 4 DeepL request-auth cases`() {
        assertExactCoverage("deepl", DEEPL_IDS, "DeepL")
    }

    @Test
    fun `covers the exact 3 ZPK request-auth cases`() {
        assertExactCoverage("zpk", ZPK_IDS, "ZPK")
    }

    @Test
    fun `covers the exact 3 Lara request-auth cases`() {
        assertExactCoverage("lara", LARA_IDS, "Lara Translate")
    }

    @Test
    fun `covers the exact 2 Traduck request-auth cases`() {
        assertExactCoverage("traduck", TRADUCK_IDS, "Traduck")
    }

    @Test
    fun `covers all 15 request-auth cases in exact order and reads the shared fixture in place`() {
        val fixture = Fixtures.requestAuth
        assertEquals(1, fixture.optInt("schemaVersion") ?: -1)
        assertEquals("leaf.cloud-provider.request-auth-conformance", fixture.optString("kind"))
        assertEquals("error", fixture.optString("redirectPolicy"))
        assertTrue(requireNotNull(fixture.optString("syntheticSelectionText")).isNotBlank())
        assertEquals(CLOUD_AVAILABILITY_PHRASE, fixture.optString("syntheticProbePhrase"))
        assertEquals("2026-01-15T12:34:56.000Z", fixture.optString("fixedClock"))

        val moduleRoot = Path.of("").toAbsolutePath().normalize()
        assertFalse(
            Fixtures.requestAuthPath.startsWith(moduleRoot),
            "Shared request-auth fixture must be read in place, never copied into $moduleRoot: ${Fixtures.requestAuthPath}",
        )

        val declaredProviders = requireNotNull(fixture.array("providers")).map { it.asJsonObject.optString("id") }
        assertEquals(listOf("microsoft", "zpk", "lara", "traduck", "deepl"), declaredProviders)

        val allCases = Fixtures.allRequestAuthCases()
        val allIds = allCases.map { requireNotNull(it.optString("id")) }
        assertEquals(15, allIds.size, "Expected all 15 request-auth conformance cases")
        assertEquals(ALL_CASE_IDS, allIds, "Global request-auth case IDs and order must match the shared fixture")
        assertEquals(allIds.size, allIds.toSet().size, "Request-auth case IDs must be unique")

        for (testCase in allCases) {
            val requests = requireNotNull(testCase.obj("expect")?.array("requests")) {
                "${testCase.optString("id")} must declare exact expected requests"
            }
            assertTrue(requests.size() > 0, "${testCase.optString("id")} must expect at least one request")
            assertEquals(
                requests.size(),
                requireNotNull(testCase.array("responses")).size(),
                "${testCase.optString("id")} must script one reply per expected request",
            )
        }
    }

    @TestFactory
    fun `executes every Microsoft request-auth case`(): List<DynamicTest> = dynamicCases("microsoft")

    @TestFactory
    fun `executes every DeepL request-auth case`(): List<DynamicTest> = dynamicCases("deepl")

    @TestFactory
    fun `executes every ZPK request-auth case`(): List<DynamicTest> = dynamicCases("zpk")

    @TestFactory
    fun `executes every Lara request-auth case`(): List<DynamicTest> = dynamicCases("lara")

    @TestFactory
    fun `executes every Traduck request-auth case`(): List<DynamicTest> = dynamicCases("traduck")

    private fun dynamicCases(provider: String): List<DynamicTest> =
        Fixtures.requestAuthCases(provider).map { testCase ->
            DynamicTest.dynamicTest("${testCase.optString("id")} — ${testCase.optString("title")}") {
                runBlocking { executeRequestAuthCase(testCase) }
            }
        }

    private suspend fun executeRequestAuthCase(testCase: JsonObject) {
        val caseId = requireNotNull(testCase.optString("id"))
        val provider = requireNotNull(testCase.optString("provider"))
        val operation = requireNotNull(testCase.optString("operation"))
        val configurationName = requireNotNull(testCase.optString("configuration"))
        val configuration = requireNotNull(Fixtures.requestAuth.obj("syntheticConfigurations")?.get(configurationName)) {
            "$caseId references unknown synthetic configuration $configurationName"
        }.asObjectOrFail(caseId)
        val credentials = credentialsFor(provider, configuration)
        val selectionText = requireNotNull(Fixtures.requestAuth.optString("syntheticSelectionText"))
        val probePhrase = requireNotNull(Fixtures.requestAuth.optString("syntheticProbePhrase"))

        val responses = requireNotNull(testCase.array("responses"))
            .map { parseFakeTransportResponse(gson, it.asJsonObject) }
        val transport = ScriptedTransport(responses)
        val fixedClock = Clock.fixed(
            Instant.parse(requireNotNull(Fixtures.requestAuth.optString("fixedClock"))),
            ZoneOffset.UTC,
        )
        val adapter = adapterFor(credentials, transport, fixedClock)

        val outcome: Result<Any> = runCatching {
            when (operation) {
                "translate" -> adapter.translate(selectionText)
                "checkAvailability" -> adapter.checkAvailability()
                else -> throw AssertionError("Unknown fixture operation: $operation")
            }
        }
        val expect = requireNotNull(testCase.obj("expect")) { "$caseId has no expect block" }
        val expectedRejects = expect.optString("rejects")
        if (expectedRejects != null) {
            val failure = outcome.exceptionOrNull()
            if (failure !is ProviderProtocolFailure) {
                throw AssertionError("$caseId expected rejection $expectedRejects but outcome was $outcome")
            }
            assertEquals(expectedRejects, failure.code.wireId, "$caseId expected rejection code")
            assertEquals(failure.code.wireId, failure.message, "$caseId rejection message must stay a bare wire code")
        } else {
            assertTrue(outcome.isSuccess, "$caseId should complete against its synthetic 2xx reply: $outcome")
        }

        val expectedRequests = requireNotNull(expect.array("requests"))
        assertEquals(expectedRequests.size(), transport.requests.size, "$caseId exact outbound request count")
        for (index in 0 until expectedRequests.size()) {
            assertRequest(
                caseId = caseId,
                expected = expectedRequests[index].asObjectOrFail(caseId),
                actual = transport.requests[index],
                selectionText = selectionText,
                probePhrase = probePhrase,
            )
        }
    }

    private fun assertRequest(
        caseId: String,
        expected: JsonObject,
        actual: ProviderRequest,
        selectionText: String,
        probePhrase: String,
    ) {
        VendorEndpointPolicy.validate(actual)
        assertEquals(expected.optString("url"), actual.url, "$caseId request URL")
        assertEquals(expected.optString("method"), actual.method, "$caseId request method")
        assertEquals(RedirectPolicy.DENY, actual.redirectPolicy, "$caseId redirect policy")
        assertEquals(expected.optString("redirect"), actual.redirectPolicy.wireValue, "$caseId redirect value")
        assertEquals(
            requireNotNull(expected.obj("headers")).headers(),
            actual.headers,
            "$caseId exact headers",
        )

        val expectedBody: JsonElement? = expected.get("body")
        if (expectedBody == null) {
            assertNull(actual.body, "$caseId must send no body")
        } else {
            val body = requireNotNull(actual.body) { "$caseId must send a body" }
            assertEquals(expectedBody, JsonParser.parseString(body), "$caseId parsed JSON body")
        }

        val combined = buildString {
            append(actual.url)
            append('\n')
            for ((k, v) in actual.headers) {
                append(k).append(':').append(v).append('\n')
            }
            if (actual.body != null) append(actual.body)
        }
        val containsSelection = combined.contains(selectionText)
        val containsProbe = combined.contains(probePhrase)
        val actualTextKind = when {
            containsSelection && !containsProbe -> "selection"
            containsProbe && !containsSelection -> "probe"
            !containsSelection && !containsProbe -> "none"
            else -> "mixed"
        }
        assertEquals(expected.optString("textKind"), actualTextKind, "$caseId carried text kind")
        when (actualTextKind) {
            "selection" -> assertFalse(containsProbe, "$caseId selection request must never carry the probe phrase")
            "probe" -> assertFalse(containsSelection, "$caseId probe request must never carry the selection text")
            "none" -> {
                assertFalse(containsSelection, "$caseId text-free request must not carry selection text")
                assertFalse(containsProbe, "$caseId text-free request must not carry the probe phrase")
            }
        }
    }

    private fun credentialsFor(provider: String, configuration: JsonObject): ProviderCredentials =
        when (provider) {
            "microsoft" -> ProviderCredentials.Microsoft(
                apiKey = requireNotNull(configuration.optString("apiKey")),
                region = configuration.optString("region"),
            )

            "deepl" -> ProviderCredentials.DeepL(
                apiKey = requireNotNull(configuration.optString("apiKey")),
            )

            "zpk" -> ProviderCredentials.Zpk(
                applicationId = requireNotNull(configuration.optString("applicationId")),
                apiKey = requireNotNull(configuration.optString("apiKey")),
            )

            "lara" -> ProviderCredentials.Lara(
                accessKeyId = requireNotNull(configuration.optString("accessKeyId")),
                accessKeySecret = requireNotNull(configuration.optString("accessKeySecret")),
            )

            "traduck" -> ProviderCredentials.Traduck(
                apiKey = requireNotNull(configuration.optString("apiKey")),
            )

            else -> throw AssertionError("No Kotlin adapter implements the $provider provider")
        }

    private fun adapterFor(
        credentials: ProviderCredentials,
        transport: ProviderTransport,
        clock: Clock,
    ): CloudProviderAdapter = when (credentials) {
        is ProviderCredentials.Microsoft -> MicrosoftTranslatorAdapter(credentials, transport)
        is ProviderCredentials.DeepL -> DeepLAdapter(credentials, transport)
        is ProviderCredentials.Zpk -> ZpkAdapter(credentials, transport)
        is ProviderCredentials.Lara -> LaraAdapter(credentials, transport, clock = clock)
        is ProviderCredentials.Traduck -> TraduckAdapter(credentials, transport)
    }

    private fun assertExactCoverage(provider: String, expectedIds: List<String>, providerLabel: String) {
        val cases = Fixtures.requestAuthCases(provider)
        val ids = cases.map { requireNotNull(it.optString("id")) }
        assertEquals(expectedIds, ids, "$providerLabel request-auth case IDs and order")
        assertEquals(expectedIds.size, cases.size)
        assertEquals(ids.size, ids.toSet().size, "$providerLabel case IDs must be unique")
    }

    private companion object {
        val MICROSOFT_IDS = listOf("MS-REQ-001", "MS-REQ-002", "MS-REQ-003")

        val DEEPL_IDS = listOf("DL-REQ-001", "DL-REQ-002", "DL-REQ-003", "DL-REQ-004")

        val ZPK_IDS = listOf("ZPK-REQ-001", "ZPK-REQ-002", "ZPK-REQ-003")

        val LARA_IDS = listOf("LARA-REQ-001", "LARA-REQ-002", "LARA-REQ-003")

        val TRADUCK_IDS = listOf("TR-REQ-001", "TR-REQ-002")

        val ALL_CASE_IDS = MICROSOFT_IDS + DEEPL_IDS + ZPK_IDS + LARA_IDS + TRADUCK_IDS
    }
}
