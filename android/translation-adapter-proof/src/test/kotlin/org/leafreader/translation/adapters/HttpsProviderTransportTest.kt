package org.leafreader.translation.adapters

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.net.URL
import java.util.Arrays
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout

/**
 * Controlled transport tests for the native [HttpsProviderTransport] through the injected
 * [HttpsConnectionOpener] seam.
 *
 * These tests use synthetic payloads and controlled fake connections only. They exercise the fixed
 * vendor request policy (URL/method/headers/body framing), redirect refusal, content-length and
 * streamed byte bounds, timeout, active abort, deterministic cleanup, redacted failures, and
 * single-attempt app-level behavior (one opener call; any platform-internal retry is outside this
 * seam). No vendor host, credential, or vendor response is contacted.
 *
 * The loopback tests drive the production platform opener against a local plain-socket listener
 * that accepts and stalls during the TLS handshake. They configure no trust override, hostname
 * verifier, or proxy. They measure what actually happens on this JVM: an active abort triggered by
 * coroutine cancellation or the hard wall-clock deadline ends a stalled handshake through a
 * cross-thread `HttpsURLConnection.disconnect()`, which is the primitive the transport now uses.
 * Android runtime, OkHttp, live TLS sessions, and proxy/DNS behavior remain unverified.
 */
class HttpsProviderTransportTest {

    @Test
    fun `sends one validated Microsoft translate request with fixed headers and fixed length streaming`() =
        runBlocking {
            val connection = FakeHttpsConnection()
            val opener = FakeConnectionOpener { connection }
            val transport = httpsTransport(opener)
            val request = microsoftTranslateRequest()

            val reply = transport.execute(request)
            val bodyBytes = readAll(reply)

            assertEquals(1, opener.openCount)
            assertEquals(MicrosoftRequests.TRANSLATE_URL, opener.openedUrls.single().toString())
            assertEquals("POST", connection.requestMethod)
            assertEquals(true, connection.doInput)
            assertEquals(true, connection.doOutput)
            assertEquals(2_000, connection.connectTimeout)
            assertEquals(2_000, connection.readTimeout)
            assertEquals(false, connection.instanceFollowRedirects)
            assertEquals(false, connection.useCaches)
            assertEquals(1, connection.instanceFollowRedirectsSetCount, "transport must explicitly set instanceFollowRedirects")
            assertEquals(1, connection.useCachesSetCount, "transport must explicitly set useCaches")
            assertEquals(1, connection.connectTimeoutSetCount, "transport must explicitly set connectTimeout")
            assertEquals(1, connection.readTimeoutSetCount, "transport must explicitly set readTimeout")
            assertEquals(1, connection.requestMethodSetCount, "transport must explicitly set requestMethod")
            assertEquals(1, connection.doInputSetCount, "transport must explicitly set doInput")
            assertEquals(1, connection.doOutputSetCount, "transport must explicitly set doOutput")
            assertTrue(
                connection.setRequestPropertyCalls.any { it.first == "Connection" && it.second == "close" },
                "transport must set Connection: close, got ${connection.setRequestPropertyCalls}",
            )
            assertTrue(
                connection.setRequestPropertyCalls.any { it.first == "Accept-Encoding" && it.second == "identity" },
                "transport must set Accept-Encoding: identity, got ${connection.setRequestPropertyCalls}",
            )
            assertTrue(
                connection.setRequestPropertyCalls.any { it.first == "content-type" && it.second == "application/json" },
                "transport must set the validated content type, got ${connection.setRequestPropertyCalls}",
            )
            assertTrue(
                connection.setRequestPropertyCalls.any { it.first == "Ocp-Apim-Subscription-Key" && it.second == "synthetic-ms-key" },
                "transport must set the validated subscription key header, got ${connection.setRequestPropertyCalls}",
            )
            assertTrue(
                connection.setRequestPropertyCalls.any { it.first == "Ocp-Apim-Subscription-Region" && it.second == "westeurope" },
                "transport must set the validated subscription region header, got ${connection.setRequestPropertyCalls}",
            )
            assertEquals(
                listOf(request.body!!.toByteArray(Charsets.UTF_8).size),
                connection.fixedLengthStreamingModeCalls,
            )
            assertEquals(request.body!!.toByteArray(Charsets.UTF_8).size, connection.writtenBytes.size())
            assertTrue(
                Arrays.equals(request.body!!.toByteArray(Charsets.UTF_8), connection.writtenBytes.toByteArray()),
                "fixed-length streaming mode must write the exact validated body bytes",
            )
            assertEquals(200, reply.status)
            assertEquals(1, connection.lastStream!!.closeCount, "acquired stream must be closed by the bounded body read")
            assertEquals(1, connection.disconnectCount, "clean disconnect expected after body close")
        }

    @Test
    fun `sends a bodyless DeepL usage check as a GET without fixed length streaming`() = runBlocking<Unit> {
        val connection = FakeHttpsConnection()
        val opener = FakeConnectionOpener { connection }
        val transport = httpsTransport(opener)

        val reply = transport.execute(DeepLRequests.usage(ProviderCredentials.DeepL("synthetic-deepl:fx")))

        assertEquals(1, opener.openCount)
        assertEquals("GET", connection.requestMethod)
        assertEquals(false, connection.doOutput)
        assertEquals(1, connection.requestMethodSetCount, "transport must explicitly set requestMethod for the bodyless GET")
        assertEquals(1, connection.doInputSetCount, "transport must explicitly set doInput")
        assertEquals(1, connection.doOutputSetCount, "transport must explicitly set doOutput for the bodyless GET")
        assertEquals(1, connection.instanceFollowRedirectsSetCount)
        assertEquals(1, connection.useCachesSetCount)
        assertEquals(1, connection.connectTimeoutSetCount)
        assertEquals(1, connection.readTimeoutSetCount)
        assertTrue(connection.fixedLengthStreamingModeCalls.isEmpty(), "bodyless GET must not use fixed-length streaming")
        assertEquals(200, reply.status)
        readAll(reply)
    }

    @Test
    fun `refuses a vendor endpoint outside the allowlist before opening any connection`() {
        val opener = FakeConnectionOpener { throw AssertionError("no connection may open") }
        val transport = httpsTransport(opener)

        val failure = assertThrows(ProviderProtocolFailure::class.java) { runBlocking { transport.execute(disallowedMicrosoftRequest()) } }

        assertEquals(AdapterFailureCode.INVALID_REQUEST, failure.code)
        assertEquals(0, opener.openCount)
    }

    @Test
    fun `refuses a non https vendor url before opening any connection`() {
        val opener = FakeConnectionOpener { throw AssertionError("no connection may open") }
        val transport = httpsTransport(opener)

        val failure = assertThrows(ProviderProtocolFailure::class.java) { runBlocking { transport.execute(httpMicrosoftRequest()) } }

        assertEquals(AdapterFailureCode.INVALID_REQUEST, failure.code)
        assertEquals(0, opener.openCount)
    }

    @Test
    fun `refuses a redirect response without reading or following it and cleans up`() = runBlocking {
        val connection = FakeHttpsConnection(responseStatus = 302)
        val opener = FakeConnectionOpener { connection }
        val transport = httpsTransport(opener)

        val failure = assertThrows(ProviderProtocolFailure::class.java) { runBlocking { transport.execute(microsoftTranslateRequest()) } }

        assertEquals(AdapterFailureCode.NETWORK, failure.code)
        assertEquals(0, connection.openInputStreamCount, "a redirect body must never be opened")
        assertEquals(0, connection.openErrorStreamCount, "a redirect body must never be opened")
        assertNull(connection.lastStream, "a redirect body must never be opened")
        assertEquals(1, connection.disconnectCount, "deterministic disconnect expected after redirect refusal")
    }

    @Test
    fun `preflights an oversized content length without reading the body and cleans up`() = runBlocking {
        val connection = FakeHttpsConnection(
            responseStatus = 200,
            responseHeaders = mapOf("content-length" to "300000"),
        )
        val opener = FakeConnectionOpener { connection }
        val transport = httpsTransport(opener, maxResponseBytes = 256 * 1024)

        val failure = assertThrows(ProviderProtocolFailure::class.java) { runBlocking { transport.execute(microsoftTranslateRequest()) } }

        assertEquals(AdapterFailureCode.INVALID_OUTPUT, failure.code)
        assertEquals(0, connection.openInputStreamCount, "an oversized content length body must never be opened")
        assertEquals(0, connection.openErrorStreamCount, "an oversized content length body must never be opened")
        assertNull(connection.lastStream, "an oversized content length body must never be opened")
        assertEquals(1, connection.disconnectCount, "deterministic disconnect expected after content-length preflight refusal")
    }

    @Test
    fun `passes at the exact streamed byte cap and fails one byte over`() = runBlocking {
        val exact = FakeHttpsConnection(responsePayload = ByteArray(16))
        val exactTransport = httpsTransport(FakeConnectionOpener { exact }, maxResponseBytes = 16)

        val exactReply = exactTransport.execute(microsoftTranslateRequest())
        val exactBody = readAll(exactReply)

        assertEquals(16, exactBody.size, "a body exactly at the cap must pass")
        assertEquals(1, exact.lastStream!!.closeCount, "the exact-cap body must be closed")
        assertEquals(1, exact.disconnectCount, "deterministic disconnect expected after an exact-cap body")

        val oversized = FakeHttpsConnection(responsePayload = ByteArray(17))
        val oversizedTransport = httpsTransport(FakeConnectionOpener { oversized }, maxResponseBytes = 16)

        val reply = oversizedTransport.execute(microsoftTranslateRequest())
        val failure = assertThrows(ProviderProtocolFailure::class.java) { runBlocking { readAll(reply) } }

        assertEquals(AdapterFailureCode.INVALID_OUTPUT, failure.code)
        assertEquals(1, oversized.lastStream!!.closeCount, "bounded body must be closed when the byte cap is exceeded")
        assertEquals(1, oversized.disconnectCount, "deterministic disconnect expected after byte-cap refusal")
    }

    @Test
    fun `times out a stuck blocking body read and cleans up`() = runBlocking {
        val connection = FakeHttpsConnection(stalled = true)
        val opener = FakeConnectionOpener { connection }
        val transport = httpsTransport(opener, maxResponseBytes = 256 * 1024, overallTimeoutMillis = 1_000L)

        val reply = transport.execute(microsoftTranslateRequest())
        val failure = assertThrows(ProviderProtocolFailure::class.java) { runBlocking { readAll(reply) } }

        assertEquals(AdapterFailureCode.TIMEOUT, failure.code)
        awaitDisconnect(connection)
        assertEquals(1, connection.lastStream!!.closeCount, "stuck body must be closed after the read timeout")
        assertEquals(1, connection.disconnectCount, "deterministic disconnect expected after the read timeout")
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    fun `propagates a fresh sanitized cancellation when a stuck blocking body read is cancelled`() = runBlocking {
        val connection = FakeHttpsConnection(stalled = true)
        val opener = FakeConnectionOpener { connection }
        val transport = httpsTransport(opener, maxResponseBytes = 256 * 1024, overallTimeoutMillis = 30_000L)

        var outcome: Throwable? = null
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                transport.execute(microsoftTranslateRequest()).body.readChunk()
            } catch (throwable: Throwable) {
                outcome = throwable
            }
        }
        withTimeout(10_000) {
            while ((connection.lastStream?.readCount ?: 0) == 0) {
                delay(5)
            }
        }
        job.cancel(CancellationException("outer"))
        withTimeout(10_000) { job.join() }

        val caught = outcome
        assertTrue(caught is CancellationException, "expected sanitized CancellationException, got $caught")
        assertEquals("cancelled", (caught as CancellationException).message)
        assertNull((caught as CancellationException).cause)
        assertTrue((caught as CancellationException).suppressedExceptions.isEmpty())
        awaitDisconnect(connection)
        assertEquals(1, connection.lastStream!!.closeCount, "stuck body must be closed on cancellation")
        assertEquals(1, connection.disconnectCount, "deterministic disconnect expected on cancellation")
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    fun `hard wall clock deadline aborts a slow drip body that stays under the read timeout`() = runBlocking {
        val drip = SlowDripInputStream()
        val connection = FakeHttpsConnection(responseStatus = 200, bodyStream = drip)
        val transport = httpsTransport(
            FakeConnectionOpener { connection },
            readTimeoutMillis = 5_000,
            overallTimeoutMillis = 200L,
        )

        val reply = transport.execute(microsoftTranslateRequest())
        val startedAt = System.nanoTime()
        val failure = assertThrows(ProviderProtocolFailure::class.java) { runBlocking { readAll(reply) } }
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)

        assertEquals(AdapterFailureCode.TIMEOUT, failure.code, "the hard deadline must classify as timeout")
        assertNull(failure.cause, "a timeout failure must not retain a cause")
        assertTrue(failure.suppressedExceptions.isEmpty(), "a timeout failure must not retain suppressed exceptions")
        assertTrue(elapsedMs < 1_500, "the hard deadline must bound the slow-drip body; elapsedMs=$elapsedMs")
        awaitDisconnect(connection)
        assertEquals(1, drip.closeCount, "the slow-drip stream must be closed exactly once")
        assertEquals(1, connection.disconnectCount, "the slow-drip connection must be disconnected exactly once")
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    fun `disconnects a connection opened after the abort instead of leaking it`() = runBlocking {
        val openerEntered = CountDownLatch(1)
        val releaseOpener = CountDownLatch(1)
        val lateConnection = FakeHttpsConnection()
        val opener = FakeConnectionOpener {
            openerEntered.countDown()
            releaseOpener.await(10, TimeUnit.SECONDS)
            lateConnection
        }
        val transport = httpsTransport(opener, overallTimeoutMillis = 30_000L)

        var outcome: Throwable? = null
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                transport.execute(microsoftTranslateRequest())
            } catch (throwable: Throwable) {
                outcome = throwable
            }
        }
        assertTrue(openerEntered.await(5, TimeUnit.SECONDS), "the opener must be in flight when the coroutine is cancelled")
        job.cancel(CancellationException("outer"))
        withTimeout(10_000) { job.join() }

        val caught = outcome
        assertTrue(caught is CancellationException, "expected sanitized cancellation, got $caught")
        assertEquals("cancelled", (caught as CancellationException).message)
        assertNull((caught as CancellationException).cause)
        assertTrue((caught as CancellationException).suppressedExceptions.isEmpty())

        releaseOpener.countDown()
        awaitDisconnect(lateConnection)
        assertEquals(1, opener.openCount, "the abort must not trigger a second opener call")
        assertEquals(1, lateConnection.disconnectCount, "a connection opened after the abort must be disconnected exactly once")
        assertEquals(0, lateConnection.openInputStreamCount, "no body stream may be opened after the abort")
        assertEquals(0, lateConnection.openErrorStreamCount, "no error stream may be opened after the abort")
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    fun `a slow disconnect does not block the cancelled caller`() = runBlocking {
        val disconnectStarted = CountDownLatch(1)
        val releaseDisconnect = CountDownLatch(1)
        val connection = FakeHttpsConnection(
            stalled = true,
            disconnectStarted = disconnectStarted,
            disconnectRelease = releaseDisconnect,
        )
        val transport = httpsTransport(FakeConnectionOpener { connection }, overallTimeoutMillis = 30_000L)

        var outcome: Throwable? = null
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                transport.execute(microsoftTranslateRequest()).body.readChunk()
            } catch (throwable: Throwable) {
                outcome = throwable
            }
        }
        withTimeout(10_000) {
            while ((connection.lastStream?.readCount ?: 0) == 0) {
                delay(5)
            }
        }
        val cancelAt = System.nanoTime()
        job.cancel(CancellationException("outer"))
        withTimeout(10_000) { job.join() }
        val elapsedAfterCancelMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - cancelAt)

        val caught = outcome
        assertTrue(caught is CancellationException, "expected sanitized cancellation, got $caught")
        assertEquals("cancelled", (caught as CancellationException).message)
        assertNull((caught as CancellationException).cause)
        assertTrue((caught as CancellationException).suppressedExceptions.isEmpty())
        assertTrue(
            elapsedAfterCancelMs < 1_500,
            "a blocked disconnect must not delay the cancelled caller; elapsedMs=$elapsedAfterCancelMs",
        )
        assertTrue(
            disconnectStarted.await(5, TimeUnit.SECONDS),
            "abort cleanup must run off the caller, on the cleanup dispatcher",
        )

        releaseDisconnect.countDown()
        awaitDisconnect(connection)
        assertEquals(1, connection.disconnectCount, "the blocked disconnect must still run exactly once")
        assertEquals(1, connection.lastStream!!.closeCount, "the stream must be closed before the slow disconnect")
    }

    @Test
    fun `normalizes a redacted transport failure without retry`() {
        val opener = FailingConnectionOpener()
        val transport = httpsTransport(opener)

        val failure = assertThrows(ProviderProtocolFailure::class.java) { runBlocking { transport.execute(microsoftTranslateRequest()) } }

        assertEquals(AdapterFailureCode.NETWORK, failure.code)
        assertEquals("network", failure.message)
        assertNull(failure.cause)
        assertTrue(failure.suppressedExceptions.isEmpty())
        assertFalse(failure.toString().contains("CANARY"))
        assertEquals(1, opener.openCount, "a redacted failure must not trigger any app-level retry")
    }

    @Test
    fun `maps a padded and an oversized numeric content length before reading any body`() = runBlocking {
        val padded = FakeHttpsConnection(
            responseStatus = 200,
            responseHeaders = mapOf("Content-Length" to " 0000300000\t"),
        )
        val paddedTransport = httpsTransport(FakeConnectionOpener { padded })

        val paddedFailure =
            assertThrows(ProviderProtocolFailure::class.java) { runBlocking { paddedTransport.execute(microsoftTranslateRequest()) } }

        assertEquals(AdapterFailureCode.INVALID_OUTPUT, paddedFailure.code)
        assertEquals(0, padded.openInputStreamCount, "a padded oversized content length must not open a body")
        assertEquals(0, padded.openErrorStreamCount, "a padded oversized content length must not open a body")
        assertNull(padded.lastStream, "a padded oversized content length must not open a body")
        assertEquals(1, padded.disconnectCount, "deterministic disconnect expected after the preflight refusal")

        val huge = FakeHttpsConnection(
            responseStatus = 200,
            responseHeaders = mapOf("content-length" to "999999999999999999999999999999"),
        )
        val hugeTransport = httpsTransport(FakeConnectionOpener { huge })

        val hugeFailure =
            assertThrows(ProviderProtocolFailure::class.java) { runBlocking { hugeTransport.execute(microsoftTranslateRequest()) } }

        assertEquals(AdapterFailureCode.INVALID_OUTPUT, hugeFailure.code)
        assertEquals(0, huge.openInputStreamCount, "a decimal beyond Long range must not open a body")
        assertEquals(0, huge.openErrorStreamCount, "a decimal beyond Long range must not open a body")
        assertNull(huge.lastStream, "a decimal beyond Long range must not open a body")
        assertEquals(1, huge.disconnectCount, "deterministic disconnect expected after the preflight refusal")
    }

    @Test
    fun `handles mixed-case content length case-insensitively and normalizes reply header names`() = runBlocking<Unit> {
        val oversized = FakeHttpsConnection(
            responseStatus = 200,
            responseHeaders = mapOf("CoNtEnT-LeNgTh" to "300000"),
        )
        val oversizedTransport = httpsTransport(FakeConnectionOpener { oversized })

        val oversizedFailure =
            assertThrows(ProviderProtocolFailure::class.java) { runBlocking { oversizedTransport.execute(microsoftTranslateRequest()) } }

        assertEquals(AdapterFailureCode.INVALID_OUTPUT, oversizedFailure.code)
        assertEquals(0, oversized.openInputStreamCount, "a mixed-case oversized content length must not open a body")
        assertEquals(0, oversized.openErrorStreamCount, "a mixed-case oversized content length must not open a body")
        assertNull(oversized.lastStream, "a mixed-case oversized content length must not open a body")
        assertEquals(1, oversized.disconnectCount)

        val payload = byteArrayOf(1, 2, 3)
        val accepted = FakeHttpsConnection(
            responseStatus = 200,
            responseHeaders = mapOf("CoNtEnT-LeNgTh" to payload.size.toString(), "X-MiXeD" to "value"),
            responsePayload = payload,
        )
        val acceptedTransport = httpsTransport(FakeConnectionOpener { accepted })

        val reply = acceptedTransport.execute(microsoftTranslateRequest())
        val body = readAll(reply)

        assertEquals(setOf("content-length", "x-mixed"), reply.headers.keys, "reply header names must be normalized")
        assertEquals(payload.size.toString(), reply.headers["content-length"])
        assertEquals(payload.size, body.size)
        assertEquals(1, accepted.openInputStreamCount)
        assertEquals(0, accepted.openErrorStreamCount)
    }

    @Test
    fun `reads a bounded error body for a 4xx response`() = runBlocking {
        val payload = "{\"error\":\"synthetic\"}".toByteArray()
        val connection = FakeHttpsConnection(
            responseStatus = 401,
            responseHeaders = mapOf("content-length" to payload.size.toString()),
            responsePayload = payload,
        )
        val transport = httpsTransport(FakeConnectionOpener { connection })

        val reply = transport.execute(microsoftTranslateRequest())
        val body = readAll(reply)

        assertEquals(401, reply.status)
        assertEquals(0, connection.openInputStreamCount, "a 4xx body must not be read through the input stream")
        assertEquals(1, connection.openErrorStreamCount, "a 4xx body must be read through the error stream")
        assertTrue(Arrays.equals(payload, body), "the bounded error body must be returned verbatim to the classifier")
        assertEquals(1, connection.lastStream!!.closeCount, "the error body stream must be closed")
        assertEquals(1, connection.disconnectCount, "deterministic disconnect expected after the error body")
    }

    @Test
    fun `refuses a response status below 200 or above 599 as a network failure`() = runBlocking {
        for (status in listOf(0, 100, 199, 600)) {
            val connection = FakeHttpsConnection(responseStatus = status)
            val transport = httpsTransport(FakeConnectionOpener { connection })

            val failure =
                assertThrows(ProviderProtocolFailure::class.java) { runBlocking { transport.execute(microsoftTranslateRequest()) } }

            assertEquals(AdapterFailureCode.NETWORK, failure.code, "status $status")
            assertEquals(0, connection.openInputStreamCount, "no body stream may be opened for status $status")
            assertEquals(0, connection.openErrorStreamCount, "no body stream may be opened for status $status")
            assertNull(connection.lastStream, "no body stream may be acquired for status $status")
            assertEquals(1, connection.disconnectCount, "deterministic disconnect expected for status $status")
        }
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    fun `production opener starts a real platform tls handshake on loopback and never sends plaintext`() {
        val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).apply { soTimeout = 5_000 }
        val handshakeRecord = AtomicReference<ByteArray?>()
        val received = CountDownLatch(1)
        val serverThread = Thread {
            try {
                server.accept().use { socket ->
                    socket.soTimeout = 5_000
                    val observed = readFully(socket.getInputStream(), 5)
                    if (observed.isNotEmpty()) {
                        handshakeRecord.set(observed)
                    }
                }
            } catch (_: Exception) {
                // The client aborts the handshake: an accepted reset or close is expected here.
            } finally {
                received.countDown()
            }
        }
        serverThread.isDaemon = true
        serverThread.start()
        try {
            val connection = PlatformHttpsConnectionOpener.open(URI("https://127.0.0.1:${server.localPort}/probe").toURL())
            connection.connectTimeout = 5_000
            connection.readTimeout = 5_000
            assertThrows(IOException::class.java) { connection.getResponseCode() }
            assertTrue(received.await(20, TimeUnit.SECONDS), "the loopback server must observe the connection attempt")

            val record = handshakeRecord.get()
            assertNotNull(record, "the production opener must send a TLS handshake record, never a plaintext request")
            assertEquals(5, record!!.size, "the full TLS record header must be read")
            assertEquals(0x16, record[0].toInt() and 0xFF, "the first byte must be a TLS handshake record type")
            assertEquals(0x03, record[1].toInt() and 0xFF, "the record must carry a TLS protocol version")
            connection.disconnect()
        } finally {
            server.close()
            serverThread.join(5_000)
        }
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    fun `hard wall clock deadline aborts a stalled platform tls handshake`() {
        StallingTlsPeer().use { peer ->
            val transport = loopbackTransport(peer, readTimeoutMillis = 8_000, overallTimeoutMillis = 600)
            val startedAt = System.nanoTime()
            val failure = assertThrows(ProviderProtocolFailure::class.java) {
                runBlocking { transport.execute(microsoftTranslateRequest()) }
            }
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)

            assertTrue(peer.headerRead.await(5, TimeUnit.SECONDS), "the loopback peer must observe TLS framing before the hard deadline")
            val record = requireNotNull(peer.header.get()) {
                "the loopback peer must record the TLS record header"
            }
            assertEquals(5, record.size, "the full TLS record header must be read")
            val contentType = record[0].toInt() and 0xFF
            assertTrue(
                contentType in 0x14..0x17,
                "the loopback peer must only receive TLS framing; contentType=$contentType",
            )
            assertEquals(0x03, record[1].toInt() and 0xFF, "the record must carry a TLS protocol version")
            assertEquals(
                AdapterFailureCode.TIMEOUT,
                failure.code,
                "an expired hard deadline must classify as timeout, not network",
            )
            assertNull(failure.cause, "a timeout failure must not retain a cause")
            assertTrue(failure.suppressedExceptions.isEmpty(), "a timeout failure must not retain suppressed exceptions")
            assertTrue(elapsedMs < 2_000, "the hard deadline must fire well before the 8s read timeout; elapsedMs=$elapsedMs")
            assertTrue(peer.closed.await(5, TimeUnit.SECONDS), "client cleanup must close the loopback connection")
            assertFalse(
                peer.endReason.get() == "SocketTimeoutException",
                "the client must close the connection instead of leaving the peer to time out",
            )
        }
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    fun `cancelling a stalled platform tls handshake aborts it promptly instead of waiting for the read timeout`() =
        runBlocking {
            StallingTlsPeer().use { peer ->
                val transport = loopbackTransport(peer, readTimeoutMillis = 8_000, overallTimeoutMillis = 8_000)
                var outcome: Throwable? = null
                val job = launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        transport.execute(DeepLRequests.usage(ProviderCredentials.DeepL("synthetic:fx")))
                    } catch (throwable: Throwable) {
                        outcome = throwable
                    }
                }
                assertTrue(peer.headerRead.await(5, TimeUnit.SECONDS), "the peer must observe the TLS handshake")
                val record = requireNotNull(peer.header.get())
                assertEquals(5, record.size, "the full TLS record header must be read")
                assertEquals(0x16, record[0].toInt() and 0xFF, "the first byte must be a TLS handshake record type")
                assertEquals(0x03, record[1].toInt() and 0xFF, "the record must carry a TLS protocol version")
                delay(100)
                val cancelAt = System.nanoTime()
                job.cancel(CancellationException("outer"))
                withTimeout(10_000) { job.join() }
                val elapsedAfterCancelMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - cancelAt)

                val caught = outcome
                assertTrue(caught is CancellationException, "expected sanitized cancellation, got $caught")
                assertEquals("cancelled", (caught as CancellationException).message)
                assertNull(caught.cause, "a sanitized cancellation must not retain a cause")
                assertTrue(caught.suppressedExceptions.isEmpty(), "a sanitized cancellation must not retain suppressed exceptions")
                assertTrue(
                    elapsedAfterCancelMs < 1_500,
                    "cancellation must actively abort the handshake, not wait for the 8s read timeout; elapsedMs=$elapsedAfterCancelMs",
                )
                assertTrue(peer.closed.await(5, TimeUnit.SECONDS), "client cleanup must close the loopback connection")
                assertFalse(
                    peer.endReason.get() == "SocketTimeoutException",
                    "the client must close the connection instead of leaving the peer to time out",
                )
            }
        }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    fun `disconnecting from another thread unblocks a stalled platform tls handshake on this jvm`() {
        StallingTlsPeer().use { peer ->
            val connection = PlatformHttpsConnection(peer.url.openConnection() as HttpsURLConnection)
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.connectTimeout = 5_000
            connection.readTimeout = 8_000
            connection.requestMethod = "GET"
            connection.setRequestProperty("Connection", "close")
            val workerFailure = AtomicReference<Throwable?>()
            val worker = Thread {
                try {
                    connection.getResponseCode()
                } catch (throwable: Throwable) {
                    workerFailure.set(throwable)
                }
            }
            worker.isDaemon = true
            worker.start()
            try {
                assertTrue(peer.headerRead.await(5, TimeUnit.SECONDS), "the peer must observe the TLS handshake")
                val disconnectAt = System.nanoTime()
                connection.disconnect()
                val disconnectMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - disconnectAt)
                worker.join(5_000)
                val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - disconnectAt)

                assertFalse(worker.isAlive, "disconnect must unblock the stalled handshake read")
                assertTrue(workerFailure.get() is IOException, "expected an I/O failure after disconnect, got ${workerFailure.get()}")
                assertTrue(disconnectMs < 1_000, "disconnect() must not block the caller for long; disconnectMs=$disconnectMs")
                assertTrue(elapsedMs < 2_000, "the stalled handshake must end promptly after disconnect; elapsedMs=$elapsedMs")
                assertTrue(peer.closed.await(5, TimeUnit.SECONDS), "the loopback connection must be closed")
            } finally {
                connection.disconnect()
                worker.join(1_000)
            }
        }
    }

    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    fun `blocking phase jvm error propagates un-normalized instead of timing out`() {
        val connection = FakeHttpsConnection(
            onGetResponseCode = { throw AssertionError("simulated jvm error") },
        )
        val transport = httpsTransport(
            FakeConnectionOpener { connection },
            overallTimeoutMillis = 5_000,
        )
        val startedAt = System.nanoTime()
        val caught = assertThrows(AssertionError::class.java) {
            runBlocking { transport.execute(microsoftTranslateRequest()) }
        }
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)

        assertEquals("simulated jvm error", caught.message)
        assertTrue(elapsedMs < 1_500, "blocking-phase Error must surface promptly rather than timing out; elapsedMs=$elapsedMs")
        assertEquals(1, connection.disconnectCount, "execute finally must still disconnect on Error")
    }

    @Test
    fun `plugs into the accepted adapter chain and classifies its transport reply`() = runBlocking {
        val payload = """[{"translations":[{"text":"Good day","to":"en"}]}]""".toByteArray()
        val connection = FakeHttpsConnection(
            responseStatus = 200,
            responseHeaders = mapOf("Content-Type" to "application/json", "Content-Length" to payload.size.toString()),
            responsePayload = payload,
        )
        val transport = httpsTransport(FakeConnectionOpener { connection })
        val adapter = MicrosoftTranslatorAdapter(
            ProviderCredentials.Microsoft(apiKey = "synthetic-ms-key", region = "westeurope"),
            transport,
        )

        val translation = adapter.translate("Hallo")

        assertEquals("Good day", translation.text)
        assertEquals(1, connection.lastStream!!.closeCount, "the adapter chain must close the bounded body")
        assertEquals(1, connection.disconnectCount, "deterministic disconnect expected after a classified reply")
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    @Test
    fun `rejects requests outside the endpoint and header policy`() {
        val request = microsoftTranslateRequest()
        val authority = "api.cognitive.microsofttranslator.com"
        val invalidRequests = mapOf(
            "forbidden header" to request.copy(headers = request.headers + ("Host" to authority)),
            "duplicate header" to request.copy(headers = mapOf("X-Test" to "a", "x-test" to "b")),
            "invalid header name" to request.copy(headers = mapOf("Invalid Header" to "a")),
            "invalid header value" to request.copy(headers = mapOf("X-Test" to "a\r\nb")),
            "non-default port" to request.copy(url = request.url.replace(authority, "$authority:444")),
            "userinfo" to request.copy(url = request.url.replace(authority, "fixture@$authority")),
            "fragment" to request.copy(url = request.url + "#fixture"),
            "method" to request.copy(method = "GET"),
            "missing POST body" to request.copy(body = null),
            "unexpected GET body" to DeepLRequests.usage(ProviderCredentials.DeepL("fixture-key"))
                .copy(body = "{}"),
        )

        for ((reason, invalid) in invalidRequests) {
            val failure = assertThrows(ProviderProtocolFailure::class.java, { VendorEndpointPolicy.validate(invalid) }, reason)
            assertEquals(AdapterFailureCode.INVALID_REQUEST, failure.code, reason)
        }
    }

    private fun httpsTransport(
        opener: HttpsConnectionOpener,
        maxResponseBytes: Int = 256 * 1024,
        overallTimeoutMillis: Long = 30_000L,
        readTimeoutMillis: Int = 2_000,
    ): HttpsProviderTransport = HttpsProviderTransport(
        config = HttpsTransportConfig(
            connectTimeoutMillis = 2_000,
            readTimeoutMillis = readTimeoutMillis,
            overallTimeoutMillis = overallTimeoutMillis,
            chunkSizeBytes = 8 * 1024,
            maxResponseBytes = maxResponseBytes,
        ),
        ioDispatcher = Dispatchers.IO,
        connectionOpener = opener,
        nanoTimeSource = { System.nanoTime() },
    )

    /**
     * Controlled test seam: the validated fixed vendor request still passes [VendorEndpointPolicy],
     * but the opener redirects the platform [HttpsURLConnection] to the local loopback peer. No
     * trust manager, hostname verifier, proxy, or protocol override is installed.
     */
    private fun loopbackTransport(
        peer: StallingTlsPeer,
        readTimeoutMillis: Int,
        overallTimeoutMillis: Long,
    ): HttpsProviderTransport = HttpsProviderTransport(
        config = HttpsTransportConfig(
            connectTimeoutMillis = 5_000,
            readTimeoutMillis = readTimeoutMillis,
            overallTimeoutMillis = overallTimeoutMillis,
            chunkSizeBytes = 8 * 1024,
            maxResponseBytes = 256 * 1024,
        ),
        ioDispatcher = Dispatchers.IO,
        connectionOpener = HttpsConnectionOpener { PlatformHttpsConnectionOpener.open(peer.url) },
        nanoTimeSource = System::nanoTime,
    )

    private suspend fun readAll(response: ProviderTransportResponse): ByteArray {
        val out = ByteArrayOutputStream()
        while (true) {
            val chunk = response.body.readChunk() ?: break
            if (chunk.isNotEmpty()) {
                out.write(chunk)
            }
        }
        response.body.close()
        return out.toByteArray()
    }

    /**
     * Waits for the transport's offloaded abort cleanup.
     *
     * Abort-triggered close/disconnect runs on the transport's bounded cleanup dispatcher, so unlike
     * normal completion it is not complete the moment the caller observes the failure.
     */
    private suspend fun awaitDisconnect(connection: FakeHttpsConnection) {
        withTimeout(10_000) {
            while (connection.disconnectCount == 0) {
                delay(5)
            }
            // A short settle window catches an accidental second close/disconnect.
            delay(50)
        }
    }

    private fun microsoftTranslateRequest(): ProviderRequest =
        MicrosoftRequests.translate(
            ProviderCredentials.Microsoft(apiKey = "synthetic-ms-key", region = "westeurope"),
            "Hallo",
        )

    private fun disallowedMicrosoftRequest(): ProviderRequest =
        ProviderRequest(
            url = "https://api.cognitive.microsofttranslator.com/v1/translate?api-version=3.0&from=de&to=en&textType=plain",
            method = "POST",
            headers = mapOf("content-type" to "application/json"),
            body = "{}",
        )

    private fun httpMicrosoftRequest(): ProviderRequest =
        ProviderRequest(
            url = "http://api.cognitive.microsofttranslator.com/translate?api-version=3.0&from=de&to=en&textType=plain",
            method = "POST",
            headers = mapOf("content-type" to "application/json"),
            body = "{}",
        )

    // ------------------------------------------------------------------
    // Fakes
    // ------------------------------------------------------------------

    /**
     * Local plain-socket TLS peer: accepts one connection, reads the full 5-byte TLS record header,
     * then never answers. It bounds accept/read with socket timeouts and records why it ended so
     * tests can distinguish client cleanup from a peer-side timeout.
     */
    private class StallingTlsPeer : AutoCloseable {
        private val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).apply { soTimeout = 5_000 }
        val headerRead = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val header = AtomicReference<ByteArray?>()
        val endReason = AtomicReference("none")
        private val serverThread = Thread {
            try {
                server.accept().use { socket ->
                    socket.soTimeout = 5_000
                    val record = readFully(socket.getInputStream(), 5)
                    if (record.isNotEmpty()) {
                        header.set(record)
                        headerRead.countDown()
                    }
                    try {
                        while (socket.getInputStream().read() >= 0) {
                            // Discard everything after the TLS record header; never answer.
                        }
                        endReason.set("eof")
                    } catch (failure: Throwable) {
                        endReason.set(failure::class.simpleName ?: "failure")
                    }
                }
            } catch (failure: Throwable) {
                endReason.set(failure::class.simpleName ?: "failure")
            } finally {
                headerRead.countDown()
                closed.countDown()
            }
        }.apply {
            isDaemon = true
            start()
        }

        val url: URL get() = URI("https://127.0.0.1:${server.localPort}/probe").toURL()

        override fun close() {
            server.close()
            serverThread.join(5_000)
        }
    }

    private class FakeHttpsConnection(
        private val responseStatus: Int = 200,
        private val responseHeaders: Map<String, String> = emptyMap(),
        private val responsePayload: ByteArray = ByteArray(0),
        private val stalled: Boolean = false,
        private val bodyStream: InputStream? = null,
        private val disconnectStarted: CountDownLatch? = null,
        private val disconnectRelease: CountDownLatch? = null,
        private val onGetResponseCode: (() -> Unit)? = null,
    ) : HttpsConnection {
        var instanceFollowRedirectsSetCount: Int = 0
            private set
        override var instanceFollowRedirects: Boolean = true
            set(value) {
                field = value
                instanceFollowRedirectsSetCount += 1
            }

        var useCachesSetCount: Int = 0
            private set
        override var useCaches: Boolean = true
            set(value) {
                field = value
                useCachesSetCount += 1
            }

        var connectTimeoutSetCount: Int = 0
            private set
        override var connectTimeout: Int = -1
            set(value) {
                field = value
                connectTimeoutSetCount += 1
            }

        var readTimeoutSetCount: Int = 0
            private set
        override var readTimeout: Int = -1
            set(value) {
                field = value
                readTimeoutSetCount += 1
            }

        var requestMethodSetCount: Int = 0
            private set
        override var requestMethod: String = "PATCH"
            set(value) {
                field = value
                requestMethodSetCount += 1
            }

        var doInputSetCount: Int = 0
            private set
        override var doInput: Boolean = false
            set(value) {
                field = value
                doInputSetCount += 1
            }

        var doOutputSetCount: Int = 0
            private set
        override var doOutput: Boolean = true
            set(value) {
                field = value
                doOutputSetCount += 1
            }

        val setRequestPropertyCalls = mutableListOf<Pair<String, String>>()
        val fixedLengthStreamingModeCalls = mutableListOf<Int>()
        val writtenBytes = ByteArrayOutputStream()

        @Volatile
        var disconnectCount: Int = 0

        @Volatile
        var openInputStreamCount: Int = 0
            private set

        @Volatile
        var openErrorStreamCount: Int = 0
            private set

        @Volatile
        var lastStream: ScriptedInputStream? = null

        override fun setFixedLengthStreamingMode(contentLength: Int) {
            fixedLengthStreamingModeCalls += contentLength
        }

        override fun setRequestProperty(key: String, value: String) {
            setRequestPropertyCalls += key to value
        }

        override fun openOutputStream(): OutputStream = object : OutputStream() {
            override fun write(b: Int) {
                writtenBytes.write(b)
            }

            override fun write(b: ByteArray, off: Int, len: Int) {
                writtenBytes.write(b, off, len)
            }

            override fun flush() {
                // no-op
            }
        }

        override fun getResponseCode(): Int {
            onGetResponseCode?.invoke()
            return responseStatus
        }

        override fun getHeaderFields(): Map<String?, List<String>> {
            val result = LinkedHashMap<String?, List<String>>()
            for ((key, value) in responseHeaders) {
                // Preserve the caller's original casing so tests can prove case-insensitive
                // transport handling instead of relying on the fake lowercasing first.
                result[key] = listOf(value)
            }
            return result
        }

        override fun openInputStream(): InputStream {
            openInputStreamCount += 1
            val custom = bodyStream
            if (custom != null) {
                return custom
            }
            val stream = ScriptedInputStream(responsePayload, stalled)
            lastStream = stream
            return stream
        }

        override fun openErrorStream(): InputStream? {
            openErrorStreamCount += 1
            val custom = bodyStream
            if (custom != null) {
                return custom
            }
            val stream = ScriptedInputStream(responsePayload, stalled)
            lastStream = stream
            return stream
        }

        override fun disconnect() {
            disconnectCount += 1
            disconnectStarted?.countDown()
            disconnectRelease?.await(10, TimeUnit.SECONDS)
        }
    }

    private class FakeConnectionOpener(
        private val responder: (URL) -> FakeHttpsConnection,
    ) : HttpsConnectionOpener {
        val openedUrls = mutableListOf<URL>()
        var openCount: Int = 0
        var lastConnection: FakeHttpsConnection? = null

        override fun open(url: URL): HttpsConnection {
            openCount += 1
            openedUrls += url
            val connection = responder(url)
            lastConnection = connection
            return connection
        }
    }

    private class FailingConnectionOpener : HttpsConnectionOpener {
        var openCount: Int = 0

        override fun open(url: URL): HttpsConnection {
            openCount += 1
            throw IOException("raw transport detail CANARY-selection-and-key")
        }
    }

    private class ScriptedInputStream(
        private val payload: ByteArray,
        private val stalled: Boolean,
    ) : InputStream() {
        private var position: Int = 0

        @Volatile
        private var closed: Boolean = false

        @Volatile
        var closeCount: Int = 0
            private set

        @Volatile
        var readCount: Int = 0
            private set

        override fun read(): Int {
            val buffer = ByteArray(1)
            val count = read(buffer, 0, 1)
            return if (count < 0) -1 else buffer[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            readCount += 1
            while (position >= payload.size) {
                if (!stalled) {
                    return -1
                }
                if (closed) {
                    // Abort cleanup closes the stream from another thread; a stalled read must then
                    // end instead of spinning, exactly like a socket read released by disconnect().
                    return -1
                }
                Thread.sleep(5)
            }
            if (closed) {
                return -1
            }
            val count = minOf(len, payload.size - position)
            java.lang.System.arraycopy(payload, position, b, off, count)
            position += count
            return count
        }

        override fun close() {
            closeCount += 1
            closed = true
        }
    }

    /**
     * Fake stream that keeps every single read short by delivering one byte per interval, so a
     * socket-style read timeout could never fire and only the hard wall-clock deadline can end it.
     */
    private class SlowDripInputStream(
        private val intervalMillis: Long = 50L,
    ) : InputStream() {
        @Volatile
        private var closed: Boolean = false

        @Volatile
        var closeCount: Int = 0
            private set

        override fun read(): Int {
            val buffer = ByteArray(1)
            val count = read(buffer, 0, 1)
            return if (count < 0) -1 else buffer[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (closed) return -1
            Thread.sleep(intervalMillis)
            if (closed || len <= 0) return -1
            b[off] = 'x'.code.toByte()
            return 1
        }

        override fun close() {
            closeCount += 1
            closed = true
        }
    }
}

/** Reads up to [size] bytes, returning the bytes actually read (bounded by the stream's timeout). */
private fun readFully(input: InputStream, size: Int): ByteArray {
    val buffer = ByteArray(size)
    var read = 0
    while (read < size) {
        val count = input.read(buffer, read, size - read)
        if (count < 0) break
        read += count
    }
    return buffer.copyOf(read)
}
