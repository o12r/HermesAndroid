package dev.oscar.hermes

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/** One file of a skill opened in the viewer: [text] when read, [error] when it could not be read. */
data class SkillFileView(val path: String, val text: String = "", val error: String = "")

/**
 * Skills and plugins management through the PC relay's /admin/skills and /admin/plugins routes.
 * Reads are suspend loaders; writes run on [scope] and report through [busy], [error], [lastOk] / [lastTotal].
 * A write is one relay call per profile: the relay runs `hermes` on the PC and can take up to 120 s.
 * Profile arguments: a single profile name, or [ALL] for every profile.
 */
class SkillPluginController(val hub: ChatController) {
    val scope get() = hub.scope

    /** True while a write is in flight; the screens disable their action buttons. */
    var busy by mutableStateOf(false)
        private set
    /** Error of the last write (null when it succeeded on every profile). */
    var error by mutableStateOf<String?>(null)
        private set
    /** Profiles the last write succeeded on, out of [lastTotal] it was sent to. */
    var lastOk by mutableStateOf(0)
        private set
    var lastTotal by mutableStateOf(0)
        private set

    /** Hub search results (skills registry / plugin catalog); null before the first search. */
    var hubSkills by mutableStateOf<List<JSONObject>?>(null)
        private set
    var hubSkillsBusy by mutableStateOf(false)
        private set
    var hubSkillsError by mutableStateOf<String?>(null)
        private set

    var catalogPlugins by mutableStateOf<List<JSONObject>?>(null)
        private set
    var catalogBusy by mutableStateOf(false)
        private set
    var catalogError by mutableStateOf<String?>(null)
        private set

    /** Installed plugins of the selected profile (/admin/plugins/list); null until loaded. */
    var plugins by mutableStateOf<List<JSONObject>?>(null)
        private set
    var pluginsBusy by mutableStateOf(false)
        private set
    var pluginsError by mutableStateOf<String?>(null)
        private set

    /** Installed skill detail: {name, markdown, files, path}. */
    var skillDetail by mutableStateOf<JSONObject?>(null)
        private set
    var skillDetailError by mutableStateOf<String?>(null)
        private set
    var skillFile by mutableStateOf<SkillFileView?>(null)
        private set

    /** Installed plugin detail: {name, manifest, readme, registers, files, path, dashboard}. */
    var pluginDetail by mutableStateOf<JSONObject?>(null)
        private set
    var pluginDetailError by mutableStateOf<String?>(null)
        private set

    /** Host the lists below belong to; the screens call [resetForHost] when the active host changes. */
    private fun url(path: String, query: Map<String, String>, hostId: String): String {
        val qs = query.filterValues { it.isNotEmpty() }.entries.joinToString("&") { (k, v) ->
            k + "=" + URLEncoder.encode(v, "UTF-8") }
        val base = hub.relayBaseOf(hostId).trimEnd('/') + "/admin/" + path
        return if (qs.isEmpty()) base else "$base?$qs"
    }

    /** Drops the lists and details of the previous host (call when the active host changes). */
    fun resetForHost() {
        hubSkills = null; hubSkillsError = null; catalogPlugins = null; catalogError = null
        plugins = null; pluginsError = null; skillDetail = null; skillDetailError = null; skillFile = null
        pluginDetail = null; pluginDetailError = null
    }

    /** GET /admin/<path> of [hostId] (default: the active host); throws [ApiException] with the relay's error text on a non-2xx answer. */
    private suspend fun get(path: String, query: Map<String, String>, hostId: String): JSONObject = withContext(Dispatchers.IO) {
        val key = hub.relayKeyOf(hostId) ?: throw ApiException(hub.s(Str.err_set_key))
        hub.relayFor(hostId).http.newCall(Request.Builder().url(url(path, query, hostId)).header("Authorization", "Bearer $key").build())
            .execute().use { r -> parse(r.code, r.body?.string().orEmpty()) }
    }

    /** POST /admin/<path> of [hostId] with a JSON body; [timeoutS] covers a slow install on the PC. */
    private suspend fun post(path: String, body: JSONObject, timeoutS: Long, hostId: String): JSONObject = withContext(Dispatchers.IO) {
        val key = hub.relayKeyOf(hostId) ?: throw ApiException(hub.s(Str.err_set_key))
        val client = hub.relayFor(hostId).http.newBuilder().readTimeout(timeoutS + 30, TimeUnit.SECONDS).build()
        val req = Request.Builder().url(url(path, emptyMap(), hostId)).header("Authorization", "Bearer $key")
            .post(body.toString().toRequestBody("application/json; charset=utf-8".toMediaType())).build()
        client.newCall(req).execute().use { r -> parse(r.code, r.body?.string().orEmpty()) }
    }

    private fun parse(code: Int, text: String): JSONObject {
        if (code in 200..299) return runCatching { JSONObject(text) }.getOrDefault(JSONObject())
        val msg = runCatching { JSONObject(text).optString("error") }.getOrDefault("")
        throw ApiException(msg.ifBlank { if (code == 503) "dashboard still starting on the PC" else "HTTP $code" })
    }

    /** Profile argument for a write: "all" or the one selected profile. */
    private fun targets(all: Boolean, profile: String): Any = if (all) "all" else JSONArray().put(profile)

    // ---------- skills ----------

    /** Searches the skill hubs the PC's Hermes of [hostId] is configured with ([source]: "all" or one registry). */
    suspend fun searchSkills(hostId: String, q: String, profile: String, source: String = "all") {
        hubSkillsBusy = true; hubSkillsError = null
        try {
            val r = get("skills/search", mapOf("q" to q, "source" to source, "limit" to "20", "profile" to profile), hostId)
            hubSkills = objects(r.optJSONArray("results"))
        } catch (e: CancellationException) { throw e
        } catch (e: Exception) { hubSkills = null; hubSkillsError = e.message ?: e.javaClass.simpleName
        } finally { hubSkillsBusy = false }
    }

    /** Loads SKILL.md + file list of an installed skill of [profile] on [hostId]. */
    suspend fun loadSkillDetail(hostId: String, name: String, profile: String) {
        skillDetail = null; skillDetailError = null; skillFile = null
        try {
            skillDetail = get("skills/detail", mapOf("name" to name, "profile" to profile), hostId)
        } catch (e: CancellationException) { throw e
        } catch (e: Exception) { skillDetailError = e.message ?: e.javaClass.simpleName }
    }

    /** Opens one file of an installed skill in the viewer. */
    suspend fun loadSkillFile(hostId: String, name: String, path: String, profile: String) {
        skillFile = SkillFileView(path)
        skillFile = try {
            SkillFileView(path, text = get("skills/file", mapOf("name" to name, "path" to path, "profile" to profile), hostId)
                .optString("content"))
        } catch (e: CancellationException) { throw e
        } catch (e: Exception) { SkillFileView(path, error = e.message ?: e.javaClass.simpleName) }
    }

    fun closeSkillFile() { skillFile = null }

    /** Installs a hub skill ([identifier] from the search result) on one profile or all, on [hostId]. */
    fun installSkill(hostId: String, identifier: String, all: Boolean, profile: String, onDone: () -> Unit = {}) =
        write(hostId, "skills/install", JSONObject().put("identifier", identifier).put("profiles", targets(all, profile)), onDone)

    fun uninstallSkill(hostId: String, name: String, all: Boolean, profile: String, onDone: () -> Unit = {}) =
        write(hostId, "skills/uninstall", JSONObject().put("name", name).put("profiles", targets(all, profile)), onDone)

    /** Updates one skill (or every hub skill when [name] is null) on the given profiles of [hostId]. */
    fun updateSkill(hostId: String, name: String?, all: Boolean, profile: String, onDone: () -> Unit = {}) {
        val b = JSONObject().put("profiles", targets(all, profile))
        if (name != null) b.put("name", name)
        write(hostId, "skills/update", b, onDone)
    }

    // ---------- plugins ----------

    /** Loads the installed plugins of [profile] on [hostId]. */
    suspend fun loadPlugins(hostId: String, profile: String) {
        pluginsBusy = true; pluginsError = null
        try {
            plugins = objects(get("plugins/list", mapOf("profile" to profile), hostId).optJSONArray("plugins"))
        } catch (e: CancellationException) { throw e
        } catch (e: Exception) { plugins = null; pluginsError = e.message ?: e.javaClass.simpleName
        } finally { pluginsBusy = false }
    }

    /** Installed plugins of [profile] on [hostId], returned without touching the screen state (the ALL view loads every profile this way). */
    suspend fun fetchPlugins(hostId: String, profile: String): List<JSONObject> =
        objects(get("plugins/list", mapOf("profile" to profile), hostId).optJSONArray("plugins"))

    /** Searches the curated plugin catalog; [q] must not be blank (the relay rejects an empty query). */
    suspend fun searchCatalog(hostId: String, q: String, profile: String) {
        catalogBusy = true; catalogError = null
        try {
            val r = get("plugins/search", mapOf("q" to q, "profile" to profile), hostId)
            catalogPlugins = objects(r.optJSONArray("results"))
        } catch (e: CancellationException) { throw e
        } catch (e: Exception) { catalogPlugins = null; catalogError = e.message ?: e.javaClass.simpleName
        } finally { catalogBusy = false }
    }

    suspend fun loadPluginDetail(hostId: String, name: String, profile: String) {
        pluginDetail = null; pluginDetailError = null
        try {
            pluginDetail = get("plugins/detail", mapOf("name" to name, "profile" to profile), hostId)
        } catch (e: CancellationException) { throw e
        } catch (e: Exception) { pluginDetailError = e.message ?: e.javaClass.simpleName }
    }

    /** Installs a plugin from a Git URL or owner/repo on [hostId]. The relay installs with --no-deps (the PC is not asked to pip). */
    fun installPlugin(hostId: String, identifier: String, enable: Boolean, all: Boolean, profile: String, onDone: () -> Unit = {}) =
        write(hostId, "plugins/install", JSONObject().put("identifier", identifier).put("enable", enable)
            .put("profiles", targets(all, profile)), onDone)

    fun setPluginEnabled(hostId: String, name: String, enabled: Boolean, all: Boolean, profile: String, onDone: () -> Unit = {}) =
        write(hostId, "plugins/enable", JSONObject().put("name", name).put("enabled", enabled)
            .put("profiles", targets(all, profile)), onDone)

    fun removePlugin(hostId: String, name: String, all: Boolean, profile: String, onDone: () -> Unit = {}) =
        write(hostId, "plugins/remove", JSONObject().put("name", name).put("profiles", targets(all, profile)), onDone)

    // ---------- shared write path ----------

    /**
     * POST one write. The relay answers per profile ({results: {profile: {ok, error, output}}}); the call
     * counts as an error when any profile failed, and [onDone] runs when at least one profile succeeded.
     */
    private fun write(hostId: String, path: String, body: JSONObject, onDone: () -> Unit) {
        if (busy) return
        scope.launch {
            busy = true; error = null; lastOk = 0; lastTotal = 0
            try {
                val res = post(path, body, WRITE_TIMEOUT_S, hostId).optJSONObject("results") ?: JSONObject()
                val keys = res.keys().asSequence().toList()
                val failed = keys.filter { !res.optJSONObject(it).orEmpty().optBoolean("ok") }
                lastTotal = keys.size
                lastOk = keys.size - failed.size
                error = failed.joinToString("; ") { p ->
                    val o = res.optJSONObject(p).orEmpty()
                    val why = o.optString("error").ifBlank { o.optString("output").trim() }.ifBlank { "failed" }
                    if (keys.size > 1) "$p: $why" else why
                }.ifBlank { null }
                if (lastOk > 0) onDone()
            } catch (e: CancellationException) { throw e
            } catch (e: Exception) { error = e.message ?: e.javaClass.simpleName
            } finally { busy = false }
        }
    }

    private fun JSONObject?.orEmpty(): JSONObject = this ?: JSONObject()

    private fun objects(a: JSONArray?): List<JSONObject> =
        (0 until (a?.length() ?: 0)).mapNotNull { a?.optJSONObject(it) }

    companion object {
        /** Relay install/uninstall timeout per profile (the relay's own cap is 120 s). */
        const val WRITE_TIMEOUT_S = 120L
    }
}
