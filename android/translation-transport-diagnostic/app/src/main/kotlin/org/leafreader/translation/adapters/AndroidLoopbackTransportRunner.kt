package org.leafreader.translation.adapters

import android.content.Context
import android.os.Build
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManagerFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/**
 * Disposable A15 Android runtime diagnostic for [HttpsProviderTransport].
 *
 * Runs only against in-process 127.0.0.1 loopback servers. Never contacts real vendors,
 * never logs/persists secrets or payloads, and never installs a permissive HostnameVerifier.
 */
class AndroidLoopbackTransportRunner(
    private val appContext: Context,
) {
    data class CheckLine(
        val name: String,
        val passed: Boolean,
        val detail: String,
        val elapsedMs: Long,
    )

    data class RunReport(
        val apiLevel: Int,
        val checks: List<CheckLine>,
    ) {
        val passedCount: Int get() = checks.count { it.passed }
        val totalCount: Int get() = checks.size
        val allPassed: Boolean get() = checks.isNotEmpty() && passedCount == totalCount

        fun summaryLine(): String {
            val status = if (allPassed) "PASS" else "FAIL"
            return "STATUS: $status ($passedCount/$totalCount, API $apiLevel)"
        }

        fun formattedBody(): String {
            if (checks.isEmpty()) return "No checks executed."
            return checks.mapIndexed { index, check ->
                val label = if (check.passed) "PASS" else "FAIL"
                "${index + 1}. [$label] ${check.name} (${check.elapsedMs} ms) - ${check.detail}"
            }.joinToString("\n")
        }
    }

    fun runAll(): RunReport {
        val checks = mutableListOf<CheckLine>()
        checks += runCheck("android_huc_runtime_200_ok") { checkRuntime200Ok() }
        checks += runCheck("tls_handshake_stall_hard_deadline") { checkTlsHandshakeStallHardDeadline() }
        checks += runCheck("response_header_stall_coroutine_cancel") { checkResponseHeaderStallCoroutineCancel() }
        checks += runCheck("response_body_stall_hard_deadline") { checkResponseBodyStallHardDeadline() }
        checks += runCheck("redirect_302_refused_without_follow") { checkRedirect302RefusedWithoutFollow() }
        checks += runCheck("oversized_response_rejected_bounded") { checkOversizedResponseRejectedBounded() }
        checks += runCheck("untrusted_self_signed_cert_rejected") { checkUntrustedSelfSignedCertRejected() }
        checks += runCheck("wrong_hostname_cert_rejected") { checkWrongHostnameCertRejected() }
        return RunReport(apiLevel = Build.VERSION.SDK_INT, checks = checks)
    }

    private fun runCheck(name: String, block: () -> String): CheckLine {
        val started = System.nanoTime()
        return try {
            val detail = block()
            val elapsedMs = elapsedMsSince(started)
            CheckLine(name = name, passed = true, detail = detail, elapsedMs = elapsedMs)
        } catch (t: Throwable) {
            val elapsedMs = elapsedMsSince(started)
            val msg = sanitizeMessage(t)
            CheckLine(name = name, passed = false, detail = "error=$msg", elapsedMs = elapsedMs)
        }
    }

    private fun elapsedMsSince(startedNanos: Long): Long =
        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos)

    private fun sanitizeMessage(t: Throwable): String {
        val name = t::class.java.simpleName.ifBlank { "Throwable" }
        // Keep detail bounded and never include payloads/URLs/credentials.
        return name.take(80)
    }

    // ---- Check 1 ----
    private fun checkRuntime200Ok(): String {
        val expectedBody = "{\"translations\":[{\"detected_source_language\":\"DE\",\"text\":\"Hello\"}]}"
        val server = LoopbackTlsServer(
            appContext = appContext,
            keystoreRawName = "loopback_valid",
            keystorePassword = KEYSTORE_PASSWORD,
            handler = { exchange ->
                val request = exchange.readRequest()
                val bodyBytes = expectedBody.toByteArray(StandardCharsets.UTF_8)
                val response = buildString {
                    append("HTTP/1.1 200 OK\r\n")
                    append("Content-Type: application/json\r\n")
                    append("Content-Length: ${bodyBytes.size}\r\n")
                    append("Connection: close\r\n")
                    append("\r\n")
                }.toByteArray(StandardCharsets.UTF_8) + bodyBytes
                exchange.writeRaw(response)
            },
        )
        server.use {
            val capturedConnectionClass = AtomicReference("unknown")
            val opener = LoopbackConnectionOpener(
                port = it.port(),
                sslSocketFactory = it.clientSocketFactoryTrustingServerCert(),
                onConnection = { conn -> capturedConnectionClass.set(conn.javaClass.name) },
            )
            val transport = HttpsProviderTransport(
                config = HttpsTransportConfig(
                    connectTimeoutMillis = 5_000,
                    readTimeoutMillis = 5_000,
                    overallTimeoutMillis = 10_000,
                    maxResponseBytes = 64 * 1024,
                ),
                ioDispatcher = Dispatchers.IO,
                connectionOpener = opener,
                nanoTimeSource = System::nanoTime,
            )
            val request = ProviderRequest(
                url = "https://api-free.deepl.com/v2/translate",
                method = "POST",
                headers = linkedMapOf(
                    "Content-Type" to "application/json",
                    "Authorization" to "DeepL-Auth-Key test-key",
                ),
                body = "{\"text\":[\"Hallo\"]}",
                redirectPolicy = RedirectPolicy.DENY,
            )
            val reply = runBlocking {
                val response = transport.execute(request)
                response.body.use { body ->
                    val bytes = readAllBounded(body, 64 * 1024)
                    val text = bytes.toString(StandardCharsets.UTF_8)
                    ProviderReply(status = response.status, body = text)
                }
            }
            val seen = it.singleRequest()
            require(reply.status == 200) { "status=${reply.status}" }
            require(reply.body == expectedBody) { "body_mismatch" }
            require(it.requestCount() == 1) { "requestCount=${it.requestCount()}" }
            require(seen.method == "POST") { "method=${seen.method}" }
            require(seen.path == "/v2/translate") { "path=${seen.path}" }
            val connHeader = (seen.connectionHeader ?: "").lowercase()
            require(connHeader == "close") { "connection=$connHeader" }
            val cls = capturedConnectionClass.get()
            require(cls.contains("HttpsURLConnection")) { "connClass=$cls" }
            return "status=200 body=exact requestCount=1 connection=close huc=$cls"
        }
    }

    // ---- Check 2 ----
    private fun checkTlsHandshakeStallHardDeadline(): String {
        // Raw TCP server accepts and never completes TLS handshake.
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val accepted = AtomicReference<Socket?>()
            val acceptThread = Thread({
                try {
                    accepted.set(server.accept())
                } catch (_: Exception) {
                    // server closed
                }
            }, "diag-stall-accept").apply { isDaemon = true }
            acceptThread.start()
            try {
                val opener = LoopbackConnectionOpener(
                    port = server.localPort,
                    sslSocketFactory = clientSocketFactoryTrustingRawResource("loopback_valid"),
                    onConnection = null,
                )
                val transport = HttpsProviderTransport(
                    config = HttpsTransportConfig(
                        connectTimeoutMillis = 5_000,
                        readTimeoutMillis = 5_000,
                        overallTimeoutMillis = 300,
                        maxResponseBytes = 64 * 1024,
                    ),
                    ioDispatcher = Dispatchers.IO,
                    connectionOpener = opener,
                    nanoTimeSource = System::nanoTime,
                )
                val request = deeplTranslateRequest()
                val started = System.nanoTime()
                val failure = runBlocking {
                    runCatching { transport.execute(request) }.exceptionOrNull()
                }
                val elapsedMs = elapsedMsSince(started)
                val code = (failure as? ProviderProtocolFailure)?.code
                require(code == AdapterFailureCode.TIMEOUT) { "code=${code?.wireId ?: failure?.javaClass?.simpleName}" }
                require(elapsedMs < 2_000) { "elapsedMs=$elapsedMs" }
                return "code=TIMEOUT elapsedMs=$elapsedMs"
            } finally {
                try { accepted.get()?.close() } catch (_: Exception) {}
                try { acceptThread.join(1_000) } catch (_: Exception) {}
            }
        }
    }

    // ---- Check 3 ----
    private fun checkResponseHeaderStallCoroutineCancel(): String {
        val requestReadLatch = CountDownLatch(1)
        val releaseLatch = CountDownLatch(1)
        val server = LoopbackTlsServer(
            appContext = appContext,
            keystoreRawName = "loopback_valid",
            keystorePassword = KEYSTORE_PASSWORD,
            handler = { exchange ->
                exchange.readRequest()
                requestReadLatch.countDown()
                // Stall before sending status line until released by test cleanup.
                releaseLatch.await(10, TimeUnit.SECONDS)
            },
        )
        server.use {
            val opener = LoopbackConnectionOpener(
                port = it.port(),
                sslSocketFactory = it.clientSocketFactoryTrustingServerCert(),
                onConnection = null,
            )
            val transport = HttpsProviderTransport(
                config = HttpsTransportConfig(
                    connectTimeoutMillis = 5_000,
                    readTimeoutMillis = 30_000,
                    overallTimeoutMillis = 30_000,
                    maxResponseBytes = 64 * 1024,
                ),
                ioDispatcher = Dispatchers.IO,
                connectionOpener = opener,
                nanoTimeSource = System::nanoTime,
            )
            val request = deeplTranslateRequest()
            val childFailure = AtomicReference<Throwable?>(null)
            var cancelElapsedMs = -1L
            try {
                runBlocking {
                    val job = launch(Dispatchers.IO) {
                        try {
                            transport.execute(request)
                        } catch (t: Throwable) {
                            childFailure.set(t)
                            throw t
                        }
                    }
                    // Wait until server has fully read the request (TLS done, request sent).
                    val sawRequest = requestReadLatch.await(5, TimeUnit.SECONDS)
                    require(sawRequest) { "request_not_observed" }
                    val cancelStarted = System.nanoTime()
                    job.cancelAndJoin()
                    cancelElapsedMs = elapsedMsSince(cancelStarted)
                }
            } finally {
                releaseLatch.countDown()
            }
            val failure = childFailure.get()
            require(failure is CancellationException) { "not_cancelled=${failure?.javaClass?.simpleName}" }
            require(cancelElapsedMs < 2_000) { "elapsedMs=$cancelElapsedMs" }
            return "cancelled=CancellationException elapsedMs=$cancelElapsedMs"
        }
    }

    // ---- Check 4 ----
    private fun checkResponseBodyStallHardDeadline(): String {
        val releaseLatch = CountDownLatch(1)
        val server = LoopbackTlsServer(
            appContext = appContext,
            keystoreRawName = "loopback_valid",
            keystorePassword = KEYSTORE_PASSWORD,
            handler = { exchange ->
                exchange.readRequest()
                val partial = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: 100\r\nConnection: close\r\n\r\n{\"partial\":"
                exchange.writeRaw(partial.toByteArray(StandardCharsets.UTF_8))
                exchange.flush()
                // Stall mid-body.
                releaseLatch.await(10, TimeUnit.SECONDS)
            },
        )
        server.use {
            val opener = LoopbackConnectionOpener(
                port = it.port(),
                sslSocketFactory = it.clientSocketFactoryTrustingServerCert(),
                onConnection = null,
            )
            val transport = HttpsProviderTransport(
                config = HttpsTransportConfig(
                    connectTimeoutMillis = 5_000,
                    readTimeoutMillis = 5_000,
                    overallTimeoutMillis = 300,
                    maxResponseBytes = 64 * 1024,
                ),
                ioDispatcher = Dispatchers.IO,
                connectionOpener = opener,
                nanoTimeSource = System::nanoTime,
            )
            val request = deeplTranslateRequest()
            val started = System.nanoTime()
            val failure = runBlocking {
                runCatching {
                    val response = transport.execute(request)
                    response.body.use { body ->
                        readAllBounded(body, 64 * 1024)
                    }
                }.exceptionOrNull()
            }
            val elapsedMs = elapsedMsSince(started)
            releaseLatch.countDown()
            val code = (failure as? ProviderProtocolFailure)?.code
            require(code == AdapterFailureCode.TIMEOUT) { "code=${code?.wireId ?: failure?.javaClass?.simpleName}" }
            require(elapsedMs < 2_000) { "elapsedMs=$elapsedMs" }
            return "code=TIMEOUT elapsedMs=$elapsedMs"
        }
    }

    // ---- Check 5 ----
    private fun checkRedirect302RefusedWithoutFollow(): String {
        val server = LoopbackTlsServer(
            appContext = appContext,
            keystoreRawName = "loopback_valid",
            keystorePassword = KEYSTORE_PASSWORD,
            handler = { exchange ->
                val req = exchange.readRequest()
                val body = "redirect"
                val location = "https://127.0.0.1:${exchange.serverPort}/followed"
                val response = buildString {
                    append("HTTP/1.1 302 Found\r\n")
                    append("Location: $location\r\n")
                    append("Content-Length: ${body.length}\r\n")
                    append("Connection: close\r\n")
                    append("\r\n")
                    append(body)
                }.toByteArray(StandardCharsets.UTF_8)
                exchange.writeRaw(response)
            },
        )
        server.use {
            val opener = LoopbackConnectionOpener(
                port = it.port(),
                sslSocketFactory = it.clientSocketFactoryTrustingServerCert(),
                onConnection = null,
            )
            val transport = HttpsProviderTransport(
                config = HttpsTransportConfig(
                    connectTimeoutMillis = 5_000,
                    readTimeoutMillis = 5_000,
                    overallTimeoutMillis = 10_000,
                    maxResponseBytes = 64 * 1024,
                ),
                ioDispatcher = Dispatchers.IO,
                connectionOpener = opener,
                nanoTimeSource = System::nanoTime,
            )
            val request = deeplTranslateRequest()
            val failure = runBlocking {
                runCatching { transport.execute(request) }.exceptionOrNull()
            }
            // Give server a moment to record if a follow happened (it must not).
            Thread.sleep(200)
            val code = (failure as? ProviderProtocolFailure)?.code
            require(code == AdapterFailureCode.NETWORK) { "code=${code?.wireId ?: failure?.javaClass?.simpleName}" }
            require(it.requestCount() == 1) { "requestCount=${it.requestCount()}" }
            val seen = it.singleRequest()
            require(seen.path == "/v2/translate") { "path=${seen.path}" }
            return "code=NETWORK(redirect_blocked) requestCount=1"
        }
    }

    // ---- Check 6 ----
    private fun checkOversizedResponseRejectedBounded(): String {
        val server = LoopbackTlsServer(
            appContext = appContext,
            keystoreRawName = "loopback_valid",
            keystorePassword = KEYSTORE_PASSWORD,
            handler = { exchange ->
                exchange.readRequest()
                val bigBody = ByteArray(4096) { 'A'.code.toByte() }
                val header = buildString {
                    append("HTTP/1.1 200 OK\r\n")
                    append("Content-Type: application/json\r\n")
                    append("Content-Length: ${bigBody.size}\r\n")
                    append("Connection: close\r\n")
                    append("\r\n")
                }.toByteArray(StandardCharsets.UTF_8)
                exchange.writeRaw(header)
                exchange.writeRaw(bigBody)
            },
        )
        server.use {
            val opener = LoopbackConnectionOpener(
                port = it.port(),
                sslSocketFactory = it.clientSocketFactoryTrustingServerCert(),
                onConnection = null,
            )
            val transport = HttpsProviderTransport(
                config = HttpsTransportConfig(
                    connectTimeoutMillis = 5_000,
                    readTimeoutMillis = 5_000,
                    overallTimeoutMillis = 10_000,
                    maxResponseBytes = 256,
                ),
                ioDispatcher = Dispatchers.IO,
                connectionOpener = opener,
                nanoTimeSource = System::nanoTime,
            )
            val request = deeplTranslateRequest()
            val failure = runBlocking {
                runCatching {
                    val response = transport.execute(request)
                    response.body.use { body ->
                        readAllBounded(body, 1024 * 1024)
                    }
                }.exceptionOrNull()
            }
            val code = (failure as? ProviderProtocolFailure)?.code
            require(code == AdapterFailureCode.INVALID_OUTPUT) { "code=${code?.wireId ?: failure?.javaClass?.simpleName}" }
            return "code=INVALID_OUTPUT maxResponseBytes=256 body=4096"
        }
    }

    // ---- Check 7 ----
    private fun checkUntrustedSelfSignedCertRejected(): String {
        val server = LoopbackTlsServer(
            appContext = appContext,
            keystoreRawName = "loopback_valid",
            keystorePassword = KEYSTORE_PASSWORD,
            handler = { exchange ->
                // If handshake somehow completes, respond; but we expect it not to.
                exchange.readRequest()
                val body = "{}".toByteArray(StandardCharsets.UTF_8)
                val response = ("HTTP/1.1 200 OK\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n").toByteArray(StandardCharsets.UTF_8) + body
                exchange.writeRaw(response)
            },
        )
        server.use {
            // Use Android's unmodified default SSLSocketFactory (no custom TrustManager).
            val opener = LoopbackConnectionOpener(
                port = it.port(),
                sslSocketFactory = null,
                onConnection = null,
            )
            val transport = HttpsProviderTransport(
                config = HttpsTransportConfig(
                    connectTimeoutMillis = 5_000,
                    readTimeoutMillis = 5_000,
                    overallTimeoutMillis = 10_000,
                    maxResponseBytes = 64 * 1024,
                ),
                ioDispatcher = Dispatchers.IO,
                connectionOpener = opener,
                nanoTimeSource = System::nanoTime,
            )
            val request = deeplTranslateRequest()
            val failure = runBlocking {
                runCatching { transport.execute(request) }.exceptionOrNull()
            }
            val code = (failure as? ProviderProtocolFailure)?.code
            require(code == AdapterFailureCode.NETWORK) { "code=${code?.wireId ?: failure?.javaClass?.simpleName}" }
            return "code=NETWORK trust=default_untrusted_self_signed"
        }
    }

    // ---- Check 8 ----
    private fun checkWrongHostnameCertRejected(): String {
        val server = LoopbackTlsServer(
            appContext = appContext,
            keystoreRawName = "loopback_wrong_host",
            keystorePassword = KEYSTORE_PASSWORD,
            handler = { exchange ->
                exchange.readRequest()
                val body = "{}".toByteArray(StandardCharsets.UTF_8)
                val response = ("HTTP/1.1 200 OK\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n").toByteArray(StandardCharsets.UTF_8) + body
                exchange.writeRaw(response)
            },
        )
        server.use {
            // Trust this server cert CA ONLY, but keep Android's unmodified default HostnameVerifier.
            val opener = LoopbackConnectionOpener(
                port = it.port(),
                sslSocketFactory = it.clientSocketFactoryTrustingServerCert(),
                onConnection = null,
            )
            val transport = HttpsProviderTransport(
                config = HttpsTransportConfig(
                    connectTimeoutMillis = 5_000,
                    readTimeoutMillis = 5_000,
                    overallTimeoutMillis = 10_000,
                    maxResponseBytes = 64 * 1024,
                ),
                ioDispatcher = Dispatchers.IO,
                connectionOpener = opener,
                nanoTimeSource = System::nanoTime,
            )
            val request = deeplTranslateRequest()
            val failure = runBlocking {
                runCatching { transport.execute(request) }.exceptionOrNull()
            }
            val code = (failure as? ProviderProtocolFailure)?.code
            require(code == AdapterFailureCode.NETWORK) { "code=${code?.wireId ?: failure?.javaClass?.simpleName}" }
            return "code=NETWORK hostnameVerifier=default_unmodified certCN=wrong.invalid"
        }
    }

    private fun deeplTranslateRequest(): ProviderRequest = ProviderRequest(
        url = "https://api-free.deepl.com/v2/translate",
        method = "POST",
        headers = linkedMapOf(
            "Content-Type" to "application/json",
            "Authorization" to "DeepL-Auth-Key test-key",
        ),
        body = "{\"text\":[\"Hallo\"],\"source_lang\":\"DE\",\"target_lang\":\"EN\"}",
        redirectPolicy = RedirectPolicy.DENY,
    )

    private fun clientSocketFactoryTrustingRawResource(rawName: String): SSLSocketFactory {
        val ks = loadKeyStore(rawName, KEYSTORE_PASSWORD)
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        tmf.init(ks)
        val ctx = SSLContext.getInstance("TLS")
        ctx.init(null, tmf.trustManagers, null)
        return ctx.socketFactory
    }

    private fun loadKeyStore(rawName: String, password: String): KeyStore {
        val resId = appContext.resources.getIdentifier(rawName, "raw", appContext.packageName)
        require(resId != 0) { "missing_raw_resource=$rawName" }
        appContext.resources.openRawResource(resId).use { input ->
            val ks = KeyStore.getInstance("PKCS12")
            ks.load(input, password.toCharArray())
            return ks
        }
    }

    private suspend fun readAllBounded(body: ProviderResponseBody, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream()
        var total = 0
        while (true) {
            val chunk = body.readChunk() ?: break
            total += chunk.size
            if (total > maxBytes) {
                throw IllegalStateException("test_body_too_large")
            }
            out.write(chunk)
        }
        return out.toByteArray()
    }

    private companion object {
        private const val KEYSTORE_PASSWORD = "leaf-diag-loopback"
    }
}

private data class CapturedRequest(
    val method: String,
    val path: String,
    val connectionHeader: String?,
)

private class ParsedHttpRequest(
    val method: String,
    val path: String,
    val headers: Map<String, String>,
    val body: ByteArray,
) {
    fun header(name: String): String? = headers[name.lowercase()]
}

/**
 * Test-only opener that verifies VendorEndpointPolicy first, then redirects only to
 * https://127.0.0.1:<port><file>. Never installs a permissive HostnameVerifier.
 */
internal class LoopbackConnectionOpener(
    private val port: Int,
    private val sslSocketFactory: SSLSocketFactory?,
    private val onConnection: ((HttpsURLConnection) -> Unit)? = null,
) : HttpsConnectionOpener {
    override fun open(url: URL): HttpsConnection {
        validateVendorUrl(url)
        val file = url.file.ifEmpty { "/" }
        val target = URL("https://127.0.0.1:$port$file")
        val raw = target.openConnection()
        val https = raw as? HttpsURLConnection
            ?: throw ProviderProtocolFailure(AdapterFailureCode.NETWORK)
        // Never install a permissive HostnameVerifier. Android default remains active.
        if (sslSocketFactory != null) {
            https.sslSocketFactory = sslSocketFactory
        }
        onConnection?.invoke(https)
        return PlatformHttpsConnection(https)
    }

    private fun validateVendorUrl(url: URL) {
        val s = url.toString()
        val isUsage = s.startsWith("https://api-free.deepl.com/v2/usage") ||
            s.startsWith("https://api.deepl.com/v2/usage")
        val req = ProviderRequest(
            url = s,
            method = if (isUsage) "GET" else "POST",
            headers = emptyMap(),
            body = if (isUsage) null else "{}",
            redirectPolicy = RedirectPolicy.DENY,
        )
        // Defense in depth: verify fixed vendor endpoint policy before any connection.
        VendorEndpointPolicy.validate(req)
    }
}

private class LoopbackTlsServer(
    private val appContext: Context,
    keystoreRawName: String,
    keystorePassword: String,
    private val handler: (Exchange) -> Unit,
) : AutoCloseable {
    private val serverSocket: SSLServerSocket
    private val executor = Executors.newCachedThreadPool { r ->
        Thread(r, "diag-loopback-server").apply { isDaemon = true }
    }
    private val requestCount = AtomicInteger(0)
    private val captured = java.util.Collections.synchronizedList(mutableListOf<CapturedRequest>())
    @Volatile private var closed = false

    init {
        val ks = loadKeyStore(appContext, keystoreRawName, keystorePassword)
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(ks, keystorePassword.toCharArray())
        val ctx = SSLContext.getInstance("TLS")
        ctx.init(kmf.keyManagers, null, null)
        serverSocket = ctx.serverSocketFactory.createServerSocket(
            0, 50, InetAddress.getByName("127.0.0.1")
        ) as SSLServerSocket
        serverSocket.needClientAuth = false
        executor.execute { acceptLoop() }
    }

    fun port(): Int = serverSocket.localPort

    fun requestCount(): Int = requestCount.get()

    fun singleRequest(): CapturedRequest {
        val snapshot = synchronized(captured) { captured.toList() }
        require(snapshot.size == 1) { "captured=${snapshot.size}" }
        return snapshot[0]
    }

    fun clientSocketFactoryTrustingServerCert(): SSLSocketFactory {
        // Trust only this server's cert (from its keystore) for the client side.
        val ks = serverKeyStoreCopy()
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        tmf.init(ks)
        val ctx = SSLContext.getInstance("TLS")
        ctx.init(null, tmf.trustManagers, null)
        return ctx.socketFactory
    }

    private val keystoreRawNameCopy: String = keystoreRawName
    private val keystorePasswordCopy: String = keystorePassword

    private fun serverKeyStoreCopy(): KeyStore = loadKeyStore(appContext, keystoreRawNameCopy, keystorePasswordCopy)

    private fun acceptLoop() {
        while (!closed) {
            val socket = try {
                serverSocket.accept()
            } catch (_: Exception) {
                if (closed) break else continue
            }
            executor.execute { handleSocket(socket) }
        }
    }

    private fun handleSocket(socket: Socket) {
        socket.use { s ->
            try {
                s.soTimeout = 10_000
                val exchange = Exchange(s, serverSocket.localPort) { req ->
                    // Record request before handler writes response bytes (happens-before over TCP).
                    requestCount.incrementAndGet()
                    captured.add(
                        CapturedRequest(
                            method = req.method,
                            path = req.path,
                            connectionHeader = req.header("connection"),
                        )
                    )
                }
                handler(exchange)
            } catch (_: Exception) {
                // Server-side test fixture errors are ignored; assertions happen on client side.
            }
        }
    }

    override fun close() {
        closed = true
        try { serverSocket.close() } catch (_: Exception) {}
        executor.shutdownNow()
        try { executor.awaitTermination(2, TimeUnit.SECONDS) } catch (_: Exception) {}
    }

    class Exchange(
        private val socket: Socket,
        val serverPort: Int,
        private val onRequestRead: (ParsedHttpRequest) -> Unit,
    ) {
        private val input: InputStream = BufferedInputStream(socket.getInputStream())
        private val output: OutputStream = BufferedOutputStream(socket.getOutputStream())
        @Volatile private var requestRead = false

        fun readRequest(): ParsedHttpRequest {
            if (requestRead) throw IllegalStateException("already_read")
            requestRead = true
            val headerBytes = readHeaders()
            val headerText = headerBytes.toString(StandardCharsets.ISO_8859_1)
            val lines = headerText.split("\r\n")
            val requestLine = lines.firstOrNull() ?: ""
            val parts = requestLine.split(" ")
            val method = parts.getOrNull(0) ?: ""
            val path = parts.getOrNull(1) ?: ""
            val headers = linkedMapOf<String, String>()
            for (i in 1 until lines.size) {
                val line = lines[i]
                if (line.isEmpty()) break
                val idx = line.indexOf(':')
                if (idx > 0) {
                    val name = line.substring(0, idx).trim().lowercase()
                    val value = line.substring(idx + 1).trim()
                    headers[name] = value
                }
            }
            val contentLength = headers["content-length"]?.toIntOrNull() ?: 0
            val body = if (contentLength > 0) readExactly(contentLength) else ByteArray(0)
            val parsed = ParsedHttpRequest(method = method, path = path, headers = headers, body = body)
            onRequestRead(parsed)
            return parsed
        }

        private fun readHeaders(): ByteArray {
            val buf = ByteArrayOutputStream()
            val window = IntArray(4)
            while (true) {
                val b = input.read()
                if (b < 0) break
                buf.write(b)
                window[0] = window[1]
                window[1] = window[2]
                window[2] = window[3]
                window[3] = b
                if (window[0] == 13 && window[1] == 10 && window[2] == 13 && window[3] == 10) {
                    break
                }
                if (buf.size() > 64 * 1024) break
            }
            return buf.toByteArray()
        }

        private fun readExactly(n: Int): ByteArray {
            val out = ByteArray(n)
            var off = 0
            while (off < n) {
                val r = input.read(out, off, n - off)
                if (r < 0) break
                off += r
            }
            return if (off == n) out else out.copyOf(off)
        }

        fun writeRaw(bytes: ByteArray) {
            output.write(bytes)
            output.flush()
        }

        fun flush() {
            output.flush()
        }
    }
}

private fun loadKeyStore(appContext: Context, rawName: String, password: String): KeyStore {
    val resId = appContext.resources.getIdentifier(rawName, "raw", appContext.packageName)
    require(resId != 0) { "missing_raw_resource=$rawName" }
    appContext.resources.openRawResource(resId).use { input ->
        val ks = KeyStore.getInstance("PKCS12")
        ks.load(input, password.toCharArray())
        return ks
    }
}
