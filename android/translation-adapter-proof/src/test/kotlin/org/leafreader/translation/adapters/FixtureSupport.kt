package org.leafreader.translation.adapters

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

/**
 * Reads the shared, read-only language-neutral fixtures in place.
 *
 * The Gradle build passes absolute paths as system properties. The repository-relative fallback
 * keeps direct `java`/IDE runs working from the module directory. The fixtures are never copied
 * or forked into this module.
 */
internal object Fixtures {
    private val gson = Gson()

    val protocolPath: Path by lazy {
        resolve("leaf.adapters.protocolFixture", "CLOUD_PROTOCOL_RESPONSES_FIXTURE", "cloud-protocol-responses.json")
    }
    val requestAuthPath: Path by lazy {
        resolve(
            "leaf.adapters.requestAuthFixture",
            "CLOUD_PROVIDER_REQUEST_AUTH_FIXTURE",
            "cloud-provider-request-auth.json",
        )
    }

    val protocol: JsonObject by lazy { read(protocolPath) }
    val requestAuth: JsonObject by lazy { read(requestAuthPath) }

    fun allProtocolCases(): List<JsonObject> =
        requireNotNull(protocol.array("cases")).map { it.asJsonObject }

    fun allRequestAuthCases(): List<JsonObject> =
        requireNotNull(requestAuth.array("cases")).map { it.asJsonObject }

    fun protocolCases(provider: String): List<JsonObject> =
        allProtocolCases().filter { it.optString("provider") == provider }

    fun requestAuthCases(provider: String): List<JsonObject> =
        allRequestAuthCases().filter { it.optString("provider") == provider }

    private fun resolve(systemProperty: String, environmentVariable: String, fileName: String): Path {
        val explicit = System.getProperty(systemProperty)?.takeIf { it.isNotBlank() }
            ?: System.getenv(environmentVariable)?.takeIf { it.isNotBlank() }
        val path = if (explicit != null) {
            Path.of(explicit)
        } else {
            Path.of("..", "..", "tests", "fixtures", fileName)
        }
        return path.toAbsolutePath().normalize().also {
            check(Files.isRegularFile(it)) {
                "Missing shared fixture $fileName at $it. Pass -PcloudProtocolFixture / " +
                    "-PcloudRequestAuthFixture (do not copy or fork the fixture)."
            }
        }
    }

    private fun read(path: Path): JsonObject =
        gson.fromJson(Files.readString(path, StandardCharsets.UTF_8), JsonObject::class.java)
}

internal fun JsonObject.optString(name: String): String? =
    get(name)?.let { if (it.isJsonPrimitive && it.asJsonPrimitive.isString) it.asString else null }

internal fun JsonObject.optInt(name: String): Int? =
    get(name)?.let { if (it.isJsonPrimitive && it.asJsonPrimitive.isNumber) it.asInt else null }

internal fun JsonObject.optLong(name: String): Long? =
    get(name)?.let { if (it.isJsonPrimitive && it.asJsonPrimitive.isNumber) it.asLong else null }

internal fun JsonObject.obj(name: String): JsonObject? = get(name) as? JsonObject

internal fun JsonObject.array(name: String): JsonArray? = get(name) as? JsonArray

internal fun JsonElement.asObjectOrFail(context: String): JsonObject =
    this as? JsonObject ?: throw AssertionError("Expected JSON object in $context")

internal fun JsonObject.headers(): Map<String, String> =
    entrySet().associate { (key, value) -> key to value.asString }
