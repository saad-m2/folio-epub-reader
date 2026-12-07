package org.leafreader.translation.adapters

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * Local controlled tests for behavior the two shared fixtures deliberately do not model
 * (documented in the fixture's `deliberateMissingCoverage`): additional status mappings, byte-cap
 * and UTF-8 preflight, selection/output bounds, fixed-host and redirect policy, JSON escaping,
 * cancellation, and privacy-safe failure normalization.
 *
 * These are controlled fakes, not vendor or device qualification.
 */
class AdapterControlledTransportTest {

    @Test
    fun `rejects blank and over-limit selections before any transport call`() {
        val transport = RecordingTransport()
        val adapter = microsoftAdapter(transport)

        for (text in listOf("", "   ", "a".repeat(5_001))) {
            val failure = assertThrows<ProviderProtocolFailure> { runBlocking { adapter.translate(text) } }
            assertEquals(AdapterFailureCode.INVALID_REQUEST, failure.code)
        }
        assertTrue(transport.requests.isEmpty(), "validation failures must not reach the transport")
    }

    @Test
    fun `rejects credentials the desktop schema rejects before any transport call`() {
        val transport = RecordingTransport()
        val invalidAdapters = listOf(
            MicrosoftTranslatorAdapter(ProviderCredentials.Microsoft(apiKey = "  "), transport),
            MicrosoftTranslatorAdapter(ProviderCredentials.Microsoft(apiKey = "has space"), transport),
            MicrosoftTranslatorAdapter(
                ProviderCredentials.Microsoft(apiKey = "synthetic-key", region = "WEST"),
                transport,
            ),
            DeepLAdapter(ProviderCredentials.DeepL(apiKey = ""), transport),
            DeepLAdapter(ProviderCredentials.DeepL(apiKey = "k".repeat(513)), transport),
            ZpkAdapter(ProviderCredentials.Zpk(applicationId = "", apiKey = "synthetic-zpk-key"), transport),
            ZpkAdapter(ProviderCredentials.Zpk(applicationId = "has space", apiKey = "synthetic-zpk-key"), transport),
            ZpkAdapter(ProviderCredentials.Zpk(applicationId = "synthetic-app", apiKey = "bad\nkey"), transport),
            LaraAdapter(ProviderCredentials.Lara(accessKeyId = "", accessKeySecret = "synthetic-secret"), transport),
            LaraAdapter(ProviderCredentials.Lara(accessKeyId = "synthetic-id", accessKeySecret = "s".repeat(513)), transport),
            TraduckAdapter(ProviderCredentials.Traduck(apiKey = "  "), transport),
            TraduckAdapter(ProviderCredentials.Traduck(apiKey = "bad\u0000key"), transport),
        )

        for (adapter in invalidAdapters) {
            val failures = listOf(
                assertThrows<ProviderProtocolFailure> { runBlocking { adapter.translate("Hallo") } },
                assertThrows<ProviderProtocolFailure> { runBlocking { adapter.checkAvailability() } },
            )
            for (failure in failures) {
                assertEquals(AdapterFailureCode.INVALID_REQUEST, failure.code)
            }
        }
        assertTrue(transport.requests.isEmpty(), "invalid credentials must never produce a request")
    }

    @Test
    fun `accepts a selection of exactly the 5000-character limit`() = runBlocking {
        val transport = RecordingTransport(listOf(httpResponse(200, microsoftBody("Hello"))))
        val adapter = microsoftAdapter(transport)
        val result = adapter.translate("a".repeat(5_000))
        assertEquals("Hello", result.text)
        assertEquals(1, transport.requests.size)
    }

    @Test
    fun `Microsoft maps every unclassified non-2xx status to service_error`() = runBlocking {
        for (status in listOf(400, 404, 405, 408, 413, 415, 422, 500, 502, 504)) {
            val transport = RecordingTransport(listOf(httpResponse(status, "{}")))
            val failure = assertThrows<ProviderProtocolFailure> {
                runBlocking { microsoftAdapter(transport).translate("Hallo") }
            }
            assertEquals(AdapterFailureCode.SERVICE_ERROR, failure.code, "status $status")
        }
    }

    @Test
    fun `Microsoft exhaustion requires the numeric 403001 code, not its string form`() = runBlocking {
        val stringCode = RecordingTransport(listOf(httpResponse(403, """{"error":{"code":"403001"}}""")))
        assertEquals(
            AdapterFailureCode.AUTHENTICATION,
            assertThrows<ProviderProtocolFailure> { runBlocking { microsoftAdapter(stringCode).translate("Hallo") } }.code,
        )

        val numericCode = RecordingTransport(listOf(httpResponse(403, """{"error":{"code":403001}}""")))
        assertEquals(
            AdapterFailureCode.EXHAUSTED,
            assertThrows<ProviderProtocolFailure> { runBlocking { microsoftAdapter(numericCode).translate("Hallo") } }.code,
        )
    }

    @Test
    fun `Microsoft availability check propagates throttling instead of reporting exhaustion`() {
        val transport = RecordingTransport(listOf(httpResponse(429, """{"error":{"code":429000}}""")))
        val failure = assertThrows<ProviderProtocolFailure> { runBlocking { microsoftAdapter(transport).checkAvailability() } }
        assertEquals(AdapterFailureCode.RATE_LIMITED, failure.code)
        assertEquals(1, transport.requests.size)
    }

    @Test
    fun `DeepL availability check propagates authentication and throttling failures`() {
        for ((status, code) in listOf(401 to AdapterFailureCode.AUTHENTICATION, 529 to AdapterFailureCode.RATE_LIMITED)) {
            val transport = RecordingTransport(listOf(httpResponse(status, """{"message":"synthetic"}""")))
            val failure = assertThrows<ProviderProtocolFailure> { runBlocking { deepLAdapter(transport).checkAvailability() } }
            assertEquals(code, failure.code, "status $status")
        }
    }

    @Test
    fun `DeepL translation maps 401 and 408 like the desktop adapter`() = runBlocking {
        for ((status, code) in listOf(
            401 to AdapterFailureCode.AUTHENTICATION,
            408 to AdapterFailureCode.SERVICE_ERROR,
            504 to AdapterFailureCode.SERVICE_ERROR,
        )) {
            val transport = RecordingTransport(listOf(httpResponse(status, """{"message":"synthetic"}""")))
            val failure = assertThrows<ProviderProtocolFailure> {
                runBlocking { deepLAdapter(transport).translate("Hallo") }
            }
            assertEquals(code, failure.code, "status $status")
        }
    }

    @Test
    fun `rejects a declared oversized body without reading it`() {
        val transport = RecordingTransport(
            listOf(
                ProviderTransportResponse(
                    status = 200,
                    headers = mapOf("Content-Length" to "300000"),
                    body = object : ProviderResponseBody {
                        override suspend fun readChunk(): ByteArray? =
                            throw AssertionError("body must not be read after the Content-Length preflight")
                    },
                ),
            ),
        )
        val failure = assertThrows<ProviderProtocolFailure> { runBlocking { microsoftAdapter(transport).translate("Hallo") } }
        assertEquals(AdapterFailureCode.INVALID_OUTPUT, failure.code)
    }

    @Test
    fun `rejects a redirect status without reading or following it`() {
        val transport = RecordingTransport(
            listOf(
                ProviderTransportResponse(
                    status = 302,
                    headers = mapOf("location" to "https://example.invalid/steal"),
                    body = object : ProviderResponseBody {
                        override suspend fun readChunk(): ByteArray? =
                            throw AssertionError("a redirect body must not be read")
                    },
                ),
            ),
        )
        val failure = assertThrows<ProviderProtocolFailure> { runBlocking { microsoftAdapter(transport).translate("Hallo") } }
        assertEquals(AdapterFailureCode.NETWORK, failure.code)
    }

    @Test
    fun `rejects a body that is not valid UTF-8`() {
        val transport = RecordingTransport(
            listOf(
                ProviderTransportResponse(
                    status = 200,
                    headers = mapOf("content-length" to "2"),
                    body = responseBody(byteArrayOf(0xC3.toByte(), 0x28)),
                ),
            ),
        )
        val failure = assertThrows<ProviderProtocolFailure> { runBlocking { deepLAdapter(transport).translate("Hallo") } }
        assertEquals(AdapterFailureCode.INVALID_OUTPUT, failure.code)
    }

    @Test
    fun `rejects JSON syntax or trailing tokens that the desktop parser would reject`() = runBlocking {
        val lenientSyntax = RecordingTransport(
            listOf(httpResponse(200, """{"translations":[{"text":'x'}]}""")),
        )
        assertEquals(
            AdapterFailureCode.INVALID_OUTPUT,
            assertThrows<ProviderProtocolFailure> {
                runBlocking { deepLAdapter(lenientSyntax).translate("Hallo") }
            }.code,
        )

        val trailingTokens = RecordingTransport(
            listOf(httpResponse(200, """{"translations":[{"text":"x"}]} trailing""")),
        )
        assertEquals(
            AdapterFailureCode.INVALID_OUTPUT,
            assertThrows<ProviderProtocolFailure> {
                runBlocking { deepLAdapter(trailingTokens).translate("Hallo") }
            }.code,
        )
    }

    @Test
    fun `enforces the output character bound at the boundary`() = runBlocking {
        val accepted = "x".repeat(20_000)
        val transport = RecordingTransport(listOf(httpResponse(200, deepLBody(accepted))))
        assertEquals(accepted, deepLAdapter(transport).translate("Hallo").text)

        val rejected = RecordingTransport(listOf(httpResponse(200, deepLBody("x".repeat(20_001)))))
        val failure = assertThrows<ProviderProtocolFailure> { runBlocking { deepLAdapter(rejected).translate("Hallo") } }
        assertEquals(AdapterFailureCode.INVALID_OUTPUT, failure.code)

        val blank = RecordingTransport(listOf(httpResponse(200, deepLBody(" \r\n\t "))))
        assertEquals(
            AdapterFailureCode.INVALID_OUTPUT,
            assertThrows<ProviderProtocolFailure> { runBlocking { deepLAdapter(blank).translate("Hallo") } }.code,
        )
    }

    @Test
    fun `normalizes transport exceptions without a cause or request detail`() {
        val canary = "CANARY-selection-and-key"
        val transport = object : ProviderTransport {
            override suspend fun execute(request: ProviderRequest): ProviderTransportResponse =
                throw IOException("raw transport detail $canary ${request.body}")
        }
        val failure = assertThrows<ProviderProtocolFailure> { runBlocking { microsoftAdapter(transport).translate("Hallo $canary") } }
        assertEquals(AdapterFailureCode.NETWORK, failure.code)
        assertEquals("network", failure.message)
        assertNull(failure.cause, "raw causes must not be retained")
        assertFalse(failure.toString().contains(canary), "failure text must not echo request data")
    }

    @Test
    fun `cancellation is honored for availability checks without a transport call`() {
        val transport = RecordingTransport()
        val cancelled = object : ProviderRequestContext {
            override val isCancelled: Boolean = true
        }
        val failure = assertThrows<ProviderProtocolFailure> { runBlocking { deepLAdapter(transport).checkAvailability(cancelled) } }
        assertEquals(AdapterFailureCode.CANCELLED, failure.code)
        assertTrue(transport.requests.isEmpty())
    }

    @Test
    fun `DeepL usage stays unknown when a documented counter is null`() = runBlocking {
        val body = """{"character_count":null,"character_limit":100}"""
        val availability = deepLAdapter(RecordingTransport(listOf(httpResponse(200, body)))).checkAvailability()
        assertEquals(ProviderAvailabilityState.UNKNOWN, availability.state)
    }

    @Test
    fun `every formatted request pins a trusted host and denies redirects`() {
        val microsoftWithRegion = MicrosoftRequests.translate(
            ProviderCredentials.Microsoft(apiKey = "synthetic-ms", region = "westeurope"),
            "Hallo",
        )
        val microsoftWithoutRegion = MicrosoftRequests.translate(
            ProviderCredentials.Microsoft(apiKey = "synthetic-ms"),
            "Hallo",
        )
        val deepLFree = DeepLRequests.translate(ProviderCredentials.DeepL("synthetic:fx"), "Hallo")
        val deepLPaid = DeepLRequests.translate(ProviderCredentials.DeepL("synthetic"), "Hallo")
        val deepLUsageFree = DeepLRequests.usage(ProviderCredentials.DeepL("synthetic:fx"))
        val deepLUsagePaid = DeepLRequests.usage(ProviderCredentials.DeepL("synthetic"))
        val zpk = ZpkRequests.translate(ProviderCredentials.Zpk("synthetic-app", "synthetic-zpk"), "Hallo")
        val laraAuth = LaraRequests.auth(
            ProviderCredentials.Lara("synthetic-id", "synthetic-secret"),
            Instant.parse("2026-01-15T12:34:56.000Z"),
        )
        val laraTranslate = LaraRequests.translate(
            "synthetic-token",
            "Hallo",
            Instant.parse("2026-01-15T12:34:56.000Z"),
        )
        val traduck = TraduckRequests.translate(ProviderCredentials.Traduck("synthetic-traduck"), "Hallo")

        val requests = listOf(
            microsoftWithRegion,
            microsoftWithoutRegion,
            deepLFree,
            deepLPaid,
            deepLUsageFree,
            deepLUsagePaid,
            zpk,
            laraAuth,
            laraTranslate,
            traduck,
        )
        val trustedOrigins = setOf(
            "https://api.cognitive.microsofttranslator.com",
            "https://api.deepl.com",
            "https://api-free.deepl.com",
            "https://zpk.systems",
            "https://api.laratranslate.com",
            "https://traduck.com",
        )
        for (request in requests) {
            assertTrue(
                trustedOrigins.any { request.url.startsWith("$it/") },
                "request URL must start on a fixed trusted host: ${request.url}",
            )
            assertEquals(RedirectPolicy.DENY, request.redirectPolicy)
            assertEquals("error", request.redirectPolicy.wireValue)
        }

        assertEquals(
            "https://api-free.deepl.com/v2/translate",
            deepLFree.url,
        )
        assertEquals(
            "https://api.deepl.com/v2/translate",
            deepLPaid.url,
        )
        assertNull(deepLUsageFree.body)
        assertEquals("GET", deepLUsageFree.method)
    }

    @Test
    fun `Microsoft request body preserves umlauts, quotes, and backslashes as JSON text`() = runBlocking {
        val text = "Grüße \"zitiert\" \\ Pfad & <markup>"
        val transport = RecordingTransport(listOf(httpResponse(200, microsoftBody("Hello"))))
        microsoftAdapter(transport).translate(text)

        val body = requireNotNull(transport.requests.single().body)
        val parsed = JsonParser.parseString(body) as JsonArray
        assertEquals(text, parsed[0].asJsonObject.get("Text").asString)
        assertEquals(1, parsed.size())
    }

    @Test
    fun `redacts sensitive data class toString representations`() = runBlocking {
        val keyCanary = "CANARY-API-KEY-9876"
        val regionCanary = "canaryregion"
        val headerNameCanary = "X-CANARY-HEADER"
        val headerValueCanary = "CANARY-HEADER-VALUE"
        val selectionCanary = "CANARY-SELECTED-TEXT"
        val bodyCanary = "CANARY-RAW-BODY"
        val bodyToStringCanary = "CANARY-BODY-TOSTRING"
        val resultCanary = "CANARY-RESULT-TEXT"

        val msCreds = ProviderCredentials.Microsoft(apiKey = keyCanary, region = regionCanary)
        val deepLCreds = ProviderCredentials.DeepL(apiKey = "$keyCanary:fx")
        val zpkCreds = ProviderCredentials.Zpk(applicationId = "APP-$keyCanary", apiKey = keyCanary)
        val laraCreds = ProviderCredentials.Lara(accessKeyId = "ID-$keyCanary", accessKeySecret = "SECRET-$keyCanary")
        val traduckCreds = ProviderCredentials.Traduck(apiKey = keyCanary)
        val request = MicrosoftRequests.translate(msCreds, selectionCanary)
        val deepLRequest = DeepLRequests.translate(deepLCreds, selectionCanary)
        val zpkRequest = ZpkRequests.translate(zpkCreds, selectionCanary)
        val laraAuthRequest = LaraRequests.auth(laraCreds, Instant.parse("2026-01-15T12:34:56.000Z"))
        val laraTranslateRequest = LaraRequests.translate(headerValueCanary, selectionCanary, Instant.parse("2026-01-15T12:34:56.000Z"))
        val traduckRequest = TraduckRequests.translate(traduckCreds, selectionCanary)
        val customRequest = ProviderRequest(
            url = "https://example.invalid/$keyCanary",
            method = "POST",
            headers = mapOf(headerNameCanary to headerValueCanary),
            body = bodyCanary,
        )
        val response = ProviderTransportResponse(
            status = 200,
            headers = mapOf(headerNameCanary to headerValueCanary),
            body = object : ProviderResponseBody {
                override suspend fun readChunk(): ByteArray? = null
                override fun toString(): String = bodyToStringCanary
            },
        )
        val reply = ProviderReply(status = 200, body = bodyCanary)
        val transport = RecordingTransport(listOf(httpResponse(200, microsoftBody(resultCanary))))
        val translation = microsoftAdapter(transport).translate(selectionCanary)

        val rendered = listOf(
            msCreds.toString(),
            deepLCreds.toString(),
            zpkCreds.toString(),
            laraCreds.toString(),
            traduckCreds.toString(),
            request.toString(),
            deepLRequest.toString(),
            zpkRequest.toString(),
            laraAuthRequest.toString(),
            laraTranslateRequest.toString(),
            traduckRequest.toString(),
            customRequest.toString(),
            response.toString(),
            reply.toString(),
            translation.toString(),
        )
        val canaries = listOf(
            keyCanary,
            regionCanary,
            headerNameCanary,
            headerValueCanary,
            selectionCanary,
            bodyCanary,
            bodyToStringCanary,
            resultCanary,
        )
        for (text in rendered) {
            for (canary in canaries) {
                assertFalse(text.contains(canary), "toString must not leak $canary: $text")
            }
        }
        assertEquals("ProviderCredentials.Microsoft(apiKey=<redacted>, hasRegion=true)", msCreds.toString())
        assertEquals("ProviderCredentials.DeepL(apiKey=<redacted>)", deepLCreds.toString())
        assertEquals("ProviderCredentials.Zpk(applicationId=<redacted>, apiKey=<redacted>)", zpkCreds.toString())
        assertEquals("ProviderCredentials.Lara(accessKeyId=<redacted>, accessKeySecret=<redacted>)", laraCreds.toString())
        assertEquals("ProviderCredentials.Traduck(apiKey=<redacted>)", traduckCreds.toString())
        assertEquals(
            "ProviderRequest(method=POST, redirectPolicy=DENY, headerCount=1, hasBody=true)",
            customRequest.toString(),
        )
        assertEquals("ProviderTransportResponse(status=200, headerCount=1)", response.toString())
        assertEquals("ProviderReply(status=200, bodyLength=${bodyCanary.length})", reply.toString())
        assertEquals("AdapterTranslation(length=${resultCanary.length})", translation.toString())
    }

    @Test
    fun `preserves structured coroutine cancellation with a fresh sanitized exception and no cause or suppression`() =
        runBlocking {
            val canary = "CANARY-CANCEL-DETAIL"
            val directCancelTransport = object : ProviderTransport {
                override suspend fun execute(request: ProviderRequest): ProviderTransportResponse {
                    val raw = CancellationException("msg $canary").apply {
                        initCause(IOException("cause $canary"))
                        addSuppressed(IllegalStateException("suppressed $canary"))
                    }
                    throw raw
                }
            }
            val directCaught = assertThrows<CancellationException> {
                runBlocking { microsoftAdapter(directCancelTransport).translate("Hallo") }
            }
            assertSanitizedCancellation(directCaught, canary)

            val started = CompletableDeferred<Unit>()
            val waitingTransport = object : ProviderTransport {
                override suspend fun execute(request: ProviderRequest): ProviderTransportResponse {
                    started.complete(Unit)
                    awaitCancellation()
                }
            }
            var jobOutcome: Throwable? = null
            val job = launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    deepLAdapter(waitingTransport).translate("Hallo")
                } catch (throwable: Throwable) {
                    jobOutcome = throwable
                    throw throwable
                }
            }
            started.await()
            val parentCause = CancellationException("parent $canary").apply {
                initCause(IOException("parent cause $canary"))
            }
            job.cancel(parentCause)
            job.join()

            val caught = jobOutcome as? CancellationException
                ?: throw AssertionError("Expected CancellationException, got $jobOutcome")
            assertSanitizedCancellation(caught, canary)
        }

    @Test
    fun `mid-flight coroutine cancellation converted to IOException propagates fresh sanitized CancellationException`() =
        runBlocking {
            val canary = "CANARY-IO-AFTER-CANCEL"
            val started = CompletableDeferred<Unit>()
            val body = TrackingBody(chunks = emptyList())
            val transport = object : ProviderTransport {
                override suspend fun execute(request: ProviderRequest): ProviderTransportResponse =
                    ProviderTransportResponse(
                        status = 200,
                        body = object : ProviderResponseBody {
                            override suspend fun readChunk(): ByteArray? {
                                started.complete(Unit)
                                try {
                                    awaitCancellation()
                                } catch (_: CancellationException) {
                                    throw IOException("socket closed $canary")
                                }
                            }

                            override fun close() {
                                body.close()
                            }
                        },
                    )
            }

            var jobOutcome: Throwable? = null
            val job = launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    microsoftAdapter(transport).translate("Hallo")
                } catch (throwable: Throwable) {
                    jobOutcome = throwable
                    throw throwable
                }
            }
            started.await()
            job.cancel(CancellationException("outer $canary"))
            job.join()

            val caught = jobOutcome as? CancellationException
                ?: throw AssertionError("Expected sanitized CancellationException, got $jobOutcome")
            assertSanitizedCancellation(caught, canary)
            assertEquals(1, body.closeCount, "acquired body must be closed on mid-flight cancel")
        }

    @Test
    fun `mid-flight context invalidation wins over IOException during dispatch and body read`() = runBlocking {
        val dispatchContext = MutableRequestContext()
        val dispatchTransport = object : ProviderTransport {
            override suspend fun execute(request: ProviderRequest): ProviderTransportResponse {
                dispatchContext.isCancelled = true
                throw IOException("dispatch aborted")
            }
        }
        val dispatchFailure = assertThrows<ProviderProtocolFailure> {
            runBlocking { microsoftAdapter(dispatchTransport).translate("Hallo", dispatchContext) }
        }
        assertEquals(AdapterFailureCode.CANCELLED, dispatchFailure.code)

        val readContext = MutableRequestContext()
        val body = TrackingBody(
            chunks = emptyList(),
            onRead = {
                readContext.isCancelled = true
                throw IOException("read aborted")
            },
        )
        val readTransport = RecordingTransport(listOf(ProviderTransportResponse(status = 200, body = body)))
        val readFailure = assertThrows<ProviderProtocolFailure> {
            runBlocking { deepLAdapter(readTransport).translate("Hallo", readContext) }
        }
        assertEquals(AdapterFailureCode.CANCELLED, readFailure.code)
        assertEquals(1, body.closeCount)
    }

    @Test
    fun `context invalidation wins over timeout, redirect refusal, limit refusal, coroutine cancel, and outcome`() =
        runBlocking {
            // 1. Timeout
            val timeoutContext = MutableRequestContext()
            val timeoutBody = TrackingBody(
                chunks = emptyList(),
                onRead = {
                    timeoutContext.isCancelled = true
                    awaitCancellation()
                },
            )
            val timeoutAdapter = MicrosoftTranslatorAdapter(
                credentials = ProviderCredentials.Microsoft(apiKey = "synthetic-ms-key", region = "westeurope"),
                transport = RecordingTransport(listOf(ProviderTransportResponse(status = 200, body = timeoutBody))),
                limits = AdapterLimits(timeoutMillis = 25L),
            )
            val timeoutFailure = assertThrows<ProviderProtocolFailure> {
                runBlocking { timeoutAdapter.translate("Hallo", timeoutContext) }
            }
            assertEquals(AdapterFailureCode.CANCELLED, timeoutFailure.code)
            assertEquals(1, timeoutBody.closeCount)

            // 2. Redirect refusal
            val redirectContext = MutableRequestContext()
            val redirectBody = TrackingBody(chunks = emptyList())
            val redirectTransport = object : ProviderTransport {
                override suspend fun execute(request: ProviderRequest): ProviderTransportResponse {
                    redirectContext.isCancelled = true
                    return ProviderTransportResponse(status = 302, body = redirectBody)
                }
            }
            val redirectFailure = assertThrows<ProviderProtocolFailure> {
                runBlocking { microsoftAdapter(redirectTransport).translate("Hallo", redirectContext) }
            }
            assertEquals(AdapterFailureCode.CANCELLED, redirectFailure.code)
            assertEquals(0, redirectBody.readCount)
            assertEquals(1, redirectBody.closeCount)

            // 3. Streamed limit refusal
            val limitContext = MutableRequestContext()
            val limitBody = TrackingBody(
                chunks = listOf(ByteArray(32)),
                onRead = { limitContext.isCancelled = true },
            )
            val limitAdapter = DeepLAdapter(
                credentials = ProviderCredentials.DeepL(apiKey = "synthetic-deepl:fx"),
                transport = RecordingTransport(listOf(ProviderTransportResponse(status = 200, body = limitBody))),
                limits = AdapterLimits(maxResponseBytes = 16),
            )
            val limitFailure = assertThrows<ProviderProtocolFailure> {
                runBlocking { limitAdapter.translate("Hallo", limitContext) }
            }
            assertEquals(AdapterFailureCode.CANCELLED, limitFailure.code)
            assertEquals(1, limitBody.closeCount)

            // 4. Coroutine cancellation
            val cancelContext = MutableRequestContext()
            val cancelTransport = object : ProviderTransport {
                override suspend fun execute(request: ProviderRequest): ProviderTransportResponse {
                    cancelContext.isCancelled = true
                    throw CancellationException("CANARY-CANCEL")
                }
            }
            val cancelFailure = assertThrows<ProviderProtocolFailure> {
                runBlocking { deepLAdapter(cancelTransport).translate("Hallo", cancelContext) }
            }
            assertEquals(AdapterFailureCode.CANCELLED, cancelFailure.code)

            // 5. Normal outcome invalidated during final read
            val outcomeContext = MutableRequestContext()
            val validBytes = deepLBody("Hello").toByteArray(StandardCharsets.UTF_8)
            val outcomeBody = TrackingBody(
                chunks = listOf(validBytes),
                onRead = { outcomeContext.isCancelled = true },
            )
            val outcomeTransport = RecordingTransport(listOf(ProviderTransportResponse(status = 200, body = outcomeBody)))
            val outcomeFailure = assertThrows<ProviderProtocolFailure> {
                runBlocking { deepLAdapter(outcomeTransport).translate("Hallo", outcomeContext) }
            }
            assertEquals(AdapterFailureCode.CANCELLED, outcomeFailure.code)
            assertEquals(1, outcomeBody.closeCount)
        }

    @Test
    fun `preflights all case-insensitive Content-Length values, OWS whitespace, and values beyond Long MAX`() {
        val oversizedHeaderMaps = listOf(
            linkedMapOf("Content-Length" to "10", "content-length" to "262145"),
            linkedMapOf("CONTENT-LENGTH" to " 262145 "),
            linkedMapOf("Content-Length" to "\t262145\t"),
            linkedMapOf("Content-Length" to "10, 262145"),
            linkedMapOf("Content-Length" to "00000000262145"),
            linkedMapOf("Content-Length" to "9223372036854775808"),
            linkedMapOf("Content-Length" to "99999999999999999999999999999999999999"),
        )
        for (headers in oversizedHeaderMaps) {
            val body = TrackingBody(
                chunks = emptyList(),
                onRead = { throw AssertionError("body must not be read after Content-Length preflight for $headers") },
            )
            val transport = RecordingTransport(listOf(ProviderTransportResponse(status = 200, headers = headers, body = body)))
            val failure = assertThrows<ProviderProtocolFailure> {
                runBlocking { microsoftAdapter(transport).translate("Hallo") }
            }
            assertEquals(AdapterFailureCode.INVALID_OUTPUT, failure.code, "headers=$headers")
            assertEquals(0, body.readCount, "headers=$headers")
            assertEquals(1, body.closeCount, "headers=$headers")
        }

        // Exact boundary with leading zeros and OWS passes preflight
        val okBody = TrackingBody(chunks = listOf(deepLBody("Hello").toByteArray(StandardCharsets.UTF_8)))
        val okTransport = RecordingTransport(
            listOf(
                ProviderTransportResponse(
                    status = 200,
                    headers = mapOf("Content-Length" to " \t0000262144\t "),
                    body = okBody,
                ),
            ),
        )
        val result = runBlocking { deepLAdapter(okTransport).translate("Hallo") }
        assertEquals("Hello", result.text)
        assertEquals(1, okBody.closeCount)
    }

    @Test
    fun `falls back to overflow-safe streamed cap when Content-Length is absent or invalid`() {
        val invalidHeaderMaps = listOf(
            emptyMap(),
            mapOf("Content-Length" to ""),
            mapOf("Content-Length" to "   "),
            mapOf("Content-Length" to "not-a-number"),
            mapOf("Content-Length" to "-1"),
            mapOf("Content-Length" to "+300000"),
            mapOf("Content-Length" to "300000\r\n"),
        )
        val validJson = deepLBody("Ok").toByteArray(StandardCharsets.UTF_8)
        for (headers in invalidHeaderMaps) {
            val adapter = DeepLAdapter(
                credentials = ProviderCredentials.DeepL(apiKey = "synthetic-deepl:fx"),
                transport = RecordingTransport(
                    listOf(
                        ProviderTransportResponse(
                            status = 200,
                            headers = headers,
                            body = TrackingBody(chunks = listOf(validJson)),
                        ),
                    ),
                ),
                limits = AdapterLimits(maxResponseBytes = validJson.size),
            )
            assertEquals("Ok", runBlocking { adapter.translate("Hallo") }.text, "exact limit for $headers")

            val oversizedBody = TrackingBody(
                chunks = listOf(ByteArray(validJson.size), ByteArray(1)),
            )
            val oversizedAdapter = DeepLAdapter(
                credentials = ProviderCredentials.DeepL(apiKey = "synthetic-deepl:fx"),
                transport = RecordingTransport(
                    listOf(
                        ProviderTransportResponse(
                            status = 200,
                            headers = headers,
                            body = oversizedBody,
                        ),
                    ),
                ),
                limits = AdapterLimits(maxResponseBytes = validJson.size),
            )
            val failure = assertThrows<ProviderProtocolFailure> {
                runBlocking { oversizedAdapter.translate("Hallo") }
            }
            assertEquals(AdapterFailureCode.INVALID_OUTPUT, failure.code, "streamed cap for $headers")
            assertEquals(1, oversizedBody.closeCount, "body closed on streamed cap for $headers")
        }
    }

    @Test
    fun `closes acquired response body on every exit path and honors idempotent close`() {
        // Success + idempotent second close
        val successBody = TrackingBody(chunks = listOf(microsoftBody("Hello").toByteArray(StandardCharsets.UTF_8)))
        assertEquals(
            "Hello",
            runBlocking { microsoftAdapter(RecordingTransport(listOf(ProviderTransportResponse(200, emptyMap(), successBody)))).translate("Hallo") }.text,
        )
        assertEquals(1, successBody.closeCount)
        successBody.close() // idempotent extra close must not fail
        assertEquals(2, successBody.closeCount)

        // Redirect
        val redirectBody = TrackingBody(chunks = emptyList())
        assertEquals(
            AdapterFailureCode.NETWORK,
            assertThrows<ProviderProtocolFailure> {
                runBlocking { microsoftAdapter(RecordingTransport(listOf(ProviderTransportResponse(301, emptyMap(), redirectBody)))).translate("Hallo") }
            }.code,
        )
        assertEquals(0, redirectBody.readCount)
        assertEquals(1, redirectBody.closeCount)

        // Invalid UTF-8
        val badUtf8Body = TrackingBody(chunks = listOf(byteArrayOf(0xC3.toByte(), 0x28)))
        assertEquals(
            AdapterFailureCode.INVALID_OUTPUT,
            assertThrows<ProviderProtocolFailure> {
                runBlocking { deepLAdapter(RecordingTransport(listOf(ProviderTransportResponse(200, emptyMap(), badUtf8Body)))).translate("Hallo") }
            }.code,
        )
        assertEquals(1, badUtf8Body.closeCount)

        // Timeout during body read
        val stalledBody = TrackingBody(chunks = emptyList(), onRead = { awaitCancellation() })
        val timeoutAdapter = DeepLAdapter(
            credentials = ProviderCredentials.DeepL(apiKey = "synthetic-deepl:fx"),
            transport = RecordingTransport(listOf(ProviderTransportResponse(200, emptyMap(), stalledBody))),
            limits = AdapterLimits(timeoutMillis = 25L),
        )
        assertEquals(
            AdapterFailureCode.TIMEOUT,
            assertThrows<ProviderProtocolFailure> { runBlocking { timeoutAdapter.translate("Hallo") } }.code,
        )
        assertEquals(1, stalledBody.closeCount)
    }

    @Test
    fun `non-masking safe close policy ignores close exceptions without leaking canaries or masking primary outcomes`() {
        val canary = "CANARY-CLOSE-FAILURE"
        val failingClose = { throw IOException("close error $canary") }

        // Success path
        val successBody = TrackingBody(
            chunks = listOf(deepLBody("Hello").toByteArray(StandardCharsets.UTF_8)),
            onClose = failingClose,
        )
        val translation = runBlocking {
            deepLAdapter(RecordingTransport(listOf(ProviderTransportResponse(200, emptyMap(), successBody)))).translate("Hallo")
        }
        assertEquals("Hello", translation.text)
        assertEquals(1, successBody.closeCount)

        // Redirect failure path
        val redirectBody = TrackingBody(chunks = emptyList(), onClose = failingClose)
        val redirectFailure = assertThrows<ProviderProtocolFailure> {
            runBlocking { microsoftAdapter(RecordingTransport(listOf(ProviderTransportResponse(302, emptyMap(), redirectBody)))).translate("Hallo") }
        }
        assertEquals(AdapterFailureCode.NETWORK, redirectFailure.code)
        assertNull(redirectFailure.cause)
        assertTrue(redirectFailure.suppressedExceptions.isEmpty())
        assertFalse(redirectFailure.toString().contains(canary))
        assertEquals(1, redirectBody.closeCount)

        // Timeout failure path
        val timeoutBody = TrackingBody(
            chunks = emptyList(),
            onRead = { awaitCancellation() },
            onClose = failingClose,
        )
        val timeoutAdapter = MicrosoftTranslatorAdapter(
            credentials = ProviderCredentials.Microsoft(apiKey = "synthetic-ms-key", region = "westeurope"),
            transport = RecordingTransport(listOf(ProviderTransportResponse(200, emptyMap(), timeoutBody))),
            limits = AdapterLimits(timeoutMillis = 25L),
        )
        val timeoutFailure = assertThrows<ProviderProtocolFailure> {
            runBlocking { timeoutAdapter.translate("Hallo") }
        }
        assertEquals(AdapterFailureCode.TIMEOUT, timeoutFailure.code)
        assertNull(timeoutFailure.cause)
        assertTrue(timeoutFailure.suppressedExceptions.isEmpty())
        assertEquals(1, timeoutBody.closeCount)

        // Coroutine cancellation path
        val cancelBody = TrackingBody(
            chunks = emptyList(),
            onRead = { throw CancellationException("raw $canary") },
            onClose = failingClose,
        )
        val cancelCaught = assertThrows<CancellationException> {
            runBlocking { deepLAdapter(RecordingTransport(listOf(ProviderTransportResponse(200, emptyMap(), cancelBody)))).translate("Hallo") }
        }
        assertSanitizedCancellation(cancelCaught, canary)
        assertEquals(1, cancelBody.closeCount)
    }

    @Test
    fun `never swallows JVM Error thrown during dispatch, body read, or body close`() {
        val dispatchErrorTransport = object : ProviderTransport {
            override suspend fun execute(request: ProviderRequest): ProviderTransportResponse =
                throw AssertionError("fatal dispatch error")
        }
        assertThrows<AssertionError> {
            runBlocking { microsoftAdapter(dispatchErrorTransport).translate("Hallo") }
        }

        val readErrorBody = TrackingBody(
            chunks = emptyList(),
            onRead = { throw AssertionError("fatal read error") },
        )
        assertThrows<AssertionError> {
            runBlocking {
                deepLAdapter(RecordingTransport(listOf(ProviderTransportResponse(200, emptyMap(), readErrorBody)))).translate("Hallo")
            }
        }
        assertEquals(1, readErrorBody.closeCount, "body must still be closed when read throws Error")

        val closeErrorBody = TrackingBody(
            chunks = listOf(deepLBody("Hello").toByteArray(StandardCharsets.UTF_8)),
            onClose = { throw AssertionError("fatal close error") },
        )
        assertThrows<AssertionError> {
            runBlocking {
                deepLAdapter(RecordingTransport(listOf(ProviderTransportResponse(200, emptyMap(), closeErrorBody)))).translate("Hallo")
            }
        }
        assertEquals(1, closeErrorBody.closeCount)
    }

    @Test
    fun `Lara auth signs compact UTF-8 JSON bytes without HTML escaping and formats single-digit UTC days`() {
        val instant = Instant.parse("2026-01-05T03:04:05.000Z")
        val credentials = ProviderCredentials.Lara(
            accessKeyId = "id=a&b<c>'d",
            accessKeySecret = "secret=key&value",
        )
        val request = LaraRequests.auth(credentials, instant)

        val expectedBody = """{"id":"id=a&b<c>'d"}"""
        assertEquals(expectedBody, request.body, "Lara signed auth body must not HTML-escape characters")
        assertEquals("Mon, 05 Jan 2026 03:04:05 GMT", request.headers["X-Lara-Date"])

        val expectedMd5 = Base64.getEncoder().encodeToString(
            MessageDigest.getInstance("MD5").digest(expectedBody.toByteArray(StandardCharsets.UTF_8)),
        )
        assertEquals(expectedMd5, request.headers["Content-MD5"])

        val canonical = "POST\n/v2/auth\n$expectedMd5\napplication/json\nMon, 05 Jan 2026 03:04:05 GMT"
        val mac = Mac.getInstance("HmacSHA256").apply {
            init(SecretKeySpec(credentials.accessKeySecret.toByteArray(StandardCharsets.UTF_8), "HmacSHA256"))
        }
        val expectedSignature = Base64.getEncoder().encodeToString(
            mac.doFinal(canonical.toByteArray(StandardCharsets.UTF_8)),
        )
        assertEquals("Lara:$expectedSignature", request.headers["authorization"])
    }

    @Test
    fun `Lara validates auth token bounds and forbidden characters before calling translate`() = runBlocking {
        val invalidAuthBodies = listOf(
            """{"token":""}""",
            """{"token":123}""",
            """{"token":"tok en"}""",
            """{"token":"tok\nen"}""",
            """{"token":"tok\u0000en"}""",
            """{"token":"tok\u007fen"}""",
            """{"token":"${"a".repeat(16_385)}"}""",
        )
        for (body in invalidAuthBodies) {
            val transport = RecordingTransport(listOf(httpResponse(200, body)))
            val failure = assertThrows<ProviderProtocolFailure> {
                runBlocking { laraAdapter(transport).translate("Hallo") }
            }
            assertEquals(AdapterFailureCode.INVALID_OUTPUT, failure.code, "body length=${body.length}")
            assertEquals(1, transport.requests.size, "invalid token must stop before /v2/translate")
        }

        val maxValidToken = "a".repeat(16_384)
        val validTransport = RecordingTransport(
            listOf(
                httpResponse(200, """{"token":"$maxValidToken"}"""),
                httpResponse(200, """{"translation":"Hello"}"""),
            ),
        )
        assertEquals("Hello", laraAdapter(validTransport).translate("Hallo").text)
        assertEquals(2, validTransport.requests.size)
    }

    @Test
    fun `Lara auth-stage unclear failures never infer exhaustion during checkAvailability or diagnostic probe`() =
        runBlocking {
            // checkAvailability: auth 500 -> service_error, 1 request, never exhausted
            val checkTransport = RecordingTransport(listOf(httpResponse(500, "{}")))
            val checkFailure = assertThrows<ProviderProtocolFailure> {
                runBlocking { laraAdapter(checkTransport).checkAvailability() }
            }
            assertEquals(AdapterFailureCode.SERVICE_ERROR, checkFailure.code)
            assertEquals(1, checkTransport.requests.size)

            // translate: selection translate fails unclearly, then probe's auth fails 500 -> service_error, 3 requests
            val probeAuthTransport = RecordingTransport(
                listOf(
                    httpResponse(200, """{"token":"fixture-token"}"""),
                    httpResponse(200, "{\"status\":500,\"data\":{\"type\":\"UnknownError\"}}\n"),
                    httpResponse(500, "{}"),
                ),
            )
            val probeAuthFailure = assertThrows<ProviderProtocolFailure> {
                runBlocking { laraAdapter(probeAuthTransport).translate("Hallo") }
            }
            assertEquals(AdapterFailureCode.SERVICE_ERROR, probeAuthFailure.code)
            assertEquals(3, probeAuthTransport.requests.size)

            // checkAvailability: translation-stage unclear 500 -> inferred exhausted
            val checkTranslateUnclear = RecordingTransport(
                listOf(
                    httpResponse(200, """{"token":"fixture-token"}"""),
                    httpResponse(200, "{\"status\":500,\"data\":{\"type\":\"UnknownError\"}}\n"),
                ),
            )
            val availability = laraAdapter(checkTranslateUnclear).checkAvailability()
            assertEquals(ProviderAvailabilityState.EXHAUSTED, availability.state)
            assertEquals(2, checkTranslateUnclear.requests.size)
        }

    @Test
    fun `Lara NDJSON handles explicit non-2xx frames without probing and rejects malformed frames`() = runBlocking {
        for ((frameStatus, expected) in listOf(
            401 to AdapterFailureCode.AUTHENTICATION,
            429 to AdapterFailureCode.RATE_LIMITED,
            503 to AdapterFailureCode.SERVICE_ERROR,
            422 to AdapterFailureCode.INVALID_REQUEST,
            504 to AdapterFailureCode.TIMEOUT,
        )) {
            val transport = RecordingTransport(
                listOf(
                    httpResponse(200, """{"token":"fixture-token"}"""),
                    httpResponse(200, "{\"status\":$frameStatus,\"data\":{}}\n"),
                ),
            )
            val failure = assertThrows<ProviderProtocolFailure> {
                runBlocking { laraAdapter(transport).translate("Hallo") }
            }
            assertEquals(expected, failure.code, "NDJSON frame status $frameStatus")
            assertEquals(2, transport.requests.size, "explicit NDJSON status $frameStatus must not trigger probe")
        }

        for (badBody in listOf("", "   \n  ", "not-json\nstill-bad", "42", "[1,2]")) {
            val transport = RecordingTransport(
                listOf(
                    httpResponse(200, """{"token":"fixture-token"}"""),
                    httpResponse(200, badBody),
                ),
            )
            val failure = assertThrows<ProviderProtocolFailure> {
                runBlocking { laraAdapter(transport).translate("Hallo") }
            }
            assertEquals(AdapterFailureCode.INVALID_OUTPUT, failure.code, "bad NDJSON body")
            assertEquals(2, transport.requests.size)
        }
    }

    @Test
    fun `revalidates context isCurrent before ZPK diagnostic, Lara translate, and Lara diagnostic`() = runBlocking {
        // 1. ZPK: isCurrent becomes false after unclear failure -> no diagnostic probe
        val zpkContext = MutableRequestContext()
        val zpkTransport = RecordingTransport(
            replies = listOf(httpResponse(200, """{"success":false,"errors":[{"id":"UNDOCUMENTED_ERROR"}]}""")),
            onExecute = { zpkContext.current = false },
        )
        val zpkFailure = assertThrows<ProviderProtocolFailure> {
            runBlocking { zpkAdapter(zpkTransport).translate("Hallo", zpkContext) }
        }
        assertEquals(AdapterFailureCode.CANCELLED, zpkFailure.code)
        assertEquals(1, zpkTransport.requests.size, "stale context must block ZPK diagnostic probe")

        // 2. Lara: isCurrent becomes false after /v2/auth -> no /v2/translate
        val laraAuthContext = MutableRequestContext()
        val laraAuthTransport = RecordingTransport(
            replies = listOf(httpResponse(200, """{"token":"fixture-token"}""")),
            onExecute = { laraAuthContext.current = false },
        )
        val laraAuthFailure = assertThrows<ProviderProtocolFailure> {
            runBlocking { laraAdapter(laraAuthTransport).translate("Hallo", laraAuthContext) }
        }
        assertEquals(AdapterFailureCode.CANCELLED, laraAuthFailure.code)
        assertEquals(1, laraAuthTransport.requests.size, "stale context after Lara auth must block /v2/translate")

        // 3. Lara: isCurrent becomes false after unclear /v2/translate -> no diagnostic probe
        val laraProbeContext = MutableRequestContext()
        val laraProbeTransport = RecordingTransport(
            replies = listOf(
                httpResponse(200, """{"token":"fixture-token"}"""),
                httpResponse(200, "{\"status\":500,\"data\":{\"type\":\"UnknownError\"}}\n"),
            ),
            onExecute = { callNumber ->
                if (callNumber == 2) laraProbeContext.current = false
            },
        )
        val laraProbeFailure = assertThrows<ProviderProtocolFailure> {
            runBlocking { laraAdapter(laraProbeTransport).translate("Hallo", laraProbeContext) }
        }
        assertEquals(AdapterFailureCode.CANCELLED, laraProbeFailure.code)
        assertEquals(2, laraProbeTransport.requests.size, "stale context must block Lara diagnostic probe")
    }

    @Test
    fun `ZPK explicit error code fallback and Traduck non-2xx statuses never trigger probes`() = runBlocking {
        // ZPK errors[].code fallback and case insensitivity
        for ((code, expected) in listOf(
            "invalid_application_id" to AdapterFailureCode.AUTHENTICATION,
            "too_many_requests" to AdapterFailureCode.RATE_LIMITED,
            "text_too_long" to AdapterFailureCode.INVALID_REQUEST,
        )) {
            val transport = RecordingTransport(
                listOf(httpResponse(200, """{"success":false,"errors":[{"code":"$code"}]}""")),
            )
            val failure = assertThrows<ProviderProtocolFailure> {
                runBlocking { zpkAdapter(transport).translate("Hallo") }
            }
            assertEquals(expected, failure.code, "ZPK code $code")
            assertEquals(1, transport.requests.size)
        }

        // ZPK explicit HTTP statuses never probe
        for ((status, expected) in listOf(
            400 to AdapterFailureCode.INVALID_REQUEST,
            404 to AdapterFailureCode.INVALID_REQUEST,
            405 to AdapterFailureCode.INVALID_REQUEST,
            408 to AdapterFailureCode.TIMEOUT,
            413 to AdapterFailureCode.INVALID_REQUEST,
            415 to AdapterFailureCode.INVALID_REQUEST,
            422 to AdapterFailureCode.INVALID_REQUEST,
            502 to AdapterFailureCode.SERVICE_ERROR,
        )) {
            val transport = RecordingTransport(listOf(httpResponse(status, "{}")))
            val failure = assertThrows<ProviderProtocolFailure> {
                runBlocking { zpkAdapter(transport).translate("Hallo") }
            }
            assertEquals(expected, failure.code, "ZPK status $status")
            assertEquals(1, transport.requests.size)
        }

        // Traduck HTTP 500 is service_error in both translate and checkAvailability (never inferred exhaustion)
        val trTranslate500 = RecordingTransport(listOf(httpResponse(500, "{}")))
        assertEquals(
            AdapterFailureCode.SERVICE_ERROR,
            assertThrows<ProviderProtocolFailure> { runBlocking { traduckAdapter(trTranslate500).translate("Hallo") } }.code,
        )
        assertEquals(1, trTranslate500.requests.size)

        val trCheck500 = RecordingTransport(listOf(httpResponse(500, "{}")))
        assertEquals(
            AdapterFailureCode.SERVICE_ERROR,
            assertThrows<ProviderProtocolFailure> { runBlocking { traduckAdapter(trCheck500).checkAvailability() } }.code,
        )
        assertEquals(1, trCheck500.requests.size)
    }

    private fun assertSanitizedCancellation(exception: CancellationException, canary: String) {
        assertEquals("cancelled", exception.message)
        assertNull(exception.cause, "sanitized CancellationException must not retain a cause")
        assertTrue(exception.suppressedExceptions.isEmpty(), "sanitized CancellationException must not retain suppressed exceptions")
        assertFalse(exception.toString().contains(canary), "sanitized CancellationException must not leak canary")
    }

    private fun microsoftAdapter(transport: ProviderTransport): MicrosoftTranslatorAdapter =
        MicrosoftTranslatorAdapter(
            credentials = ProviderCredentials.Microsoft(
                apiKey = "synthetic-ms-key",
                region = "westeurope",
            ),
            transport = transport,
        )

    private fun deepLAdapter(transport: ProviderTransport): DeepLAdapter =
        DeepLAdapter(
            credentials = ProviderCredentials.DeepL(apiKey = "synthetic-deepl:fx"),
            transport = transport,
        )

    private fun zpkAdapter(transport: ProviderTransport): ZpkAdapter =
        ZpkAdapter(
            credentials = ProviderCredentials.Zpk(
                applicationId = "synthetic-zpk-app",
                apiKey = "synthetic-zpk-key",
            ),
            transport = transport,
        )

    private fun laraAdapter(
        transport: ProviderTransport,
        clock: Clock = Clock.fixed(Instant.parse("2026-01-15T12:34:56.000Z"), ZoneOffset.UTC),
    ): LaraAdapter =
        LaraAdapter(
            credentials = ProviderCredentials.Lara(
                accessKeyId = "synthetic-lara-id",
                accessKeySecret = "synthetic-lara-secret",
            ),
            transport = transport,
            clock = clock,
        )

    private fun traduckAdapter(transport: ProviderTransport): TraduckAdapter =
        TraduckAdapter(
            credentials = ProviderCredentials.Traduck(apiKey = "synthetic-traduck-key"),
            transport = transport,
        )

    private fun microsoftBody(text: String): String {
        val translation = JsonObject().apply {
            addProperty("text", text)
            addProperty("to", "en")
        }
        val item = JsonObject().apply {
            add("translations", JsonArray().apply { add(translation) })
        }
        return JsonArray().apply { add(item) }.toString()
    }

    private fun deepLBody(text: String): String {
        val translation = JsonObject().apply { addProperty("text", text) }
        val root = JsonObject().apply {
            add("translations", JsonArray().apply { add(translation) })
        }
        return root.toString()
    }

    private class RecordingTransport(
        private val replies: List<ProviderTransportResponse> = emptyList(),
        private val onExecute: ((Int) -> Unit)? = null,
    ) : ProviderTransport {
        val requests: MutableList<ProviderRequest> = mutableListOf()

        override suspend fun execute(request: ProviderRequest): ProviderTransportResponse {
            requests += request
            onExecute?.invoke(requests.size)
            return replies.getOrNull(requests.size - 1)
                ?: throw AssertionError("Unexpected transport call #${requests.size}")
        }
    }

    private class MutableRequestContext(
        override var isCancelled: Boolean = false,
        var current: Boolean = true,
    ) : ProviderRequestContext {
        override fun isCurrent(): Boolean = current
    }

    private class TrackingBody(
        private val chunks: List<ByteArray>,
        private val onRead: (suspend () -> Unit)? = null,
        private val onClose: (() -> Unit)? = null,
    ) : ProviderResponseBody {
        private var index = 0
        var readCount: Int = 0
            private set
        var closeCount: Int = 0
            private set

        override suspend fun readChunk(): ByteArray? {
            readCount += 1
            onRead?.invoke()
            if (index >= chunks.size) return null
            return chunks[index++]
        }

        override fun close() {
            closeCount += 1
            onClose?.invoke()
        }
    }
}
