package ai.antigem.data.netcap

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.json.JSONArray
import org.json.JSONObject

/**
 * The APIs tab (a Postman-style API client inside the Network page): workspaces → collections → folders → requests,
 * environments, history and the runner, all kept by the engine as plain files under ~/.antigem/apis (agents use the
 * same through network_mcp's api_* tools). Design and routes: docs/network_interceptor/10-apis.md.
 */
object ApiClient {

    data class Workspace(val id: String, val name: String, val selected: Boolean)

    data class Item(
        val id: String,
        val kind: String, // collection, folder, request
        val name: String,
        val method: String,
        val url: String,
        val children: List<Item>
    ) {
        val isRequest get() = kind == "request"
        companion object {
            fun parse(o: JSONObject): Item = Item(
                o.optString("id"), o.optString("kind"), o.optString("name"), o.optString("method"), o.optString("url"),
                o.optJSONArray("children").objects().map(::parse)
            )
        }
    }

    data class Tree(val workspace: String, val workspaceName: String, val environment: String, val items: List<Item>)

    data class Var(val key: String, val value: String, val secret: Boolean, val on: Boolean) {
        fun json(): JSONObject = JSONObject().put("key", key).put("value", value).put("secret", secret).put("on", on)
        companion object {
            fun parse(o: JSONObject) = Var(o.optString("key"), o.optString("value"), o.optBoolean("secret"), o.optBoolean("on", true))
            fun list(a: JSONArray?) = a.objects().map(::parse)
        }
    }

    data class Env(val id: String, val name: String, val values: List<Var>)

    data class Envs(val active: String, val list: List<Env>, val globals: List<Var>)

    data class TestResult(val name: String, val ok: Boolean, val error: String)

    data class SendResult(
        val flow: Long,
        val session: String,
        val status: Int,
        val reason: String,
        val ms: Double,
        val size: Long,
        val error: String,
        val tests: List<TestResult>,
        val console: List<String>,
        val resolvedUrl: String,
        val resolvedMethod: String
    ) {
        companion object {
            fun parse(o: JSONObject) = SendResult(
                o.optLong("flow"), o.optString("session"), o.optInt("status"), o.optString("reason"), o.optDouble("ms", 0.0),
                o.optLong("size"), o.optString("error"),
                o.optJSONArray("tests").objects().map { TestResult(it.optString("name"), it.optBoolean("ok"), it.optString("error")) },
                o.optJSONArray("console").strings(),
                o.optJSONObject("resolved")?.optString("url").orEmpty(),
                o.optJSONObject("resolved")?.optString("method").orEmpty()
            )
        }
    }

    data class HistoryEntry(
        val flow: Long, val id: String, val name: String, val method: String, val url: String,
        val status: Int, val ms: Double, val size: Long, val testsOk: Int, val testsFailed: Int, val at: Long
    )

    data class RunResult(val id: String, val name: String, val iteration: Int, val flow: Long, val status: Int, val ms: Double, val tests: List<TestResult>, val error: String)

    data class Run(val run: String, val state: String, val done: Int, val total: Int, val passed: Int, val failed: Int, val results: List<RunResult>) {
        val running get() = state == "running"
    }

    // ---- calls ----

    suspend fun workspaces(): List<Workspace> = NetcapApi.get("/v1/api/workspaces").optJSONArray("workspaces").objects().map {
        Workspace(it.optString("id"), it.optString("name"), it.optBoolean("selected"))
    }

    suspend fun workspaceAction(action: String, id: String = "", name: String = "") =
        NetcapApi.post("/v1/api/workspaces", JSONObject().put("action", action).put("id", id).put("name", name))

    suspend fun tree(): Tree {
        val o = NetcapApi.get("/v1/api/tree")
        return Tree(o.optString("workspace"), o.optString("workspace_name"), o.optString("environment"), o.optJSONArray("items").objects().map(Item::parse))
    }

    suspend fun item(id: String): JSONObject = NetcapApi.get("/v1/api/item", mapOf("id" to id)).optJSONObject("data") ?: JSONObject()

    /** Creates (no [id]: under [parent]) or updates an item; returns its id. */
    suspend fun saveItem(kind: String, data: JSONObject, id: String? = null, parent: String? = null): String {
        val body = JSONObject().put("kind", kind).put("data", data)
        if (id != null) body.put("id", id)
        if (parent != null) body.put("parent", parent)
        return NetcapApi.post("/v1/api/item", body).optString("id")
    }

    suspend fun delete(id: String) = NetcapApi.post("/v1/api/item/delete", JSONObject().put("id", id))
    suspend fun duplicate(id: String): String = NetcapApi.post("/v1/api/item/duplicate", JSONObject().put("id", id)).optString("id")
    suspend fun move(id: String, to: String, index: Int = -1) =
        NetcapApi.post("/v1/api/item/move", JSONObject().put("id", id).put("to", to).apply { if (index >= 0) put("index", index) })

    suspend fun envs(): Envs {
        val o = NetcapApi.get("/v1/api/envs")
        return Envs(
            o.optString("active"),
            o.optJSONArray("environments").objects().map { Env(it.optString("id"), it.optString("name"), Var.list(it.optJSONArray("values"))) },
            Var.list(o.optJSONArray("globals"))
        )
    }

    suspend fun envAction(action: String, id: String = "", data: JSONObject? = null) =
        NetcapApi.post("/v1/api/envs", JSONObject().put("action", action).put("id", id).apply { if (data != null) put("data", data) })

    /** Sends a saved request ([id]) or one being edited ([request], sent as it is now: unsaved changes too). */
    suspend fun send(id: String?, request: JSONObject?): SendResult {
        val body = JSONObject().put("history", true)
        if (id != null) body.put("id", id)
        if (request != null) body.put("request", request)
        return SendResult.parse(NetcapApi.post("/v1/api/send", body))
    }

    suspend fun history(limit: Int = 200): List<HistoryEntry> =
        NetcapApi.get("/v1/api/history", mapOf("limit" to limit)).optJSONArray("history").objects().map {
            HistoryEntry(
                it.optLong("flow"), it.optString("id"), it.optString("name"), it.optString("method"), it.optString("url"),
                it.optInt("status"), it.optDouble("ms", 0.0), it.optLong("size"), it.optInt("tests_ok"), it.optInt("tests_failed"), it.optLong("at")
            )
        }

    suspend fun clearHistory() = NetcapApi.post("/v1/api/history/clear")

    suspend fun startRun(id: String, iterations: Int, delayMs: Int, stopOnFail: Boolean, dataFile: String?): String =
        NetcapApi.post("/v1/api/run", JSONObject().put("id", id).put("iterations", iterations).put("delay_ms", delayMs)
            .put("stop_on_fail", stopOnFail).apply { if (!dataFile.isNullOrBlank()) put("data_file", dataFile) }).optString("run")

    suspend fun run(run: String): Run {
        val o = NetcapApi.get("/v1/api/run", mapOf("run" to run))
        return Run(
            o.optString("run", run), o.optString("state"), o.optInt("done"), o.optInt("total"), o.optInt("passed"), o.optInt("failed"),
            o.optJSONArray("results").objects().map {
                RunResult(
                    it.optString("id"), it.optString("name"), it.optInt("iteration"), it.optLong("flow"), it.optInt("status"), it.optDouble("ms", 0.0),
                    it.optJSONArray("tests").objects().map { t -> TestResult(t.optString("name"), t.optBoolean("ok"), t.optString("error")) },
                    it.optString("error")
                )
            }
        )
    }

    suspend fun stopRun(run: String) = NetcapApi.post("/v1/api/run/stop", JSONObject().put("run", run))

    /** Imports Postman / OpenAPI / cURL / HAR ([format] "auto" detects it). Returns (created ids, warnings). */
    suspend fun import(format: String, text: String?, file: String?, into: String?): Pair<List<String>, List<String>> {
        val body = JSONObject().put("format", format)
        if (text != null) body.put("text", text)
        if (file != null) body.put("file", file)
        if (into != null) body.put("into", into)
        val o = NetcapApi.post("/v1/api/import", body)
        return o.optJSONArray("created").strings() to o.optJSONArray("warnings").strings()
    }

    /** Export: {path, name, mime} of the file the engine wrote. */
    suspend fun export(id: String, format: String): JSONObject = NetcapApi.post("/v1/api/export", JSONObject().put("id", id).put("format", format))

    /** "Save to APIs" from Traffic: a captured request becomes a saved one in [into]. */
    suspend fun fromFlow(flow: Long, into: String, name: String?): String =
        NetcapApi.post("/v1/api/from_flow", JSONObject().put("flow", flow.toString()).put("into", into).apply { if (!name.isNullOrBlank()) put("name", name) }).optString("id")

    /** The engine session holding a workspace's sends (for the flow viewers). */
    fun sessionOf(workspace: String) = "api:$workspace"
}

/** One key/value row (params, headers, form fields, variables) being edited. */
class ApiRow(key: String = "", value: String = "", on: Boolean = true, secret: Boolean = false, type: String = "text", file: String = "") {
    var key by mutableStateOf(key)
    var value by mutableStateOf(value)
    var on by mutableStateOf(on)
    var secret by mutableStateOf(secret)
    /** Multipart: "text" or "file" (then [file] is the path). */
    var type by mutableStateOf(type)
    var file by mutableStateOf(file)

    fun json(withSecret: Boolean = false, withType: Boolean = false): JSONObject = JSONObject().put("key", key).put("value", value).put("on", on).apply {
        if (withSecret) put("secret", secret)
        if (withType) { put("type", type); if (type == "file") put("file", file) }
    }

    companion object {
        fun parse(o: JSONObject) = ApiRow(o.optString("key"), o.optString("value"), o.optBoolean("on", true), o.optBoolean("secret"),
            o.optString("type").ifEmpty { "text" }, o.optString("file"))
    }
}

/** A request being edited (the request screen), in the file format of 10-apis.md. */
class ApiDraft {
    var name by mutableStateOf("")
    var method by mutableStateOf("GET")
    var url by mutableStateOf("")
    val params = mutableStateListOf<ApiRow>()
    val headers = mutableStateListOf<ApiRow>()
    var bodyMode by mutableStateOf("none") // none, json, raw, urlencoded, multipart, file, graphql
    var bodyRaw by mutableStateOf("")
    var bodyContentType by mutableStateOf("")
    val form = mutableStateListOf<ApiRow>()
    var bodyFile by mutableStateOf("")
    var gqlQuery by mutableStateOf("")
    var gqlVariables by mutableStateOf("")
    var authType by mutableStateOf("inherit") // inherit, none, bearer, basic, apikey, oauth2_cc
    var authToken by mutableStateOf("")
    var authUser by mutableStateOf("")
    var authPassword by mutableStateOf("")
    var authKey by mutableStateOf("")
    var authValue by mutableStateOf("")
    var authIn by mutableStateOf("header")
    var authTokenUrl by mutableStateOf("")
    var authClientId by mutableStateOf("")
    var authClientSecret by mutableStateOf("")
    var authScope by mutableStateOf("")
    var preScript by mutableStateOf("")
    var testScript by mutableStateOf("")
    var followRedirects by mutableStateOf(true)
    var timeoutMs by mutableStateOf("30000")
    var verifyTls by mutableStateOf(true)
    var docs by mutableStateOf("")
    /** The JSON last saved (or loaded): unsaved changes = toJson() differs. */
    var savedJson by mutableStateOf("")

    fun toJson(): JSONObject {
        val body = JSONObject().put("mode", bodyMode)
        when (bodyMode) {
            "json" -> body.put("raw", bodyRaw)
            "raw" -> body.put("raw", bodyRaw).put("content_type", bodyContentType)
            "urlencoded" -> body.put("form", JSONArray().apply { form.forEach { put(it.json()) } })
            "multipart" -> body.put("form", JSONArray().apply { form.forEach { put(it.json(withType = true)) } })
            "file" -> body.put("file", bodyFile)
            "graphql" -> body.put("graphql", JSONObject().put("query", gqlQuery).put("variables", gqlVariables))
        }
        val auth = JSONObject().put("type", authType)
        when (authType) {
            "bearer" -> auth.put("token", authToken)
            "basic" -> auth.put("username", authUser).put("password", authPassword)
            "apikey" -> auth.put("key", authKey).put("value", authValue).put("in", authIn)
            "oauth2_cc" -> auth.put("token_url", authTokenUrl).put("client_id", authClientId).put("client_secret", authClientSecret).put("scope", authScope)
        }
        return JSONObject()
            .put("name", name)
            .put("method", method)
            .put("url", url)
            .put("params", JSONArray().apply { params.forEach { put(it.json()) } })
            .put("headers", JSONArray().apply { headers.forEach { put(it.json()) } })
            .put("body", body)
            .put("auth", auth)
            .put("scripts", JSONObject().put("pre", preScript).put("test", testScript))
            .put("settings", JSONObject().put("follow_redirects", followRedirects).put("timeout_ms", timeoutMs.toIntOrNull() ?: 30000).put("verify_tls", verifyTls))
            .put("docs", docs)
    }

    fun load(o: JSONObject) {
        name = o.optString("name")
        method = o.optString("method").ifEmpty { "GET" }
        url = o.optString("url")
        params.clear(); o.optJSONArray("params").objects().forEach { params.add(ApiRow.parse(it)) }
        headers.clear(); o.optJSONArray("headers").objects().forEach { headers.add(ApiRow.parse(it)) }
        val b = o.optJSONObject("body") ?: JSONObject()
        bodyMode = b.optString("mode").ifEmpty { "none" }
        bodyRaw = b.optString("raw")
        bodyContentType = b.optString("content_type")
        form.clear(); b.optJSONArray("form").objects().forEach { form.add(ApiRow.parse(it)) }
        bodyFile = b.optString("file")
        gqlQuery = b.optJSONObject("graphql")?.optString("query").orEmpty()
        gqlVariables = b.optJSONObject("graphql")?.optString("variables").orEmpty()
        val a = o.optJSONObject("auth") ?: JSONObject()
        authType = a.optString("type").ifEmpty { "inherit" }
        authToken = a.optString("token"); authUser = a.optString("username"); authPassword = a.optString("password")
        authKey = a.optString("key"); authValue = a.optString("value"); authIn = a.optString("in").ifEmpty { "header" }
        authTokenUrl = a.optString("token_url"); authClientId = a.optString("client_id"); authClientSecret = a.optString("client_secret"); authScope = a.optString("scope")
        preScript = o.optJSONObject("scripts")?.optString("pre").orEmpty()
        testScript = o.optJSONObject("scripts")?.optString("test").orEmpty()
        val s = o.optJSONObject("settings") ?: JSONObject()
        followRedirects = s.optBoolean("follow_redirects", true)
        timeoutMs = s.optInt("timeout_ms", 30000).toString()
        verifyTls = s.optBoolean("verify_tls", true)
        docs = o.optString("docs")
        savedJson = toJson().toString()
    }

    val dirty: Boolean get() = toJson().toString() != savedJson
}
