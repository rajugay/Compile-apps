package ai.antigem.data.localllm

import ai.antigem.data.agent.opencode.OpenCodeJson
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.AgyBridgeService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** A download running on the bridge. */
@Serializable
data class LocalLlmDownload(val done: Long = 0, val total: Long = 0, val running: Boolean = false, val error: String? = null) {
    val fraction: Float? get() = if (total > 0) (done.toFloat() / total).coerceIn(0f, 1f) else null
}

@Serializable
data class LocalLlmRuntime(
    val version: String = "",
    val abi: String = "",
    val supported: Boolean = false,
    val installed: Boolean = false,
    val path: String? = null,
    val size: Long = 0,
    val download: LocalLlmDownload? = null
)

@Serializable
data class LocalLlmModel(
    val id: String = "",
    val name: String = "",
    val description: String? = null,
    val size: Long = 0,
    val min_ram_gb: Int = 0,
    val max_context: Int = 0,
    val default_context: Int = 0,
    val gated: Boolean = false,
    val top_k: Int = 0,
    val top_p: Double = 0.0,
    val temperature: Double = 0.0,
    val custom: Boolean = false,
    /** Can reason before answering (Gemma 4). */
    val thinking: Boolean = false,
    /** Reads images / audio (from Google's model list). The app sends images; audio is not supported yet. */
    val images: Boolean = false,
    val audio: Boolean = false,
    val installed: Boolean = false,
    val path: String? = null,
    /** The context size (tokens) the engine is loaded with. */
    val context: Int = 4096,
    val download: LocalLlmDownload? = null
)

@Serializable
data class LocalLlmStatus(
    val success: Boolean = false,
    val error: String? = null,
    val runtime: LocalLlmRuntime = LocalLlmRuntime(),
    val models: List<LocalLlmModel> = emptyList(),
    /** "gpu" or "cpu". */
    val backend: String = "gpu",
    val hf_token: Boolean = false
)

@Serializable
private data class SimpleResponse(val success: Boolean = false, val error: String? = null)

@Serializable
private data class CustomBody(val name: String, val url: String, val context: Int)

@Serializable
private data class ContextBody(val context: Int)

@Serializable
private data class SettingsBody(val hf_token: String? = null, val backend: String? = null)

/**
 * The bridge's `/api/localllm/` endpoints (agy_ide_bridge/pkg/localllm): it downloads the LiteRT-LM runtime and the
 * models; the app only runs them (LocalLlmEngine, for the On-device agent).
 */
class LocalLlmBridgeClient(private val bridge: AgyBridgeService = AgyBridgeService.instance) {
    private val jsonType = "application/json".toMediaType()
    private val json = OpenCodeJson

    private fun url(path: String) = AuthPreferences.currentBridgeHttpUrl.trimEnd('/') + "/api/localllm" + path

    private suspend fun execute(request: Request): String = withContext(Dispatchers.IO) {
        bridge.client.newCall(request).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            if (resp.code == 404 && !text.trimStart().startsWith("{")) {
                error("This server has no on-device model support yet. Update and restart the server.")
            }
            if (!resp.isSuccessful) {
                val msg = runCatching { json.decodeFromString<SimpleResponse>(text).error }.getOrNull()
                error(msg ?: "HTTP ${resp.code}")
            }
            text
        }
    }

    private suspend fun call(method: String, path: String, body: String? = null): Result<Unit> = runCatching {
        val rb = (body ?: "{}").takeIf { method != "GET" }?.toRequestBody(jsonType)
        val r = json.decodeFromString<SimpleResponse>(execute(Request.Builder().url(url(path)).method(method, rb).build()))
        if (!r.success) error(r.error ?: "The server refused it")
    }

    suspend fun status(): Result<LocalLlmStatus> = runCatching {
        val s = json.decodeFromString<LocalLlmStatus>(execute(Request.Builder().url(url("/status")).get().build()))
        if (!s.success) error(s.error ?: "The server gave no status")
        s
    }

    suspend fun installRuntime() = call("POST", "/runtime")
    suspend fun removeRuntime() = call("DELETE", "/runtime")
    suspend fun download(id: String) = call("POST", "/models/$id/download")
    suspend fun cancel(id: String) = call("POST", "/models/$id/cancel")
    suspend fun delete(id: String) = call("DELETE", "/models/$id")
    suspend fun setContext(id: String, tokens: Int) = call("PUT", "/models/$id", json.encodeToString(ContextBody(tokens)))
    suspend fun addCustom(name: String, url: String, context: Int) = call("POST", "/models/custom", json.encodeToString(CustomBody(name, url, context)))
    suspend fun setHfToken(token: String) = call("PUT", "/settings", json.encodeToString(SettingsBody(hf_token = token)))
    suspend fun setBackend(backend: String) = call("PUT", "/settings", json.encodeToString(SettingsBody(backend = backend)))
}
