package org.leafreader.android

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import com.getcapacitor.JSArray
import com.getcapacitor.JSObject
import com.getcapacitor.PluginCall
import java.util.Locale
import java.util.concurrent.Executors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONObject
import org.leafreader.android.core.model.SafeErrorCode
import org.leafreader.android.translation.AndroidTranslationStore
import org.leafreader.translation.adapters.CloudProviderAdapter
import org.leafreader.translation.adapters.DeepLAdapter
import org.leafreader.translation.adapters.HttpsProviderTransport
import org.leafreader.translation.adapters.LaraAdapter
import org.leafreader.translation.adapters.MicrosoftTranslatorAdapter
import org.leafreader.translation.adapters.ProviderCredentials
import org.leafreader.translation.adapters.ProviderProtocolFailure
import org.leafreader.translation.adapters.ProviderRequestContext
import org.leafreader.translation.adapters.TraduckAdapter
import org.leafreader.translation.adapters.ZpkAdapter
import org.leafreader.translation.routing.AdapterTranslationResult
import org.leafreader.translation.routing.AvailabilityState
import org.leafreader.translation.routing.CloudFailureCode
import org.leafreader.translation.routing.CloudProvider
import org.leafreader.translation.routing.CloudTranslationAdapter
import org.leafreader.translation.routing.CloudTranslationCoordinator
import org.leafreader.translation.routing.CloudTranslationFailure
import org.leafreader.translation.routing.ProviderAvailability
import org.leafreader.translation.routing.TranslationProvidersSnapshot
import org.leafreader.translation.routing.TranslationRequestContext

/** Main-thread request ownership, with serialized local storage and cancellable native HTTPS. */
class AndroidTranslationBridge(context: Context, private val isActiveSession: (String) -> Boolean) {
    private val appContext = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val dispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val store = AndroidTranslationStore(appContext)
    private val transport = HttpsProviderTransport()
    private val coordinator = CloudTranslationCoordinator(
        store, CloudProvider.FIXED_ORDER.associateWith(::routingAdapter),
    )

    // Accessed on the Android main thread, except for the worker's cancellation predicate.
    private class Request(val call: PluginCall, val sessionId: String?, val requestId: String?) {
        @Volatile var cancelled = false
        lateinit var job: Job
    }
    private class Completed(val sessionId: String, val requestId: String, val text: String)
    private class Result(val payload: JSObject, val completed: Completed? = null)
    private var active: Request? = null
    private var completed: Completed? = null
    private var resumed = false
    private var destroyed = false

    fun resume() {
        resumed = true
    }

    fun pause() {
        resumed = false
        cancelActive()
    }

    fun destroy() {
        destroyed = true
        pause()
        completed = null
        scope.launch {
            try {
                store.close()
            } finally {
                scope.cancel()
                dispatcher.close()
            }
        }
    }

    fun list(call: PluginCall) = manage(call, invalidate = false) { coordinator.getProviders() }

    fun save(call: PluginCall, providerId: String, primary: String, secondary: String?) =
        manage(call) {
            val provider = CloudProvider.fromWireId(providerId)
            coordinator.onAccountSaved(provider) { store.save(provider, primary, secondary) }
        }

    fun remove(call: PluginCall, providerId: String) =
        manage(call) { coordinator.onAccountRemoved(CloudProvider.fromWireId(providerId)) }

    fun choose(call: PluginCall, providerId: String) =
        manage(call) { coordinator.setCurrentProvider(CloudProvider.fromWireId(providerId)) }

    fun check(call: PluginCall, providerId: String) =
        start(call, null, null) {
            Result(coordinator.checkAvailability(CloudProvider.fromWireId(providerId)).toJson())
        }

    fun translate(call: PluginCall, sessionId: String, requestId: String, text: String) =
        start(call, sessionId, requestId) { request ->
            val initial = store.getCurrent()
            val translation = coordinator.translate(text) { !request.cancelled && sessionIsActive(sessionId) }
            val payload = JSObject().apply {
                put("requestId", requestId)
                put("text", translation.text)
                put("provider", translation.provider.wireId)
                put("fallback", initial != translation.provider)
                put("snapshot", coordinator.getProviders().toJson())
            }
            Result(payload, Completed(sessionId, requestId, translation.text))
        }

    fun cancel(call: PluginCall, sessionId: String, requestId: String) {
        main.post {
            if (active?.sessionId == sessionId && active?.requestId == requestId) cancelActive()
            if (completed?.sessionId == sessionId && completed?.requestId == requestId) completed = null
            LeafBridgePlugin.resolveOk(call, JSObject())
        }
    }

    fun closeSession(sessionId: String) {
        main.post {
            if (active?.sessionId == sessionId) cancelActive()
            if (completed?.sessionId == sessionId) completed = null
        }
    }

    fun copy(call: PluginCall, sessionId: String, requestId: String) {
        main.post {
            val result = completed
            if (!resumed || result?.sessionId != sessionId || result.requestId != requestId
                || !sessionIsActive(sessionId)) {
                cloudError(call, CloudFailureCode.CANCELLED)
                return@post
            }
            try {
                val clip = ClipData.newPlainText("Leaf translation", result.text)
                clip.description.extras = PersistableBundle().apply {
                    putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                }
                appContext.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
                LeafBridgePlugin.resolveOk(call, JSObject())
            } catch (_: RuntimeException) {
                cloudError(call, CloudFailureCode.SERVICE_ERROR)
            }
        }
    }

    fun copySelection(call: PluginCall, sessionId: String, text: String) {
        main.post {
            if (!resumed || destroyed || !sessionIsActive(sessionId)) {
                cloudError(call, CloudFailureCode.CANCELLED)
                return@post
            }
            try {
                val clip = ClipData.newPlainText("Leaf selection", text)
                clip.description.extras = PersistableBundle().apply {
                    putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                }
                appContext.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
                LeafBridgePlugin.resolveOk(call, JSObject())
            } catch (_: RuntimeException) {
                cloudError(call, CloudFailureCode.SERVICE_ERROR)
            }
        }
    }

    private fun manage(
        call: PluginCall,
        invalidate: Boolean = true,
        block: () -> TranslationProvidersSnapshot,
    ) {
        main.post {
            if (destroyed) return@post
            if (invalidate) {
                cancelActive()
                completed = null
            }
            scope.launch {
                val response = runOperation(CloudFailureCode.STORAGE) { Result(block().toJson()) }
                main.post { if (!destroyed) deliver(call, response) }
            }
        }
    }

    private fun start(
        call: PluginCall,
        sessionId: String?,
        requestId: String?,
        block: suspend (Request) -> Result,
    ) {
        main.post {
            if (!resumed || destroyed || (sessionId != null && !sessionIsActive(sessionId))) {
                cloudError(call, CloudFailureCode.CANCELLED)
                return@post
            }
            cancelActive()
            completed = null
            val request = Request(call, sessionId, requestId)
            active = request
            request.job = scope.launch {
                val response = runOperation(CloudFailureCode.SERVICE_ERROR) { block(request) }
                main.post delivery@{
                    if (active !== request) return@delivery
                    active = null
                    if (!resumed || (sessionId != null && !sessionIsActive(sessionId))) {
                        cloudError(call, CloudFailureCode.CANCELLED)
                        return@delivery
                    }
                    completed = response.getOrNull()?.completed
                    deliver(call, response)
                }
            }
        }
    }

    private fun cancelActive() {
        val request = active ?: return
        active = null
        request.cancelled = true
        request.job.cancel()
        if (!destroyed) cloudError(request.call, CloudFailureCode.CANCELLED)
    }

    private fun sessionIsActive(sessionId: String): Boolean = try {
        isActiveSession(sessionId)
    } catch (_: RuntimeException) {
        false
    }

    private suspend fun runOperation(
        defaultError: CloudFailureCode,
        block: suspend () -> Result,
    ): kotlin.Result<Result> = try {
        kotlin.Result.success(block())
    } catch (_: CancellationException) {
        kotlin.Result.failure(CloudTranslationFailure(CloudFailureCode.CANCELLED))
    } catch (failure: CloudTranslationFailure) {
        kotlin.Result.failure(failure)
    } catch (_: Exception) {
        kotlin.Result.failure(CloudTranslationFailure(defaultError))
    }

    private fun deliver(call: PluginCall, response: kotlin.Result<Result>) {
        response.fold(
            onSuccess = { LeafBridgePlugin.resolveOk(call, it.payload) },
            onFailure = { cloudError(call, (it as CloudTranslationFailure).code) },
        )
    }

    private fun cloudError(call: PluginCall, code: CloudFailureCode) {
        LeafBridgePlugin.resolveError(call, SafeErrorCode.valueOf("CLOUD_" + code.wireId.uppercase(Locale.ROOT)))
    }

    private fun routingAdapter(provider: CloudProvider) = object : CloudTranslationAdapter {
        override suspend fun translate(text: String, context: TranslationRequestContext) =
            normalizeAdapterFailure {
                AdapterTranslationResult(adapter(provider).translate(text, context.asProviderContext()).text)
            }

        override suspend fun checkAvailability(context: TranslationRequestContext) =
            normalizeAdapterFailure {
                val result = adapter(provider).checkAvailability(context.asProviderContext())
                ProviderAvailability(AvailabilityState.fromWireId(result.state.wireId))
            }
    }

    private fun adapter(provider: CloudProvider): CloudProviderAdapter = when (val credentials = store.credentials(provider)) {
        is ProviderCredentials.Microsoft -> MicrosoftTranslatorAdapter(credentials, transport)
        is ProviderCredentials.Zpk -> ZpkAdapter(credentials, transport)
        is ProviderCredentials.Lara -> LaraAdapter(credentials, transport)
        is ProviderCredentials.Traduck -> TraduckAdapter(credentials, transport)
        is ProviderCredentials.DeepL -> DeepLAdapter(credentials, transport)
    }

    private inline fun <T> normalizeAdapterFailure(block: () -> T): T = try {
        block()
    } catch (failure: ProviderProtocolFailure) {
        throw CloudTranslationFailure(CloudFailureCode.fromWireId(failure.code.wireId))
    }

    private fun TranslationRequestContext.asProviderContext() = object : ProviderRequestContext {
        override val isCancelled: Boolean get() = this@asProviderContext.isCancelled
        override fun isCurrent() = this@asProviderContext.isCurrent()
    }

    private fun TranslationProvidersSnapshot.toJson() = JSObject().apply {
        put("current", current?.wireId ?: JSONObject.NULL)
        put("providers", JSArray().also { array ->
            providers.forEach { view ->
                array.put(JSObject().apply {
                    put("provider", view.provider.wireId)
                    put("configured", view.configured)
                    put("availability", view.availability.wireId)
                    view.resetAt?.let { put("resetAt", it) }
                    put("credentialError", view.credentialError)
                })
            }
        })
    }
}
