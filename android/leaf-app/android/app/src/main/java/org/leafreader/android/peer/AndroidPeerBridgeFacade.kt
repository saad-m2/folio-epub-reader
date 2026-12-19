package org.leafreader.android.peer

import android.os.Handler
import android.os.Looper
import com.getcapacitor.JSObject
import com.getcapacitor.PluginCall
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.leafreader.android.LeafBridgePlugin
import org.leafreader.android.core.model.SafeErrorCode

/** Thin Java-callable bridge facade over AndroidPeerClient suspending operations. */
class AndroidPeerBridgeFacade(private val client: AndroidPeerClient) {
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun getStatusJson(): JSObject = JSObject.fromJSONObject(client.buildStatusJson())

    fun setReceivedBooksFolderJson(treeUri: String?, label: String?): JSObject =
        JSObject.fromJSONObject(client.setReceivedBooksFolder(treeUri, label))

    fun clearReceivedBooksFolder(call: PluginCall) {
        scope.launch {
            try {
                val json = client.setReceivedBooksFolder(null, null)
                resolveOnMain(call, JSObject.fromJSONObject(json))
            } catch (_: Throwable) {
                errorOnMain(call, SafeErrorCode.SERVICE_UNAVAILABLE)
            }
        }
    }

    fun updateSettings(
        call: PluginCall,
        librarySyncEnabled: Boolean?,
        credentialSyncEnabled: Boolean?,
        customRelayUrl: String?,
        clearRelayUrl: Boolean,
        deviceName: String?,
    ) {
        scope.launch {
            try {
                val json = client.updatePreferences(
                    librarySyncEnabled,
                    credentialSyncEnabled,
                    customRelayUrl,
                    clearRelayUrl,
                    deviceName,
                )
                resolveOnMain(call, JSObject.fromJSONObject(json))
            } catch (_: IllegalArgumentException) {
                errorOnMain(call, SafeErrorCode.INVALID_REQUEST)
            } catch (_: Throwable) {
                errorOnMain(call, SafeErrorCode.SERVICE_UNAVAILABLE)
            }
        }
    }

    fun startPairing(call: PluginCall, ticket: String) {
        scope.launch {
            val json = client.startPairing(ticket)
            resolveOnMain(call, JSObject.fromJSONObject(json))
        }
    }

    fun confirmPairing(call: PluginCall, accepted: Boolean) {
        scope.launch {
            val json = client.confirmPairing(accepted)
            resolveOnMain(call, JSObject.fromJSONObject(json))
        }
    }

    fun cancelPairing(call: PluginCall) {
        scope.launch {
            val json = client.cancelPairing()
            resolveOnMain(call, JSObject.fromJSONObject(json))
        }
    }

    fun startHostingPairing(call: PluginCall) {
        scope.launch {
            try {
                val json = client.startHostingPairing()
                resolveOnMain(call, JSObject.fromJSONObject(json))
            } catch (_: Throwable) {
                errorOnMain(call, SafeErrorCode.SERVICE_UNAVAILABLE)
            }
        }
    }

    fun getPeerBookCatalog(call: PluginCall, endpointId: String) {
        scope.launch {
            try {
                val json = client.getPeerBookCatalog(endpointId)
                resolveOnMain(call, JSObject.fromJSONObject(json))
            } catch (ex: RemoteOllamaFailure) {
                errorOnMain(call, if (ex.code == "NOT_FOUND") SafeErrorCode.NOT_FOUND else SafeErrorCode.SERVICE_UNAVAILABLE)
            } catch (_: Throwable) {
                errorOnMain(call, SafeErrorCode.SERVICE_UNAVAILABLE)
            }
        }
    }

    fun refreshPeerBookCatalog(call: PluginCall, endpointId: String) {
        scope.launch {
            try {
                val json = client.refreshPeerBookCatalog(endpointId)
                resolveOnMain(call, JSObject.fromJSONObject(json))
            } catch (ex: RemoteOllamaFailure) {
                val code = when (ex.code) {
                    "NOT_FOUND" -> SafeErrorCode.NOT_FOUND
                    "DISABLED" -> SafeErrorCode.UNAUTHORIZED
                    "PEER_TIMEOUT" -> SafeErrorCode.PEER_TIMEOUT
                    "PEER_OFFLINE" -> SafeErrorCode.PEER_OFFLINE
                    else -> SafeErrorCode.SERVICE_UNAVAILABLE
                }
                errorOnMain(call, code)
            } catch (_: Throwable) {
                errorOnMain(call, SafeErrorCode.PEER_OFFLINE)
            }
        }
    }

    fun requestPeerBook(call: PluginCall, endpointId: String, contentHash: String) {
        scope.launch {
            try {
                val json = client.requestBookFromPeer(endpointId, contentHash)
                resolveOnMain(call, JSObject.fromJSONObject(json))
            } catch (ex: RemoteOllamaFailure) {
                val code = when (ex.code) {
                    "NOT_FOUND" -> SafeErrorCode.NOT_FOUND
                    "DISABLED" -> SafeErrorCode.UNAUTHORIZED
                    "TOO_LARGE", "QUOTA_EXCEEDED" -> SafeErrorCode.QUOTA_EXCEEDED
                    "SOURCE_UNREADABLE" -> SafeErrorCode.SOURCE_UNREADABLE
                    "SOURCE_CHANGED" -> SafeErrorCode.SOURCE_CHANGED
                    "INVALID_EPUB" -> SafeErrorCode.INVALID_EPUB
                    "UNSUPPORTED_EPUB" -> SafeErrorCode.UNSUPPORTED_EPUB
                    "PEER_TIMEOUT" -> SafeErrorCode.PEER_TIMEOUT
                    "PEER_OFFLINE" -> SafeErrorCode.PEER_OFFLINE
                    else -> SafeErrorCode.SERVICE_UNAVAILABLE
                }
                errorOnMain(call, code)
            } catch (_: Throwable) {
                errorOnMain(call, SafeErrorCode.PEER_OFFLINE)
            }
        }
    }

    fun unpairPeer(call: PluginCall, endpointId: String) {
        scope.launch {
            val json = client.unpairPeer(endpointId)
            resolveOnMain(call, JSObject.fromJSONObject(json))
        }
    }

    fun resetIdentity(call: PluginCall) {
        scope.launch {
            try {
                val json = client.resetIdentity()
                resolveOnMain(call, JSObject.fromJSONObject(json))
            } catch (_: PeerIdentityUnreadableException) {
                errorOnMain(call, SafeErrorCode.PEER_IDENTITY_UNREADABLE)
            } catch (_: Throwable) {
                errorOnMain(call, SafeErrorCode.SERVICE_UNAVAILABLE)
            }
        }
    }

    fun queryLiveStatus(call: PluginCall, endpointId: String?) {
        scope.launch {
            val snap = client.queryPeerStatus(endpointId)
            val obj = JSObject().apply {
                put("online", snap.online)
                put("pathType", snap.pathType)
                snap.serverDeviceName?.let { put("serverDeviceName", it) }
                put("librarySyncCapable", snap.librarySyncCapable)
                put("credentialSyncCapable", snap.credentialSyncCapable)
                put("remoteOllamaCapable", snap.remoteOllamaCapable)
                put("remoteAnkiCapable", snap.remoteAnkiCapable)
                snap.ollamaState?.let { put("ollamaState", it) }
                snap.ollamaReason?.let { put("ollamaReason", it) }
                snap.ollamaPinOwner?.let { put("ollamaPinOwner", it) }
                snap.ollamaExpiresAt?.let { put("ollamaExpiresAt", it) }
            }
            resolveOnMain(call, obj)
        }
    }

    fun syncNow(call: PluginCall, endpointId: String?, allowClockSkewOverride: Boolean) {
        scope.launch {
            try {
                val json = client.syncWithPeer(endpointId, allowClockSkewOverride)
                resolveOnMain(call, JSObject.fromJSONObject(json))
            } catch (ex: RemoteOllamaFailure) {
                android.util.Log.w("LeafPeer", "syncNow failed with code=${ex.code}")
                val code = when (ex.code) {
                    "CLOCK_SKEW_DETECTED" -> SafeErrorCode.CLOCK_SKEW_DETECTED
                    "PEER_TIMEOUT" -> SafeErrorCode.PEER_TIMEOUT
                    "PEER_OFFLINE" -> SafeErrorCode.PEER_OFFLINE
                    "DISABLED" -> SafeErrorCode.UNAUTHORIZED
                    else -> SafeErrorCode.SERVICE_UNAVAILABLE
                }
                errorOnMain(call, code)
            } catch (ex: Throwable) {
                android.util.Log.w("LeafPeer", "syncNow failed: ${ex.javaClass.simpleName}: ${ex.message}")
                errorOnMain(call, SafeErrorCode.PEER_OFFLINE)
            }
        }
    }

    fun resolveFreshImport(call: PluginCall, bookId: String, applyRemote: Boolean) {
        scope.launch {
            resolveOnMain(call, JSObject.fromJSONObject(client.resolveFreshImport(bookId, applyRemote)))
        }
    }

    fun resolveLegacyConflict(call: PluginCall, bookId: String, choice: String) {
        scope.launch {
            resolveOnMain(call, JSObject.fromJSONObject(client.resolveLegacyConflict(bookId, choice)))
        }
    }

    fun resolveEditionCandidate(call: PluginCall, bookId: String, apply: Boolean) {
        scope.launch {
            resolveOnMain(call, JSObject.fromJSONObject(client.resolveEditionCandidate(bookId, apply)))
        }
    }

    fun resolveActiveSessionUpdate(call: PluginCall, bookId: String, jumpToRemote: Boolean) {
        scope.launch {
            val result = client.resolveActiveSessionUpdate(bookId, jumpToRemote)
            resolveOnMain(call, if (result != null) JSObject.fromJSONObject(result) else JSObject())
        }
    }

    fun getAnkiStatus(call: PluginCall, endpointId: String?) {
        scope.launch {
            try {
                val json = client.getAnkiStatus(endpointId)
                resolveOnMain(call, JSObject.fromJSONObject(json))
            } catch (_: Throwable) {
                errorOnMain(call, SafeErrorCode.SERVICE_UNAVAILABLE)
            }
        }
    }

    fun submitAnkiWord(
        call: PluginCall,
        word: String,
        context: String?,
        notes: String?,
        deckId: String?,
        requestId: String?,
    ) {
        scope.launch {
            try {
                val json = client.submitAnkiWord(word, context, notes, deckId, requestId)
                resolveOnMain(call, JSObject.fromJSONObject(json))
            } catch (_: IllegalArgumentException) {
                errorOnMain(call, SafeErrorCode.INVALID_REQUEST)
            } catch (_: Throwable) {
                errorOnMain(call, SafeErrorCode.SERVICE_UNAVAILABLE)
            }
        }
    }

    fun retryAnkiJob(call: PluginCall, jobId: String) {
        scope.launch {
            try {
                val json = client.retryAnkiJob(jobId)
                resolveOnMain(call, JSObject.fromJSONObject(json))
            } catch (ex: RemoteOllamaFailure) {
                val code = when (ex.code) {
                    "PEER_OFFLINE" -> SafeErrorCode.PEER_OFFLINE
                    "PEER_TIMEOUT" -> SafeErrorCode.PEER_TIMEOUT
                    else -> SafeErrorCode.SERVICE_UNAVAILABLE
                }
                errorOnMain(call, code)
            } catch (_: Throwable) {
                errorOnMain(call, SafeErrorCode.PEER_OFFLINE)
            }
        }
    }

    fun deletePendingAnkiWord(call: PluginCall, id: String) {
        scope.launch {
            try {
                val json = client.deletePendingAnkiWord(id)
                resolveOnMain(call, JSObject.fromJSONObject(json))
            } catch (_: Throwable) {
                errorOnMain(call, SafeErrorCode.SERVICE_UNAVAILABLE)
            }
        }
    }

    private fun resolveOnMain(call: PluginCall, value: JSObject) {
        main.post { LeafBridgePlugin.resolveOk(call, value) }
    }

    private fun errorOnMain(call: PluginCall, code: SafeErrorCode) {
        main.post { LeafBridgePlugin.resolveError(call, code) }
    }
}
