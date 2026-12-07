package org.leafreader.translation.adapters

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.Locale
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Pure request formatting for Microsoft Translator.
 *
 * The endpoint is a fixed constant: German-to-English, plain text, API version 3.0. The API key
 * and the optional region identifier travel as the documented subscription headers.
 */
internal object MicrosoftRequests {
    const val TRANSLATE_URL: String =
        "https://api.cognitive.microsofttranslator.com/translate" +
            "?api-version=3.0&from=de&to=en&textType=plain"

    private val gson = Gson()

    fun translate(
        credentials: ProviderCredentials.Microsoft,
        text: String,
    ): ProviderRequest {
        val headers = linkedMapOf(
            "content-type" to "application/json",
            "Ocp-Apim-Subscription-Key" to credentials.apiKey,
        )
        credentials.region?.takeIf { it.isNotEmpty() }?.let { headers["Ocp-Apim-Subscription-Region"] = it }
        val body = JsonArray().apply {
            add(
                JsonObject().apply {
                    addProperty("Text", text)
                },
            )
        }
        return ProviderRequest(
            url = TRANSLATE_URL,
            method = "POST",
            headers = headers,
            body = gson.toJson(body),
            redirectPolicy = RedirectPolicy.DENY,
        )
    }
}

/**
 * Pure request formatting for DeepL.
 *
 * The host is derived from the API key exactly as the desktop adapter derives it: keys ending in
 * `:fx` use the free host, everything else uses the standard host. Use the text-free `/v2/usage`
 * endpoint for availability; never send a selection or the fixed phrase to it.
 */
internal object DeepLRequests {
    private val gson = Gson()

    fun translate(
        credentials: ProviderCredentials.DeepL,
        text: String,
    ): ProviderRequest {
        val body = JsonObject().apply {
            add("text", JsonArray().apply { add(text) })
            addProperty("source_lang", "DE")
            addProperty("target_lang", "EN")
            addProperty("preserve_formatting", true)
        }
        return ProviderRequest(
            url = "${origin(credentials.apiKey)}/v2/translate",
            method = "POST",
            headers = headers(credentials),
            body = gson.toJson(body),
            redirectPolicy = RedirectPolicy.DENY,
        )
    }

    fun usage(credentials: ProviderCredentials.DeepL): ProviderRequest =
        ProviderRequest(
            url = "${origin(credentials.apiKey)}/v2/usage",
            method = "GET",
            headers = headers(credentials),
            body = null,
            redirectPolicy = RedirectPolicy.DENY,
        )

    fun origin(apiKey: String): String =
        if (apiKey.endsWith(":fx")) "https://api-free.deepl.com" else "https://api.deepl.com"

    private fun headers(credentials: ProviderCredentials.DeepL): Map<String, String> = mapOf(
        "content-type" to "application/json",
        "authorization" to "DeepL-Auth-Key ${credentials.apiKey}",
    )
}

/**
 * Pure request formatting for ZPK.
 *
 * The endpoint is fixed; application ID and API key travel in the JSON body alongside a single
 * German-to-English text entry.
 */
internal object ZpkRequests {
    const val TRANSLATE_URL: String = "https://zpk.systems/api/translate/text"

    private val gson = GsonBuilder().disableHtmlEscaping().create()

    fun translate(
        credentials: ProviderCredentials.Zpk,
        text: String,
    ): ProviderRequest {
        val body = JsonObject().apply {
            addProperty("application_id", credentials.applicationId)
            addProperty("api_key", credentials.apiKey)
            add(
                "texts",
                JsonArray().apply {
                    add(
                        JsonObject().apply {
                            addProperty("text", text)
                            addProperty("source_language", "de")
                            add("target_languages", JsonArray().apply { add("en") })
                        },
                    )
                },
            )
        }
        return ProviderRequest(
            url = TRANSLATE_URL,
            method = "POST",
            headers = mapOf("content-type" to "application/json"),
            body = gson.toJson(body),
            redirectPolicy = RedirectPolicy.DENY,
        )
    }
}

/**
 * Pure request formatting for Lara Translate v2.
 *
 * Authentication signs the exact compact UTF-8 JSON body bytes (HTML escaping disabled to match
 * desktop `JSON.stringify`) with Content-MD5 and HMAC-SHA256 over the documented canonical lines.
 * Translation requests carry `X-No-Trace: true`, plain-text faithful mode, and reasoning/cache off.
 */
internal object LaraRequests {
    const val AUTH_URL: String = "https://api.laratranslate.com/v2/auth"
    const val TRANSLATE_URL: String = "https://api.laratranslate.com/v2/translate"

    private val gson = GsonBuilder().disableHtmlEscaping().create()
    private val httpDateFormatter: DateTimeFormatter =
        DateTimeFormatter.ofPattern("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US)
            .withZone(ZoneOffset.UTC)

    fun auth(
        credentials: ProviderCredentials.Lara,
        instant: Instant,
    ): ProviderRequest {
        val body = gson.toJson(
            JsonObject().apply {
                addProperty("id", credentials.accessKeyId)
            },
        )
        val bodyBytes = body.toByteArray(StandardCharsets.UTF_8)
        val date = httpDateFormatter.format(instant)
        val digest = Base64.getEncoder().encodeToString(
            MessageDigest.getInstance("MD5").digest(bodyBytes),
        )
        val canonical = "POST\n/v2/auth\n$digest\napplication/json\n$date"
        val signature = Base64.getEncoder().encodeToString(
            hmacSha256(credentials.accessKeySecret, canonical),
        )
        return ProviderRequest(
            url = AUTH_URL,
            method = "POST",
            headers = linkedMapOf(
                "content-type" to "application/json",
                "X-Lara-Date" to date,
                "Content-MD5" to digest,
                "authorization" to "Lara:$signature",
            ),
            body = body,
            redirectPolicy = RedirectPolicy.DENY,
        )
    }

    fun translate(
        token: String,
        text: String,
        instant: Instant,
    ): ProviderRequest {
        val date = httpDateFormatter.format(instant)
        val body = JsonObject().apply {
            addProperty("q", text)
            addProperty("source", "de-DE")
            addProperty("target", "en-US")
            addProperty("content_type", "text/plain")
            addProperty("style", "faithful")
            addProperty("reasoning", false)
            addProperty("use_cache", false)
        }
        return ProviderRequest(
            url = TRANSLATE_URL,
            method = "POST",
            headers = linkedMapOf(
                "content-type" to "application/json",
                "authorization" to "Bearer $token",
                "X-Lara-Date" to date,
                "X-No-Trace" to "true",
            ),
            body = gson.toJson(body),
            redirectPolicy = RedirectPolicy.DENY,
        )
    }

    private fun hmacSha256(secret: String, payload: String): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(StandardCharsets.UTF_8), "HmacSHA256"))
        return mac.doFinal(payload.toByteArray(StandardCharsets.UTF_8))
    }
}

/**
 * Pure request formatting for Traduck.
 *
 * The endpoint is fixed; API key travels as a bearer token with fixed German-to-English fields.
 */
internal object TraduckRequests {
    const val TRANSLATE_URL: String = "https://traduck.com/api/v1/translate"

    private val gson = GsonBuilder().disableHtmlEscaping().create()

    fun translate(
        credentials: ProviderCredentials.Traduck,
        text: String,
    ): ProviderRequest {
        val body = JsonObject().apply {
            addProperty("text", text)
            addProperty("source_lang", "de")
            addProperty("target_lang", "en")
        }
        return ProviderRequest(
            url = TRANSLATE_URL,
            method = "POST",
            headers = linkedMapOf(
                "content-type" to "application/json",
                "authorization" to "Bearer ${credentials.apiKey}",
            ),
            body = gson.toJson(body),
            redirectPolicy = RedirectPolicy.DENY,
        )
    }
}
